(ns im.ttalk.agent.mcp.push-test
  "MS-01～MS-05（designs/mcp-push-and-server-core.md）：服务端推送（notifier hub、边取边写的 serve-subscription!、
   stdio 推送、legacy 推送）、协议细节（ping、listChanged）、工具出错钩子与日志去向，以及客户端 HTTP `listen!`
   对一台**真 HTTP 服务端**（JDK com.sun.net.httpserver，本机回环）的端到端——不只回环传输。"
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.mcp.client :as mc]
            [im.ttalk.agent.mcp.notifier :as notifier]
            [im.ttalk.agent.mcp.protocol :as p]
            [im.ttalk.agent.mcp.server :as srv])
  (:import (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.io BufferedReader IOException InputStreamReader OutputStream OutputStreamWriter)
           (java.net InetSocketAddress)
           (java.nio.channels Channels Pipe)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CompletableFuture Executors)))

(def ^:private echo-tool
  {:name "echo"
   :description "回声"
   :parameters {"type" "object" "properties" {"text" {"type" "string"}}}
   :handler (fn [args _] (str (get args "text")))})

(def ^:private boom-tool
  {:name "boom"
   :description "会炸"
   :parameters {"type" "object" "properties" {}}
   :handler (fn [_ _] (throw (ex-info "内部细节：/srv/secret" {})))})

(defn- modern-req
  ([method] (modern-req method {}))
  ([method params] (p/request method params {:id 1 :protocol-version p/version-2026-07})))

(defn- legacy-req [id method params]
  {"jsonrpc" "2.0" "id" id "method" method "params" params})

(defn- wait-until [pred]
  (loop [n 0]
    (cond (pred) true
          (> n 250) false
          :else (do (Thread/sleep 20) (recur (inc n))))))

;;; ============================================================
;;; notifier hub
;;; ============================================================

(deftest notifier-filters-and-lifecycle-test
  (let [hub (notifier/notifier)
        tools-only (notifier/subscribe hub {"toolsListChanged" true})
        res-a (notifier/subscribe hub {"resourceSubscriptions" ["mem://a"]})
        legacy (notifier/subscribe hub :legacy)]
    (is (= 3 (notifier/listener-count hub)))
    (testing "modern 只收订阅的类型，legacy 收全部"
      (is (= 2 (notifier/tools-changed! hub)) "tools-only + legacy")
      (is (= 1 (notifier/prompts-changed! hub)) "只有 legacy")
      (is (= 2 (notifier/resource-updated! hub "mem://a")))
      (is (= 1 (notifier/resource-updated! hub "mem://b"))))
    (testing "close-all! ⇒ 每条序列正常结束"
      (is (= 3 (notifier/close-all! hub)))
      (is (= 0 (notifier/listener-count hub)))
      (is (= ["notifications/tools/list_changed"] (mapv #(get % "method") tools-only)))
      (is (= [{"uri" "mem://a"}] (mapv #(get % "params") res-a)))
      (is (= 4 (count legacy)))
      (is (every? #(= "2.0" (get % "jsonrpc")) legacy))))
  (testing "closed future 完成 ⇒ 注销、阻塞的序列结束"
    (let [hub (notifier/notifier)
          closed (CompletableFuture.)
          xs (notifier/subscribe hub {"toolsListChanged" true} closed)
          f (future (doall xs))]
      (notifier/tools-changed! hub)
      (Thread/sleep 50)
      (.complete closed true)
      (is (= 1 (count (deref f 2000 ::timeout))))
      (is (= 0 (notifier/listener-count hub))))))

;;; ============================================================
;;; 协议细节：ping、listChanged、capabilities 键
;;; ============================================================

(deftest ping-and-list-changed-capabilities-test
  (let [plain (srv/server {:tools [echo-tool]})
        hub (notifier/notifier)
        pushing (srv/server {:tools [echo-tool] :notifier hub})]
    (testing "legacy ping 回空结果；modern 已删这个方法，照旧 -32601"
      (is (= {} (get (srv/handle-message plain (legacy-req 7 "ping" {})) "result")))
      (is (= -32601 (get-in (srv/handle-message plain (modern-req "ping")) ["error" "code"]))))
    (testing "没有推送 ⇒ 不报 listChanged"
      (is (= {:tools {}} (get-in (srv/handle-message plain (modern-req "server/discover")) ["result" "capabilities"])))
      (is (= {:tools {}} (get-in (srv/handle-message plain (legacy-req 1 "initialize" {"protocolVersion" p/version-2025-11}))
                                 ["result" "capabilities"]))))
    (testing "配了 :notifier ⇒ discover 与 initialize 都报 tools.listChanged"
      (is (= {:tools {:listChanged true}}
             (get-in (srv/handle-message pushing (modern-req "server/discover")) ["result" "capabilities"])))
      (is (= {:tools {:listChanged true}}
             (get-in (srv/handle-message pushing (legacy-req 1 "initialize" {"protocolVersion" p/version-2025-11}))
                     ["result" "capabilities"]))))
    (testing "只配 :subscriptions（自带 :events、没有 hub）⇒ modern 报、legacy 不报（legacy 没有推送路径）"
      (let [s (srv/server {:tools [echo-tool] :subscriptions {:tools-list-changed true :events (fn [_] [])}})]
        (is (= {:tools {:listChanged true}} (srv/capabilities s)))
        (is (= {:tools {}} (srv/capabilities s :legacy)))))
    (testing "编出来的 JSON 里只有一个 \"tools\" 键（MC-09 那个重复键是宿主自己 assoc 字符串键造成的）"
      (doseq [msg [(modern-req "server/discover") (legacy-req 1 "initialize" {"protocolVersion" p/version-2025-11})]]
        (let [text (p/encode (srv/handle-message pushing msg))]
          (is (= 1 (count (re-seq #"\"tools\"" text))) text))))))

;;; ============================================================
;;; serve-subscription!：边取边写
;;; ============================================================

(deftest serve-subscription-streams-incrementally-test
  (let [hub (notifier/notifier)
        s (srv/server {:tools [echo-tool] :notifier hub})
        sub (srv/handle-message s (modern-req "subscriptions/listen" {"notifications" {:tools-list-changed true}}))
        frames (atom [])
        f (future (srv/serve-subscription! sub #(swap! frames conj %)))]
    (is (instance? im.ttalk.agent.mcp.server.Subscription sub))
    (testing "ack 先到，hub 在 ack 之前就已登记"
      (is (wait-until #(= 1 (count @frames))))
      (is (= "notifications/subscriptions/acknowledged" (get (first @frames) "method")))
      (is (= 1 (notifier/listener-count hub))))
    (testing "事件来一条写一条（不攒到序列结束）"
      (notifier/tools-changed! hub)
      (is (wait-until #(= 2 (count @frames))))
      (is (= "notifications/tools/list_changed" (get (second @frames) "method")))
      (is (= 1 (p/subscription-id-of (second @frames))))
      (notifier/tools-changed! hub)
      (is (wait-until #(= 3 (count @frames)))))
    (testing "close-all! ⇒ graceful close response，返回帧数"
      (notifier/close-all! hub)
      (is (= 4 (deref f 2000 ::timeout)))
      (is (= 1 (get (last @frames) "id")))
      (is (= 1 (get-in (last @frames) ["result" "_meta" p/meta-subscription-id]))))))

(deftest serve-subscription-stops-when-closed-test
  (testing ":closed 完成（对端走了）⇒ 不再写、也不写 graceful close，hub 注销"
    (let [hub (notifier/notifier)
          s (srv/server {:tools [echo-tool] :notifier hub})
          sub (srv/handle-message s (modern-req "subscriptions/listen" {"notifications" {:tools-list-changed true}}))
          frames (atom [])
          closed (CompletableFuture.)
          f (future (srv/serve-subscription! sub #(swap! frames conj %) {:closed closed}))]
      (is (wait-until #(= 1 (count @frames))))
      (.complete closed true)
      (is (= 1 (deref f 2000 ::timeout)))
      (is (= 0 (notifier/listener-count hub)))))
  (testing "write! 回 false ⇒ 当作对端走了"
    (let [hub (notifier/notifier)
          s (srv/server {:tools [echo-tool] :notifier hub})
          sub (srv/handle-message s (modern-req "subscriptions/listen" {"notifications" {:tools-list-changed true}}))
          n (atom 0)
          f (future (srv/serve-subscription! sub (fn [_] (swap! n inc) (< @n 2))))]
      (is (wait-until #(= 1 @n)))
      (notifier/tools-changed! hub)
      (is (= 2 (deref f 2000 ::timeout)))
      (is (= 0 (notifier/listener-count hub)))))
  (testing "有限事件序列（老写法）照旧：ack → events → close"
    (let [s (srv/server {:tools [echo-tool]
                         :subscriptions {:tools-list-changed true
                                         :events (fn [_] [{"method" "notifications/tools/list_changed"}])}})
          sub (srv/handle-message s (modern-req "subscriptions/listen" {"notifications" {:tools-list-changed true}}))
          frames (atom [])]
      (is (= 3 (srv/serve-subscription! sub #(swap! frames conj %)))))))

;;; ============================================================
;;; 工具出错：钩子与日志去向
;;; ============================================================

(defn- call [s tool]
  (get (srv/handle-message s (legacy-req 3 "tools/call" {"name" tool "arguments" {}})) "result"))

(deftest tool-error-hook-and-log-test
  (let [logs (atom [])
        log-fn (fn [level message data] (swap! logs conj [level message data]))]
    (testing "缺省：类名 + isError（行为不变），日志交给 :log 函数"
      (let [r (call (srv/server {:tools [boom-tool] :log log-fn}) "boom")]
        (is (true? (get r "isError")))
        (is (str/includes? (get-in r ["content" 0 "text"]) "clojure.lang.ExceptionInfo"))
        (is (not (str/includes? (get-in r ["content" 0 "text"]) "/srv/secret")))
        (is (= :warn (ffirst @logs)))
        (is (= "boom" (:tool (nth (first @logs) 2))))))
    (testing ":on-tool-error 回字符串 ⇒ text 的 isError 结果"
      (let [seen (atom nil)
            r (call (srv/server {:tools [boom-tool] :log false
                                 :on-tool-error (fn [m] (reset! seen m) (str "坏了：" (ex-message (:exception m))))})
                    "boom")]
        (is (= "坏了：内部细节：/srv/secret" (get-in r ["content" 0 "text"])))
        (is (true? (get r "isError")))
        (is (= "boom" (:tool @seen)))
        (is (= {} (:args @seen)))))
    (testing ":on-tool-error 回 map ⇒ 原样（补 isError）"
      (let [r (call (srv/server {:tools [boom-tool] :log false
                                 :on-tool-error (fn [_] {"content" [{"type" "text" "text" "x"}] "structuredContent" {"code" 7}})})
                    "boom")]
        (is (= {"code" 7} (get r "structuredContent")))
        (is (true? (get r "isError")))))
    (testing ":on-tool-error 回 nil / 自己抛 ⇒ 缺省行为"
      (doseq [hook [(fn [_] nil) (fn [_] (throw (RuntimeException. "钩子坏了")))]]
        (let [r (call (srv/server {:tools [boom-tool] :log false :on-tool-error hook}) "boom")]
          (is (str/includes? (get-in r ["content" 0 "text"]) "工具执行失败")))))
    (testing "call-tool-result：handler 自己组的 CallToolResult 原样回"
      (let [t {:name "own" :parameters {"type" "object"}
               :handler (fn [_ _] (srv/call-tool-result {"content" [{"type" "text" "text" "没找到"}] "isError" true}))}
            r (call (srv/server {:tools [t]}) "own")]
        (is (= {"content" [{"type" "text" "text" "没找到"}] "isError" true} r))))
    (testing "选项校验"
      (is (thrown? clojure.lang.ExceptionInfo (srv/server {:log "stderr"})))
      (is (thrown? clojure.lang.ExceptionInfo (srv/server {:notifier {}}))))))

;;; ============================================================
;;; stdio 推送
;;; ============================================================

(deftest stdio-push-test
  (let [hub (notifier/notifier)
        s (srv/server {:tools [echo-tool] :notifier hub})
        ;; NIO 管道（java.io 的 Piped* 盯着读写线程的死活，多条虚拟线程写会报 Write end dead）
        to-server (Pipe/open)
        to-client (Pipe/open)
        client-out (Channels/newOutputStream (.sink to-server))
        server-in (Channels/newInputStream (.source to-server))
        server-out (OutputStreamWriter. (Channels/newOutputStream (.sink to-client)) StandardCharsets/UTF_8)
        client-in (BufferedReader. (InputStreamReader. (Channels/newInputStream (.source to-client)) StandardCharsets/UTF_8))
        send! (fn [m] (.write client-out (.getBytes (str (p/encode m) "\n") StandardCharsets/UTF_8)) (.flush client-out))
        read! (fn [] (let [f (future (.readLine client-in))] (some-> (deref f 3000 nil) p/parse)))
        done (future (srv/stdio-server! s server-in server-out))]
    (testing "modern listen：ack 立刻回，之后边来边写，读循环不被挡住"
      ;; 走 wire：filter 要写 wire 名（关键字键会被编成 "tools-list-changed"）
      (send! (assoc (modern-req "subscriptions/listen" {"notifications" {"toolsListChanged" true}}) "id" 11))
      (is (= "notifications/subscriptions/acknowledged" (get (read!) "method")))
      (send! (assoc (modern-req "tools/list") "id" 12))
      (is (= 12 (get (read!) "id")) "流开着时普通请求照常")
      (notifier/tools-changed! hub)
      (let [ev (read!)]
        (is (= "notifications/tools/list_changed" (get ev "method")))
        (is (= 11 (p/subscription-id-of ev)))))
    (testing "legacy：initialize 之后 hub 的通知直接推"
      (send! (legacy-req 21 "initialize" {"protocolVersion" p/version-2025-11 "capabilities" {}}))
      (let [r (read!)]
        (is (= 21 (get r "id")))
        (is (= {"listChanged" true} (get-in (json/parse-string (p/encode r)) ["result" "capabilities" "tools"]))))
      (is (wait-until #(= 2 (notifier/listener-count hub))))
      (notifier/tools-changed! hub)
      ;; 两条：modern 流一条（带 subscription id）、legacy 一条（不带）
      (let [evs [(read!) (read!)]]
        (is (every? #(= "notifications/tools/list_changed" (get % "method")) evs))
        (is (= #{11 nil} (set (map p/subscription-id-of evs))))))
    (testing "stdin 关闭 ⇒ 全部流收掉、stdio-server! 返回"
      (.close client-out)
      (is (not= ::timeout (deref done 5000 ::timeout)))
      (is (= 0 (notifier/listener-count hub))))))

;;; ============================================================
;;; 客户端 HTTP listen!（真 HTTP 服务端）
;;; ============================================================

(defn- headers-of [^HttpExchange ex]
  (into {} (map (fn [[k v]] [(str/lower-case k) (first v)])) (.getRequestHeaders ex)))

(defn- respond-json! [^HttpExchange ex status msg]
  (let [b (.getBytes ^String (p/encode msg) StandardCharsets/UTF_8)]
    (.add (.getResponseHeaders ex) "Content-Type" "application/json")
    (.sendResponseHeaders ex status (alength b))
    (with-open [o (.getResponseBody ex)] (.write o b))))

(defn- mini-endpoint
  "最小的 Streamable HTTP 端点（JDK HttpServer）：普通请求回 JSON；subscriptions/listen 回 SSE，
   用 `serve-subscription!` 边取边写。`deny-listen?` ⇒ listen 回 403。"
  [s deny-listen?]
  (fn [^HttpExchange ex]
    (let [msg (p/parse (slurp (.getRequestBody ex) :encoding "UTF-8"))
          bad (srv/check-headers s msg (headers-of ex))
          r (or bad (srv/handle-message s msg))]
      (cond
        (nil? r) (.sendResponseHeaders ex 202 -1)

        (instance? im.ttalk.agent.mcp.server.Subscription r)
        (if deny-listen?
          (respond-json! ex 403 (p/error-response (get msg "id") :invalid-request "不许听"))
          (let [closed (CompletableFuture.)
                ^OutputStream out (.getResponseBody ex)]
            (.add (.getResponseHeaders ex) "Content-Type" "text/event-stream")
            (.sendResponseHeaders ex 200 0)
            (try
              (srv/serve-subscription! r
                                       (fn [m]
                                         (.write out (.getBytes (str "event: message\ndata: " (p/encode m) "\n\n")
                                                                StandardCharsets/UTF_8))
                                         (.flush out))
                                       {:closed closed})
              (catch IOException _ nil))))

        :else (respond-json! ex (if (get r "error") 400 200) r)))))

(defn- with-http-server* [handler f]
  (let [srv (doto (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
              ;; 缺省执行器是单线程：一条长流就会挡住后面的请求
              (.setExecutor (Executors/newVirtualThreadPerTaskExecutor))
              (.createContext "/mcp" (reify HttpHandler
                                       (handle [_ ex]
                                         (try (handler ex) (finally (.close ^HttpExchange ex))))))
              (.start))]
    (try (f (str "http://127.0.0.1:" (.getPort (.getAddress srv)) "/mcp"))
         (finally (.stop srv 0)))))

(deftest http-listen-end-to-end-test
  (let [hub (notifier/notifier)
        s (srv/server {:name "push" :version "1" :tools [echo-tool] :notifier hub})]
    (with-http-server* (mini-endpoint s false)
      (fn [url]
        (let [c (mc/client {:url url})
              _ (mc/connect! c)
              frames (atom [])
              closed (promise)
              t0 (System/nanoTime)
              h (mc/listen! c {:tools-list-changed true}
                            {:on-message #(swap! frames conj %)
                             :on-close #(deliver closed %)
                             :timeout-ms 5000})]
          (testing "ack 经 SSE 到达（修 sse/feed! 收字符串的 bug 前这里 30s 后 ack 超时）"
            (is (< (/ (- (System/nanoTime) t0) 1e6) 4000))
            (is (= {"toolsListChanged" true} (:accepted h)))
            (is (= 1 (notifier/listener-count hub))))
          (testing "服务端通知推到客户端"
            (notifier/tools-changed! hub)
            (is (wait-until #(some (fn [m] (= "notifications/tools/list_changed" (get m "method"))) @frames)))
            (is (= (:id h) (p/subscription-id-of (last @frames)))))
          (testing "服务端 close-all! ⇒ 客户端收到 graceful close、future 完成"
            (notifier/close-all! hub)
            (is (map? (deref closed 5000 nil)))
            (is (some? (deref (:future (:stream h)) 5000 nil)))))))))

(deftest http-listen-fails-fast-test
  (testing "listen 被拒（403）⇒ 立刻抛，不干等 ack 超时"
    (let [s (srv/server {:tools [echo-tool] :notifier (notifier/notifier)})]
      (with-http-server* (mini-endpoint s true)
        (fn [url]
          (let [c (mc/client {:url url})
                _ (mc/connect! c)
                t0 (System/nanoTime)
                e (try (mc/listen! c {:tools-list-changed true} {:timeout-ms 20000}) nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (some? e))
            (is (< (/ (- (System/nanoTime) t0) 1e6) 5000))
            (is (= 403 (:status (ex-data e))))))))))
