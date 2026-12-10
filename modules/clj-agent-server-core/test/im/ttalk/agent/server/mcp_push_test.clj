(ns im.ttalk.agent.server.mcp-push-test
  "MS-01（designs/mcp-push-and-server-core.md §3）：MCP 端点的服务端推送——modern `subscriptions/listen` 的 SSE 长流、
   legacy 的 GET 推送流、按请求现组 server、断连 / 停机收尾。起 Jetty，用 clj-agent-mcp 的客户端与 JDK HttpClient 打。"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.mcp.client :as mc]
            [im.ttalk.agent.mcp.notifier :as notifier]
            [im.ttalk.agent.mcp.protocol :as p]
            [im.ttalk.agent.mcp.server :as srv]
            [im.ttalk.agent.server.jetty :as jetty]
            [im.ttalk.agent.server.mcp :as mcp-http]
            [im.ttalk.agent.server.origin :as origin]
            [im.ttalk.agent.server.support :as t :refer [with-server]])
  (:import (java.io ByteArrayInputStream)))

(def ^:private echo-tool
  {:name "echo" :description "回声"
   :parameters {"type" "object" "properties" {"text" {"type" "string"}}}
   :handler (fn [args _] (str "echo:" (get args "text")))})

(def ^:private extra-tool
  {:name "extra" :description "开了权限才有"
   :parameters {"type" "object" "properties" {}}
   :handler (fn [_ _] "extra")})

(defn- url-of [s] (str (jetty/base-address s) "mcp"))

(deftest modern-listen-over-jetty
  (let [hub (notifier/notifier)
        allow-extra? (atom false)
        ;; 每条请求现组 server（工具表随权限变），挂同一个 hub
        server-for (fn [_req]
                     (srv/server {:name "push" :version "1"
                                  :tools (cond-> [echo-tool] @allow-extra? (conj extra-tool))
                                  :notifier hub}))]
    (with-server [s (mcp-http/routes "/mcp" server-for {:heartbeat-ms 200}) {:port 0}]
      (let [c (mc/client {:url (url-of s)})
            _ (mc/connect! c)
            frames (atom [])
            closed (promise)
            h (mc/listen! c {:tools-list-changed true}
                          {:on-message #(swap! frames conj %) :on-close #(deliver closed %) :timeout-ms 5000})]
        (testing "discover 报 tools.listChanged"
          (is (= {"listChanged" true} (get (mc/server-capabilities c) "tools"))))
        (testing "ack 到了、hub 上有一个监听者"
          (is (= {"toolsListChanged" true} (:accepted h)))
          (is (= 1 (notifier/listener-count hub))))
        (testing "权限变了 ⇒ 通知所有监听者 ⇒ 客户端重新 list 看到新工具"
          (reset! allow-extra? true)
          (notifier/tools-changed! hub)
          (is (t/wait-until #(some (fn [m] (= "notifications/tools/list_changed" (get m "method"))) @frames)))
          (is (= #{"echo" "extra"} (set (map #(get % "name") (mc/list-tools c))))))
        (testing "流开着时普通请求照常（流不占用请求线程以外的东西）"
          (is (= "echo:x" (get-in (mc/call-tool c "echo" {"text" "x"}) ["content" 0 "text"]))))
        (testing "close-all! ⇒ graceful close"
          (notifier/close-all! hub)
          (is (map? (deref closed 5000 nil)))
          (is (t/wait-until #(zero? (notifier/listener-count hub)))))))))

(deftest listen-client-disconnect-unregisters
  (testing "客户端掐流 ⇒ 心跳写失败 ⇒ 监听者注销"
    (let [hub (notifier/notifier)
          server (srv/server {:tools [echo-tool] :notifier hub})]
      (with-server [s (mcp-http/routes "/mcp" server {:heartbeat-ms 100}) {:port 0}]
        (let [c (mc/client {:url (url-of s)})
              _ (mc/connect! c)
              h (mc/listen! c {:tools-list-changed true} {:timeout-ms 5000})]
          (is (= 1 (notifier/listener-count hub)))
          ((:close! h))
          (is (t/wait-until #(zero? (notifier/listener-count hub)) 5000)))))))

(deftest stop-ends-push-streams
  (testing "Jetty 停机 ⇒ 推送流结束、监听者注销"
    (let [hub (notifier/notifier)
          server (srv/server {:tools [echo-tool] :notifier hub})
          s (jetty/start (mcp-http/routes "/mcp" server) {:port 0 :shutdown-timeout-ms 2000})
          c (mc/client {:url (url-of s)})
          _ (mc/connect! c)
          h (mc/listen! c {:tools-list-changed true} {:timeout-ms 5000})]
      (is (= 1 (notifier/listener-count hub)))
      (jetty/stop! s)
      (is (t/wait-until #(zero? (notifier/listener-count hub)) 5000))
      (is (not= ::timeout (deref (:future (:stream h)) 5000 ::timeout))))))

(deftest legacy-get-push-stream
  (let [hub (notifier/notifier)
        server (srv/server {:tools [echo-tool] :notifier hub})]
    (with-server [s (mcp-http/routes "/mcp" server {:heartbeat-ms 200}) {:port 0}]
      (testing "legacy initialize 报 listChanged"
        (let [r (t/send! :post (url-of s)
                         :headers {"Content-Type" "application/json" "Accept" "application/json, text/event-stream"}
                         :body (p/encode {"jsonrpc" "2.0" "id" 1 "method" "initialize"
                                          "params" {"protocolVersion" p/version-2025-11 "capabilities" {}
                                                    "clientInfo" {"name" "t" "version" "1"}}}))]
          (is (= 200 (:status r)))
          (is (= {"listChanged" true} (get-in (p/parse (:body r)) ["result" "capabilities" "tools"])))))
      (testing "GET + Accept: text/event-stream ⇒ SSE，推 hub 的通知（不带 subscription id）"
        (let [{:keys [status stream] :as r} (t/send-stream! :get (url-of s)
                                                             :headers {"Accept" "text/event-stream"
                                                                       "MCP-Protocol-Version" p/version-2025-11})
              rd (t/read-stream stream)]
          (try
            (is (= 200 status))
            (is (str/starts-with? (t/header r "content-type") "text/event-stream"))
            (is (t/wait-until #(= 1 (notifier/listener-count hub))))
            (notifier/tools-changed! hub)
            (let [ev (t/next-event rd)
                  msg (p/parse (:data ev))]
              (is (= "message" (:event-type ev)))
              (is (= "notifications/tools/list_changed" (get msg "method")))
              (is (nil? (p/subscription-id-of msg))))
            (finally (.close ^java.io.Closeable rd)))
          (is (t/wait-until #(zero? (notifier/listener-count hub)) 5000) "掐流 ⇒ 心跳发现、注销")))
      (testing "不接受 SSE ⇒ 406；modern 版本头 ⇒ 405"
        (is (= 406 (:status (t/send! :get (url-of s) :headers {"Accept" "application/json"}))))
        (is (= 405 (:status (t/send! :get (url-of s) :headers {"Accept" "text/event-stream"
                                                                "MCP-Protocol-Version" p/version-2026-07}))))))))

(deftest no-notifier-keeps-405
  (let [h (mcp-http/handler (srv/server {:tools [echo-tool]}))
        r (h {:request-method :get :uri "/mcp" :headers {"accept" "text/event-stream"}})]
    (is (= 405 (:status r)))
    (is (= "POST, OPTIONS" (get-in r [:headers "Allow"]))))
  (let [h (mcp-http/handler (srv/server {:tools [echo-tool] :notifier (notifier/notifier)}))
        r (h {:request-method :delete :uri "/mcp" :headers {}
              :body (ByteArrayInputStream. (byte-array 0))})]
    (is (= 405 (:status r)))
    (is (= "GET, POST, OPTIONS" (get-in r [:headers "Allow"])))))

(deftest guard-in-front-of-the-endpoint
  (testing "coxswain 式部署：回环 + Bearer token + Origin 只认回环（clj-agent-server-core + Jetty，不拉 AG-UI）"
    (let [server (srv/server {:tools [echo-tool] :notifier (notifier/notifier)})]
      (with-server [s (mcp-http/routes "/mcp" server {:origin-allowed (origin/origin-loopback)})
                    {:port 0 :guard {:token "s3cret-token-0123456789" :loopback-host-only? true}}]
        (let [c (mc/client {:url (url-of s) :headers {"Authorization" "Bearer s3cret-token-0123456789"}})]
          (mc/connect! c)
          (is (= "echo:ok" (get-in (mc/call-tool c "echo" {"text" "ok"}) ["content" 0 "text"]))))
        (is (= 401 (:status (t/send! :post (url-of s) :headers {"Content-Type" "application/json"} :body "{}"))))
        (is (= 403 (t/raw-status (jetty/port s) :post "/mcp" {"Host" "attacker.example"
                                                              "Authorization" "Bearer s3cret-token-0123456789"})))))))
