;; jlink 冒烟（designs/mcp-push-and-server-core.md §6，任务 tasks/MS-07.md）：在**裁剪过的运行时**里起
;; clj-agent-server-core 的 MCP 端点 + Jetty 宿主 + 访问守卫，用原始套接字（只要 java.base）打一遍：
;; legacy initialize → tools/call → modern subscriptions/listen（SSE：ack → 推送 → graceful close）→ legacy GET 推送流
;; → 401 / 403。全过打印 `jlink-smoke OK` 退出 0，否则打印原因退出 1。
;;
;; 由 `bb jlink-check` 调用：它按 scripts/jlink-modules.txt 用 jlink 造运行时，再用那个运行时的 java 跑本脚本：
;;   <rt>/bin/java -cp "$(cd modules/clj-agent-server-jetty && clojure -Spath)" clojure.main scripts/jlink_smoke.clj
(ns jlink-smoke
  (:require [clojure.string :as str]
            [im.ttalk.agent.mcp.notifier :as notifier]
            [im.ttalk.agent.mcp.protocol :as p]
            [im.ttalk.agent.mcp.server :as srv]
            [im.ttalk.agent.server.jetty :as jetty]
            [im.ttalk.agent.server.mcp :as mcp-http]
            [im.ttalk.agent.server.origin :as origin])
  (:import (java.io InputStream OutputStream)
           (java.net Socket SocketTimeoutException)
           (java.nio.charset StandardCharsets)))

(def token "jlink-smoke-token-0123456789")

(defn- fail! [& msg]
  (binding [*out* *err*] (apply println "jlink-smoke FAILED:" msg))
  (System/exit 1))

(defn- open [port method path headers body]
  (let [s (doto (Socket. "127.0.0.1" (int port)) (.setSoTimeout 10000))
        b (some-> body (.getBytes StandardCharsets/UTF_8))
        hs (merge {"Host" (str "127.0.0.1:" port) "Authorization" (str "Bearer " token)}
                  (when b {"Content-Type" "application/json" "Content-Length" (str (alength ^bytes b))})
                  headers)
        head (str method " " path " HTTP/1.1\r\n"
                  (apply str (for [[k v] hs :when v] (str k ": " v "\r\n")))
                  "\r\n")
        ^OutputStream out (.getOutputStream s)]
    (.write out (.getBytes head StandardCharsets/ISO_8859_1))
    (when b (.write out ^bytes b))
    (.flush out)
    s))

(defn- read-until
  "从套接字读，直到累计文本里出现 needle（分块编码的尺寸行也在里面，不碍事）。超时 ⇒ 当前文本。"
  [^Socket s ^StringBuilder acc needle]
  (let [^InputStream in (.getInputStream s)
        buf (byte-array 4096)]
    (loop []
      (if (str/includes? (str acc) needle)
        (str acc)
        (let [n (try (.read in buf) (catch SocketTimeoutException _ -2))]
          (if (neg? n)
            (str acc)
            (do (.append acc (String. buf 0 (int n) StandardCharsets/UTF_8)) (recur))))))))

(defn- exchange [port method path headers body needle]
  (with-open [s (open port method path headers body)]
    (read-until s (StringBuilder.) needle)))

(defn- modern-headers [method]
  {"Accept" "application/json, text/event-stream"
   "MCP-Protocol-Version" p/version-2026-07
   "Mcp-Method" method})

(defn -main []
  (let [hub (notifier/notifier)
        server (srv/server {:name "jlink-smoke" :version "1"
                            :tools [{:name "echo" :description "echo"
                                     :parameters {"type" "object" "properties" {"text" {"type" "string"}}}
                                     :handler (fn [args _] (str "echo:" (get args "text")))}
                                    {:name "boom" :description "throws"
                                     :parameters {"type" "object" "properties" {}}
                                     :handler (fn [_ _] (throw (ex-info "boom" {})))}]
                            ;; :log 用缺省（timbre）：工具出错那一条日志也要在裁剪运行时里打得出来
                            :notifier hub})
        host (jetty/start (mcp-http/routes "/mcp" server {:origin-allowed (origin/origin-loopback) :heartbeat-ms 1000})
                          {:host "127.0.0.1" :port 0 :guard {:token token :loopback-host-only? true}})
        port (jetty/port host)]
    (try
      ;; legacy 握手 + 工具调用（JSON 响应）
      (let [r (exchange port "POST" "/mcp" {"Accept" "application/json, text/event-stream"}
                        (p/encode {"jsonrpc" "2.0" "id" 1 "method" "initialize"
                                   "params" {"protocolVersion" p/version-2025-11 "capabilities" {}
                                             "clientInfo" {"name" "smoke" "version" "1"}}})
                        "listChanged")]
        (when-not (and (str/starts-with? r "HTTP/1.1 200") (str/includes? r "\"listChanged\":true"))
          (fail! "initialize:" r)))
      (let [r (exchange port "POST" "/mcp" {"Accept" "application/json, text/event-stream"}
                        (p/encode {"jsonrpc" "2.0" "id" 2 "method" "tools/call"
                                   "params" {"name" "echo" "arguments" {"text" "hi"}}})
                        "echo:hi")]
        (when-not (str/includes? r "echo:hi") (fail! "tools/call:" r)))
      (let [r (exchange port "POST" "/mcp" {"Accept" "application/json, text/event-stream"}
                        (p/encode {"jsonrpc" "2.0" "id" 9 "method" "tools/call" "params" {"name" "boom" "arguments" {}}})
                        "isError")]
        (when-not (str/includes? r "\"isError\":true") (fail! "工具出错应回 isError:" r)))
      ;; modern subscriptions/listen：SSE 长流
      (let [req (p/request "subscriptions/listen" {"notifications" {"toolsListChanged" true}}
                           {:id 3 :protocol-version p/version-2026-07})
            acc (StringBuilder.)]
        (with-open [s (open port "POST" "/mcp" (modern-headers "subscriptions/listen") (p/encode req))]
          (let [r (read-until s acc "subscriptions/acknowledged")]
            (when-not (str/includes? r "text/event-stream") (fail! "listen 不是 SSE:" r)))
          (notifier/tools-changed! hub)
          (when-not (str/includes? (read-until s acc "tools/list_changed") "tools/list_changed")
            (fail! "listen 没收到推送:" (str acc)))
          (notifier/close-all! hub)
          (when-not (str/includes? (read-until s acc "\"id\":3") "\"id\":3")
            (fail! "listen 没收到 graceful close:" (str acc)))))
      ;; legacy GET 推送流
      (let [acc (StringBuilder.)]
        (with-open [s (open port "GET" "/mcp" {"Accept" "text/event-stream" "MCP-Protocol-Version" p/version-2025-11} nil)]
          (read-until s acc "\r\n\r\n")
          (loop [n 0] (when (and (zero? (notifier/listener-count hub)) (< n 200)) (Thread/sleep 10) (recur (inc n))))
          (notifier/tools-changed! hub)
          (when-not (str/includes? (read-until s acc "tools/list_changed") "tools/list_changed")
            (fail! "GET 推送流没收到通知:" (str acc)))))
      ;; 守卫：没 token 401、Host 不是回环 403
      (let [r (exchange port "POST" "/mcp" {"Authorization" nil} "{}" "\r\n\r\n")]
        (when-not (str/starts-with? r "HTTP/1.1 401") (fail! "没 token 应 401:" r)))
      (let [r (exchange port "POST" "/mcp" {"Host" "attacker.example"} "{}" "\r\n\r\n")]
        (when-not (str/starts-with? r "HTTP/1.1 403") (fail! "非回环 Host 应 403:" r)))
      (println "jlink-smoke OK" (System/getProperty "java.home"))
      (finally (jetty/stop! host))))
  (shutdown-agents)
  (System/exit 0))

(-main)
