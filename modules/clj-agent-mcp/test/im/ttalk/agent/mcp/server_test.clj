(ns im.ttalk.agent.mcp.server-test
  "服务端：`handle-message` 是纯函数，所以这里全是「一条进、一条出」。

   最后一节是**往返**：把 client 的传输直接接到 server 的 `handle-message` 上。
   两侧对不上的地方，那节会先红——比任何一侧的单测都严。"
  (:require [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.mcp.client :as mc]
            [im.ttalk.agent.mcp.protocol :as p]
            [im.ttalk.agent.mcp.server :as srv]))

(def ^:private weather-tool
  {:name "get_weather"
   :description "查天气"
   :parameters {"type" "object"
                "properties" {"city" {"type" "string"}}
                "required" ["city"]}
   :handler (fn [args _ctx] (str "晴，" (get args "city")))})

(def ^:private structured-tool
  {:name "stats"
   :description "结构化结果"
   :parameters {"type" "object" "properties" {}}
   :handler (fn [_ _] {:count 3 :unit "件"})})

(def ^:private boom-tool
  {:name "boom"
   :description "会炸"
   :parameters {"type" "object" "properties" {}}
   :handler (fn [_ _] (throw (ex-info "内部细节：/srv/secret/path" {})))})

(defn- test-server []
  (srv/server {:name "clj-agent" :version "0.3"
               :instructions "测试用"
               :tools [weather-tool structured-tool boom-tool]
               :resources [{:uri "mem://note" :name "note" :mimeType "text/plain"
                            :read (fn [_] "便条内容")}]
               :prompts [{:name "greet" :description "打招呼"
                          :get (fn [args] [{"role" "user"
                                            "content" {"type" "text"
                                                       "text" (str "你好 " (get args "who"))}}])}]}))

(defn- modern-req
  ([method] (modern-req method {}))
  ([method params] (modern-req method params p/version-2026-07))
  ([method params version]
   (p/request method params {:id 1 :protocol-version version})))

(defn- result-of [resp] (get resp "result"))
(defn- error-of [resp] (get resp "error"))

;;; ============================================================
;;; discover
;;; ============================================================

(deftest discover-is-mandatory-and-complete-test
  (testing "server MUST 实现 server/discover——客户端靠它免握手"
    (let [r (result-of (srv/handle-message (test-server) (modern-req "server/discover")))]
      (is (= ["2026-07-28" "2025-11-25" "2025-06-18"] (get r "supportedVersions")))
      (is (= {:tools {} :resources {} :prompts {}} (get r "capabilities")))
      (is (= "测试用" (get r "instructions")))
      (is (= 0 (get r "ttlMs")) "不缓存是安全的默认；声明可缓存却变了才是坑")
      (is (= "private" (get r "cacheScope")))))

  (testing "空 server 不谎报能力位——报了 tools，客户端会去 list 然后拿到空数组"
    (let [r (result-of (srv/handle-message (srv/server {}) (modern-req "server/discover")))]
      (is (= {} (get r "capabilities"))))))

;;; ============================================================
;;; modern 信封校验
;;; ============================================================

(deftest modern-envelope-validation-test
  (testing "缺 clientCapabilities → -32602（规范：缺必填字段即 malformed）"
    (let [msg {"jsonrpc" "2.0" "id" 1 "method" "tools/list"
               "params" {"_meta" {p/meta-protocol-version p/version-2026-07}}}
          e (error-of (srv/handle-message (test-server) msg))]
      (is (= -32602 (get e "code")))
      (is (re-find #"clientCapabilities" (get e "message")))))

  (testing "版本不认识 → -32022，且**列出我们支持的**，客户端要靠它重挑"
    (let [e (error-of (srv/handle-message (test-server)
                                          (modern-req "tools/list" {} "1999-01-01")))]
      (is (= -32022 (get e "code")))
      (is (= ["2026-07-28" "2025-11-25" "2025-06-18"] (get-in e ["data" "supported"])))
      (is (= "1999-01-01" (get-in e ["data" "requested"])))))

  (testing "版本形态错误是 malformed envelope → -32602，而不是 -32022"
    (doseq [v [nil 1 "" "  "]]
      (let [msg {"jsonrpc" "2.0" "id" 1 "method" "tools/list"
                 "params" {"_meta" {p/meta-protocol-version v
                                    p/meta-client-caps {}}}}
            e (error-of (srv/handle-message (test-server) msg))]
        (is (= -32602 (get e "code")) (pr-str v))
        (is (re-find #"protocolVersion" (get e "message"))))))

  (testing "modern 的成功响应带 resultType 与 _meta.serverInfo"
    (let [r (result-of (srv/handle-message (test-server) (modern-req "tools/list")))]
      (is (= "complete" (get r "resultType")))
      (is (= {:name "clj-agent" :version "0.3"} (get-in r ["_meta" p/meta-server-info]))))))

(deftest header-mismatch-is-checked-by-transport-layer-test
  (testing "头与信封不一致 → -32020。规则属于协议，但只有 web 层看得见头"
    (let [msg (modern-req "tools/call" {"name" "get_weather"})]
      (is (nil? (srv/check-headers msg {"mcp-protocol-version" p/version-2026-07
                                        "mcp-method" "tools/call"
                                        "mcp-name" "get_weather"})))
      (is (= -32020 (get-in (srv/check-headers msg {"mcp-protocol-version" "2025-11-25"})
                            ["error" "code"])))
      (is (= -32020 (get-in (srv/check-headers msg {"mcp-method" "tools/list"})
                            ["error" "code"])))
      (is (= -32020 (get-in (srv/check-headers msg {"mcp-name" "other_tool"})
                            ["error" "code"])))))

  (testing "modern 请求缺必填头就是 -32020；Mcp-Name 只在有路由目标时必填"
    (let [e (srv/check-headers (modern-req "tools/list") {})]
      (is (= -32020 (get-in e ["error" "code"])))
      (is (re-find #"Protocol-Version" (get-in e ["error" "message"]))))
    (is (some? (srv/check-headers (modern-req "tools/call" {"name" "x"})
                                  {"mcp-protocol-version" p/version-2026-07
                                   "mcp-method" "tools/call"})))
    (testing "通知豁免缺失检查"
      (is (nil? (srv/check-headers (p/notification "notifications/initialized"
                                                   nil
                                                   {:protocol-version p/version-2026-07})
                                   {}))))))

(def ^:private header-tool
  {:name "header_search"
   :parameters
   {"type" "object"
    "properties"
    {"region" {"type" "string" "x-mcp-header" "Region"}
     "limit" {"type" "integer" "x-mcp-header" "Limit"}}}
   :handler (fn [_ _] "ok")})

(def ^:private header-server (srv/server {:tools [header-tool]}))

(defn- header-call
  [args]
  (modern-req "tools/call" {"name" "header_search" "arguments" args}))

(defn- header-standard
  [] {"mcp-protocol-version" p/version-2026-07
      "mcp-method" "tools/call"
      "mcp-name" "header_search"})

(deftest mcp-param-header-validation-test
  (testing "matching plain / Base64 / numeric headers are accepted"
    (is (nil? (srv/check-headers header-server
                                 (header-call {"region" "us-west1" "limit" 42})
                                 (assoc (header-standard)
                                        "mcp-param-region" "us-west1"
                                        "mcp-param-limit" "42.0")))
        "integer SHOULD be compared numerically")
    (is (nil? (srv/check-headers
               header-server
               (header-call {"region" "Hello, 世界"})
               (assoc (header-standard)
                      "mcp-param-region"
                      (p/header-value "Hello, 世界"))))))

  (testing "declared body values require matching headers"
    (is (= -32020 (get-in (srv/check-headers
                           header-server
                           (header-call {"region" "us-west1"})
                           (header-standard))
                          ["error" "code"])))
    (is (= -32020 (get-in (srv/check-headers
                           header-server
                           (header-call {"region" "us-west1"})
                           (assoc (header-standard) "mcp-param-region" "eu"))
                          ["error" "code"]))))

  (testing "malformed and undeclared Mcp-Param-* are rejected"
    (is (= -32020 (get-in (srv/check-headers
                           header-server
                           (header-call {"region" "Hello"})
                           (assoc (header-standard)
                                  "mcp-param-region" "=?base64?SGVsbG8?="))
                          ["error" "code"])))
    (is (= -32020 (get-in (srv/check-headers
                           header-server
                           (header-call {"region" "us-west1"})
                           (assoc (header-standard)
                                  "mcp-param-region" "us-west1"
                                  "mcp-param-extra" "spoof"))
                          ["error" "code"])))))

(deftest extensions-are-declared-capabilities-test
  (testing "`:extensions` 原样声明；空设置发 `{}`"
    (let [s (srv/server {:tools [weather-tool]
                         :extensions {"io.example/one" {:features ["a"]}
                                      :io.example/two nil}})
          r (result-of (srv/handle-message s (modern-req "server/discover")))]
      (is (= {"io.example/one" {:features ["a"]}
              "io.example/two" {}}
             (get-in r ["capabilities" :extensions]))
          "capabilities 是 Clojure map，wire 层统一编 JSON")))
  (testing "不配置就不谎报扩展"
    (is (not (contains? (get (result-of
                              (srv/handle-message (test-server)
                                                  (modern-req "server/discover")))
                             "capabilities")
                        :extensions)))))

(deftest modern-result-contract-is-stable-test
  (testing "handler 可带 result._meta，但 modern 响应一定有 resultType/server identity"
    (let [s (srv/server {:tools [(assoc weather-tool :handler
                                        (fn [_ _]
                                          {"content" []
                                           "_meta" {p/meta-server-info {:name "handler" :version "9"}}}))]})
          r (result-of (srv/handle-message s (modern-req "tools/call"
                                                         {"name" "get_weather"})))]
      (is (= "complete" (get r "resultType")))
      (is (= {:name "handler" :version "9"} (get-in r ["_meta" p/meta-server-info]))))))

(deftest modern-ping-is-not-a-method-test
  (let [e (error-of (srv/handle-message (test-server) (modern-req "ping")))]
    (is (= -32601 (get e "code")))))

;;; ============================================================
;;; MRTR
;;; ============================================================

(deftest input-required-helpers-validate-shape-test
  (let [req (srv/elicitation-request {"message" "批准吗?"})]
    (is (= "elicitation/create" (get req "method")))
    (is (= "sampling/createMessage"
           (get (srv/sampling-request {"maxTokens" 10}) "method")))
    (is (= "roots/list" (get (srv/roots-request {}) "method")))
    (let [r (srv/input-required
             {:requests {"approval" req}
              :state "opaque-signed-state"})]
      (is (= "input_required" (get r "resultType")))
      (is (= req (get-in r ["inputRequests" "approval"])))
      (is (= "opaque-signed-state" (get r "requestState")))))
  (testing "至少要有 requests 或 state"
    (is (thrown? clojure.lang.ExceptionInfo (srv/input-required {}))))
  (testing "request key / method / params / state 形态错误当场抛"
    (is (thrown? clojure.lang.ExceptionInfo
                 (srv/input-required {:requests {:kw (srv/elicitation-request {})}})))
    (is (thrown? clojure.lang.ExceptionInfo
                 (srv/input-required {:requests {"bad" {"method" "unknown"}}})))
    (is (thrown? clojure.lang.ExceptionInfo
                 (srv/input-required {:requests {"bad" (srv/elicitation-request "no")}})))
    (is (thrown? clojure.lang.ExceptionInfo (srv/input-required {:state 1})))))

(deftest multi-round-trip-loopback-test
  (let [calls (atom [])
        mrtr-tool
        {:name "confirm"
         :description "两轮 MRTR"
         :parameters {"type" "object" "properties" {}}
         :handler
         (fn [args _]
           (if (contains? args "inputResponses")
             (do (swap! calls conj (:input args))
                 "已确认")
             (srv/input-required
              {:requests {"approval" (srv/elicitation-request
                                      {"message" "批准操作？"})}
               :state "signed-state"})))}
        s (srv/server {:tools [mrtr-tool]})
        transport (fn [msg] (srv/handle-message s msg))]
    (testing "自动模式：handler 拿到 requests/state，重试带 inputResponses/requestState"
      (let [seen (atom [])
            log (atom [])
            recording (fn [msg] (swap! log conj msg) (srv/handle-message s msg))
            c (mc/client {:transport recording
                          :input-required
                          {:auto-fulfill true
                           :handler (fn [{:keys [requests state round]}]
                                      (swap! seen conj {:requests requests :state state
                                                        :round round})
                                      {"action" "accept"})}})]
        (is (= "已确认"
               (get-in (mc/call-tool c "confirm" {}) ["content" 0 "text"])))
        (is (= 1 (count @seen)))
        (is (= 1 (:round (first @seen))))
        (is (= "signed-state" (:state (first @seen))))
        (is (= {"message" "批准操作？"}
               (get-in (:requests (first @seen)) ["approval" "params"])))
        (let [calls (filter #(= "tools/call" (get % "method")) @log)]
          (is (= ["tools/call" "tools/call"] (mapv #(get % "method") calls)))
          (is (not= (get-in (first calls) ["id"])
                    (get-in (second calls) ["id"])))
          (is (= {"action" "accept"}
                 (get-in (second calls) ["params" "inputResponses"])))
          (is (= "signed-state"
                 (get-in (second calls) ["params" "requestState"])))))
    (testing "manual 模式原样返回 input_required"
      (let [c (mc/client {:transport transport})]
        (is (p/input-required? (mc/call-tool c "confirm" {}))))))))

;;; ============================================================
;;; legacy
;;; ============================================================

(deftest legacy-initialize-negotiates-version-test
  (testing "客户端要的版本我们支持 → 用它"
    (let [r (result-of (srv/handle-message
                        (test-server)
                        {"jsonrpc" "2.0" "id" 1 "method" "initialize"
                         "params" {"protocolVersion" "2025-06-18"}}))]
      (is (= "2025-06-18" (get r "protocolVersion")))
      (is (= {:name "clj-agent" :version "0.3"} (get r "serverInfo")))
      (is (nil? (get r "resultType")) "legacy 客户端不认识 resultType")))

  (testing "要一个我们不支持的 → 回我们最新的 legacy 版，而不是默默按自己的来"
    (let [r (result-of (srv/handle-message
                        (test-server)
                        {"jsonrpc" "2.0" "id" 1 "method" "initialize"
                         "params" {"protocolVersion" "1999-01-01"}}))]
      (is (= "2025-11-25" (get r "protocolVersion"))))))

(deftest legacy-request-without-meta-is-served-test
  (testing "没有 _meta 也不是 initialize → 按 legacy 请求服务（我们本来就无状态）"
    (let [r (result-of (srv/handle-message
                        (test-server)
                        {"jsonrpc" "2.0" "id" 2 "method" "tools/list" "params" {}}))]
      (is (= 3 (count (get r "tools"))))
      (is (nil? (get r "resultType"))))))

(deftest notifications-get-no-response-test
  (testing "协议禁止给通知回响应"
    (is (nil? (srv/handle-message (test-server)
                                  {"jsonrpc" "2.0" "method" "notifications/initialized"})))))

;;; ============================================================
;;; 工具
;;; ============================================================

(deftest tools-list-and-call-test
  (let [s (test-server)]
    (testing "tools/list 用 inputSchema 这个键名——叫 parameters 前端与模型都看不见"
      (let [tools (get (result-of (srv/handle-message s (modern-req "tools/list"))) "tools")
            t (first (filter #(= "get_weather" (get % "name")) tools))]
        (is (some? (get t "inputSchema")))
        (is (= "查天气" (get t "description")))))

    (testing "字符串返回值 → 一块 text"
      (let [r (result-of (srv/handle-message
                          s (modern-req "tools/call" {"name" "get_weather"
                                                      "arguments" {"city" "北京"}})))]
        (is (= [{"type" "text" "text" "晴，北京"}] (get r "content")))
        (is (nil? (get r "isError")))))

    (testing "结构化返回值 → structuredContent 与 content **都给**（新旧客户端各取所需）"
      (let [r (result-of (srv/handle-message s (modern-req "tools/call" {"name" "stats"})))]
        (is (= {:count 3 :unit "件"} (get r "structuredContent")))
        (is (seq (get r "content")))))

    (testing "工具抛异常 → isError，**不是** JSON-RPC 错误；且不外泄栈"
      (let [resp (srv/handle-message s (modern-req "tools/call" {"name" "boom"}))
            r (result-of resp)]
        (is (nil? (error-of resp)) "协议层没出错，是工具没干成")
        (is (true? (get r "isError")))
        (let [text (get-in r ["content" 0 "text"])]
          (is (re-find #"ExceptionInfo" text) "回类名，够模型判断该不该重试")
          (is (not (re-find #"secret" text))
              "**默认不外泄**异常消息——对面是外部客户端，消息里常有路径与内部结构"))))

    (testing "本地开发要看细节：显式打开开关才回完整消息"
      (let [s2 (srv/server {:tools [boom-tool] :expose-error-messages? true})
            r (result-of (srv/handle-message s2 (modern-req "tools/call" {"name" "boom"})))]
        (is (re-find #"secret" (get-in r ["content" 0 "text"])))))

    (testing "叫了个不存在的工具 → 这是**协议错误**（-32602），不是工具失败"
      (let [e (error-of (srv/handle-message s (modern-req "tools/call" {"name" "nope"})))]
        (is (= -32602 (get e "code")))))))

(deftest resources-and-prompts-test
  (let [s (test-server)]
    (is (= "便条内容"
           (get-in (result-of (srv/handle-message
                               s (modern-req "resources/read" {"uri" "mem://note"})))
                   ["contents" 0 "text"])))
    (testing "资源不存在用 -32602——老版本的 -32002 已作废，不再发"
      (is (= -32602 (get (error-of (srv/handle-message
                                    s (modern-req "resources/read" {"uri" "mem://nope"})))
                         "code"))))
    (is (= "你好 世界"
           (get-in (result-of (srv/handle-message
                               s (modern-req "prompts/get" {"name" "greet"
                                                            "arguments" {"who" "世界"}})))
                   ["messages" 0 "content" "text"])))))

(deftest unknown-method-test
  (is (= -32601 (get (error-of (srv/handle-message (test-server) (modern-req "no/such")))
                     "code"))))

;;; ============================================================
;;; 往返：client ↔ server，两侧同时钉住
;;; ============================================================

(defn- loopback
  "把 client 的传输直接接到 server 的 handle-message 上。"
  [s] (fn [msg] (srv/handle-message s msg)))

(deftest roundtrip-modern-test
  (testing "我们自己的 client 连我们自己的 server，走 modern"
    (let [s (test-server)
          c (mc/client {:transport (loopback s)})
          st (mc/connect! c)]
      (is (= :modern (:era st)))
      (is (= p/version-2026-07 (:protocol-version st)))
      (is (= {:name "clj-agent" :version "0.3"} (mc/server-info c))
          "modern 的 serverInfo 走结果的 _meta，两侧要对上")
      (is (= "测试用" (mc/instructions c)))
      (is (= #{"get_weather" "stats" "boom"}
             (set (map #(get % "name") (mc/list-tools c)))))
      (is (= "晴，上海"
             (get-in (mc/call-tool c "get_weather" {"city" "上海"}) ["content" 0 "text"])))
      (is (= "便条内容"
             (get-in (mc/read-resource c "mem://note") ["contents" 0 "text"])))
      (is (= 1 (count (mc/list-prompts c)))))))

(deftest roundtrip-legacy-test
  (testing "钉死 legacy 版：走握手，同一个 server 照样服务"
    (let [s (test-server)
          c (mc/client {:transport (loopback s) :protocol-version "2025-06-18"})
          st (mc/connect! c)]
      (is (= :legacy (:era st)))
      (is (= "2025-06-18" (:protocol-version st)))
      (is (= {:name "clj-agent" :version "0.3"} (:server-info st))
          "legacy 的 serverInfo 走握手回执——与 modern 是两条路，都得对")
      (is (= 3 (count (mc/list-tools c))))
      (is (= "晴，广州"
             (get-in (mc/call-tool c "get_weather" {"city" "广州"}) ["content" 0 "text"]))))))

(deftest roundtrip-tool-error-crosses-the-wire-test
  (testing "工具失败与协议失败在往返里仍然是两件事"
    (let [c (mc/client {:transport (loopback (test-server))})]
      (is (true? (get (mc/call-tool c "boom" {}) "isError")))
      (is (thrown? clojure.lang.ExceptionInfo (mc/call-tool c "nope" {}))))))

(deftest stdio-server-loop-test
  (testing "stdio 循环：一行一条，响应只写 out"
    (let [in (java.io.StringReader.
              (str (p/encode (modern-req "tools/list")) "\n"
                   (p/encode {"jsonrpc" "2.0" "method" "notifications/initialized"}) "\n"
                   "不是 JSON\n"))
          out (java.io.StringWriter.)]
      (srv/stdio-server! (test-server) in out)
      (let [lines (remove clojure.string/blank? (clojure.string/split-lines (str out)))]
        (is (= 2 (count lines)) "一条 tools/list 响应 + 一条 parse-error；通知**不回**")
        (is (= 3 (count (get-in (p/parse (first lines)) ["result" "tools"]))))
        (is (= -32700 (get-in (p/parse (second lines)) ["error" "code"])))))))

(defn- subscription-server []
  (srv/server {:tools [weather-tool]
               :subscriptions {:tools-list-changed true
                               :resources-list-changed true
                               :prompts-list-changed false
                               :resource-subscriptions ["mem://note"]
                               :events (fn [{:keys [_id filter]}]
                                         (if (get filter "toolsListChanged")
                                           [{"method" "notifications/tools/list_changed"}
                                            {"method" "notifications/tools/list_changed"}]
                                           []))}}))

(deftest subscriptions-listen-seam-test
  (let [req (modern-req "subscriptions/listen"
                        {"notifications"
                         {:tools-list-changed true
                          :prompts-list-changed true
                          :resources-list-changed true
                          :resource-subscriptions ["mem://note" "mem://secret"]}})]
    (testing "返回订阅 seam，filter 是请求 ∩ server 声明"
      (let [sub (srv/handle-message (subscription-server) req)]
        (is (instance? im.ttalk.agent.mcp.server.Subscription sub))
        (is (true? (:subscription sub)))
        (is (= 1 (:id sub)))
        (is (= {"toolsListChanged" true
                "resourcesListChanged" true
                "resourceSubscriptions" ["mem://note"]}
               (:filter sub)))
        (is (= 2 (count ((:events sub))))))
      (testing "serve-subscription! 顺序是 ack → events → graceful close"
        (let [sub (srv/handle-message (subscription-server) req)
              frames (atom [])]
          (is (= 4 (srv/serve-subscription! sub #(swap! frames conj %))))
          (let [[ack ev-1 ev-2 close] @frames]
            (is (= "notifications/subscriptions/acknowledged" (get ack "method")))
            (is (every? #(= 1 (p/subscription-id-of %)) [ack ev-1 ev-2]))
            (is (= "notifications/tools/list_changed" (get ev-1 "method")))
            (is (= "notifications/tools/list_changed" (get ev-2 "method")))
            (is (= 1 (get close "id")))
            (is (= 1 (get-in close ["result" "_meta" p/meta-subscription-id])))
            (is (contains? (get close "result") "resultType"))))))

    (testing "没有 server 支持的 filter → invalid params"
      (let [e (error-of (srv/handle-message
                         (subscription-server)
                         (modern-req "subscriptions/listen"
                                     {"notifications" {:prompts-list-changed true}})))]
        (is (= -32602 (get e "code")))))

    (testing "没声明 subscriptions → invalid params"
      (let [e (error-of (srv/handle-message
                         (test-server)
                         (modern-req "subscriptions/listen"
                                     {"notifications" {:tools-list-changed true}})))]
        (is (= -32602 (get e "code")))))))

(deftest cache-hints-test
  (testing "装配期拒绝非法 TTL / scope"
    (is (thrown? clojure.lang.ExceptionInfo
                 (srv/server {:cache-hints {:default {:ttl-ms -1 :cache-scope :private}}})))
    (is (thrown? clojure.lang.ExceptionInfo
                 (srv/server {:cache-hints {:default {:ttl-ms 1 :cache-scope :internal}}})))
    (is (thrown? clojure.lang.ExceptionInfo
                 (srv/server {:cache-hints {:resources {1 {:ttl-ms 1 :cache-scope :private}}}}))))

  (let [s (srv/server
           {:tools [weather-tool]
            :resources [{:uri "mem://note" :name "note" :read (fn [_] "note")}]
            :resource-templates [{:uri-template "mem://notes/{id}" :name "note template"}]
            :cache-hints {:default {:ttl-ms 60000 :cache-scope :private}
                          :ops {:tools-list {:ttl-ms 300000 :cache-scope :public}
                                :resources-templates {:ttl-ms 120000 :cache-scope :private}}
                          :resources {"mem://note" {:ttl-ms 1000 :cache-scope :private}}}})]
    (testing "modern discovery 用 default，仍是精确 wire 字段"
      (let [r (result-of (srv/handle-message s (modern-req "server/discover")))]
        (is (= 60000 (get r "ttlMs")))
        (is (= "private" (get r "cacheScope")))))

    (testing "operation hint 比 default 更具体；resource URI 又比 operation 更具体"
      (let [list-result (result-of (srv/handle-message
                                    s (modern-req "tools/list")))
            template-result (result-of (srv/handle-message
                                        s (modern-req "resources/templates/list")))
            read-result (result-of (srv/handle-message
                                    s (modern-req "resources/read" {"uri" "mem://note"})))]
        (is (= 300000 (get list-result "ttlMs")))
        (is (= "public" (get list-result "cacheScope")))
        (is (= 120000 (get template-result "ttlMs")))
        (is (= 1000 (get read-result "ttlMs")))))

    (testing "legacy 响应永远不带 cache hint"
      (let [legacy (fn [method params]
                     (result-of (srv/handle-message
                                 s {"jsonrpc" "2.0" "id" 1 "method" method
                                    "params" params})))]
        (is (nil? (get (legacy "tools/list" {}) "ttlMs")))
        (is (nil? (get (legacy "tools/list" {}) "cacheScope")))
        (is (nil? (get (legacy "resources/read" {"uri" "mem://note"}) "ttlMs")))))))
