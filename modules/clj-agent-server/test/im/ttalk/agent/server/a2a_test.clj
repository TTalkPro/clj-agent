(ns im.ttalk.agent.server.a2a-test
  "A2A 的 Ring 端点（designs/a2a-module.md §6）：真起 Jetty，用 clj-agent-a2a 自己的客户端走 JSON-RPC 与 HTTP+JSON 两种绑定；
   另用 JDK HttpClient 打原始请求核对线上细节（版本、扩展、名片 ETag、错误体、SSE 帧），起本地 webhook 接收端核对推送；
   同一套路由换 http-kit（+ 流式垫片）跑流式；远端 agent 工具经 A2A 调另一个 clj-agent。"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [cheshire.core :as json]
            [im.ttalk.agent.a2a.client :as client]
            [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.a2a.executor.agent :as agent-exec]
            [im.ttalk.agent.a2a.server :as a2a]
            [im.ttalk.agent.a2a.task :as task]
            [im.ttalk.agent.a2a.tools :as a2a-tools]
            [im.ttalk.agent.chat-client :as chat-client]
            [im.ttalk.agent.model.response :as response]
            [im.ttalk.agent.react :as react]
            [im.ttalk.agent.server.a2a :as a2a-http]
            [im.ttalk.agent.server.adapter.http-kit :as hk-shim]
            [im.ttalk.agent.server.http :as nhttp]
            [im.ttalk.agent.server.jetty :as jetty]
            [im.ttalk.agent.server.routing :as routing])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse HttpResponse$BodyHandlers)
           (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(def ^:private api-key "sk-e2e-key")
(def ^:private hooks (LinkedBlockingQueue.))
(def ^:dynamic *env* nil)

(defn- executor [{:keys [message task extensions]}]
  (case (c/message-text message)
    "ask" [:input-required "name?"]
    "block" (Thread/sleep 600000)
    "slow" (do (task/working! task "thinking")
               (Thread/sleep 100)
               (task/add-artifact! task "slow result")
               [:ok "final"])
    "ext" [:ok (str/join "," extensions)]
    "msg" [:message "just a message"]
    [:ok (str "echo: " (c/message-text message))]))

(defn- authenticate [req]
  (if (= (str "Bearer " api-key) (get (:headers req) "authorization"))
    {:owner "key:e2e" :authenticated? true}
    {:owner "anonymous" :authenticated? false}))

(defn- hook-handler [req]
  (.offer hooks {:headers (:headers req) :body (nhttp/read-body-string req 1048576)})
  {:status 200 :body ""})

(defn- with-env [f]
  (let [handler (atom nil)
        web (jetty/start (fn [req] (@handler req)) {:port 0})
        base (str/replace (jetty/base-address web) #"/$" "")
        srv (a2a/server {:card {:name "e2e" :description "e2e agent"
                                :interfaces [{:url (str base "/a2a") :binding :jsonrpc}
                                             {:url (str base "/a2a/rest") :binding :http-json}]
                                :extensions [{:uri "urn:e2e:opt"}]}
                         :extended-card {:description "for authenticated callers"}
                         :executor executor
                         :authenticate authenticate
                         :allow-private-webhooks? true
                         :blocking-timeout-ms 5000
                         :push {:retries 0}})]
    (reset! handler (routing/router (conj (a2a-http/routes srv {:heartbeat-ms 1000}) ["POST" "/hook" hook-handler])))
    (try (binding [*env* {:base base :srv srv}] (f))
         (finally (jetty/stop! web) (a2a/close! srv)))))

(use-fixtures :once with-env)

(defn- cl [binding] (client/connect (:base *env*) {:bindings [binding]}))
(defn- msg [text] (client/text-message text))
(defn- state [t] (get-in t ["status" "state"]))
(defn- remote-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo ex (:type (client/remote-error ex)))))

;; ── 客户端用例（两种绑定各跑一遍）────────────────────

(defn- client-cases [b]
  (let [c (cl b)
        keyed (assoc c :api-key api-key)]
    (testing (str b ": 阻塞发送")
      (let [t (get (client/send-message c (msg "hello")) "task")]
        (is (= "TASK_STATE_COMPLETED" (state t)))
        (is (= [{"text" "echo: hello"}] (get-in t ["artifacts" 0 "parts"])))))
    (testing (str b ": input-required 多轮")
      (let [t1 (get (client/send-message c (msg "ask")) "task")
            t2 (get (client/send-message c (msg "Ada") {:task-id (get t1 "id") :context-id (get t1 "contextId")}) "task")]
        (is (= "TASK_STATE_INPUT_REQUIRED" (state t1)))
        (is (= "TASK_STATE_COMPLETED" (state t2)))))
    (testing (str b ": 流式发送，回调逐个收事件，返回聚合任务")
      (let [evs (atom [])
            t (get (client/send-streaming-message c (msg "slow") {:on-event #(swap! evs conj %)}) "task")]
        (is (= "TASK_STATE_COMPLETED" (state t)))
        (is (= 2 (count (get t "artifacts"))))
        (is (contains? (first @evs) "task"))
        (is (>= (count @evs) 5))))
    (testing (str b ": Get / List / Cancel / Subscribe")
      (let [t (get (client/send-message c (msg "block") {:return-immediately? true}) "task")
            id (get t "id")
            first-ev (promise)
            sub (future (client/subscribe-to-task c id {:on-event #(deliver first-ev %)}))]
        (is (= id (get (client/get-task c id {:history-length 1}) "id")))
        (is (= 1 (get (client/list-tasks c {:context-id (get t "contextId") :page-size 10}) "totalSize")))
        (is (contains? (deref first-ev 5000 nil) "task"))
        (is (= "TASK_STATE_CANCELED" (state (client/cancel-task c id))))
        (is (= "TASK_STATE_CANCELED" (state (get (deref sub 5000 nil) "task"))))
        (is (= :task-not-cancelable (remote-type #(client/cancel-task c id))))
        (is (= :task-not-found (remote-type #(client/get-task c "task_missing"))))))
    (testing (str b ": 推送配置 CRUD + 投递到 webhook（带认证头与 token）")
      (.clear hooks)
      (let [t (get (client/send-message c (msg "ask")) "task")
            id (get t "id")
            cfg (client/create-push-config c id {"url" (str (:base *env*) "/hook") "token" "tok-1"
                                                 "authentication" {"scheme" "Bearer" "credentials" "hook-secret"}})
            cid (get cfg "id")]
        (is (= 1 (count (get (client/list-push-configs c id {}) "configs"))))
        (is (= cid (get (client/get-push-config c id cid) "id")))
        (client/send-message c (msg "Ada") {:task-id id})
        (let [posts (loop [acc []]
                      (if-let [p (.poll hooks 5 TimeUnit/SECONDS)]
                        (let [acc (conj acc p)]
                          (if (= "TASK_STATE_COMPLETED" (get-in (json/parse-string (:body p)) ["statusUpdate" "status" "state"]))
                            acc
                            (recur acc)))
                        acc))
              {:keys [headers]} (first posts)]
          (is (>= (count posts) 2))
          (is (= "Bearer hook-secret" (get headers "authorization")))
          (is (= "tok-1" (get headers "x-a2a-notification-token")))
          (is (str/starts-with? (get headers "content-type") "application/a2a+json")))
        (client/delete-push-config c id cid)
        (is (empty? (get (client/list-push-configs c id {}) "configs")))))
    (testing (str b ": 扩展名片：匿名被拒，带 Key 可取")
      (is (= :unauthenticated (remote-type #(client/get-extended-agent-card c))))
      (is (= "for authenticated callers" (get (client/get-extended-agent-card keyed) "description"))))
    (testing (str b ": 不同调用者互相隔离")
      (let [id (get-in (client/send-message keyed (msg "mine")) ["task" "id"])]
        (is (some? (client/get-task keyed id)))
        (is (= :task-not-found (remote-type #(client/get-task c id))))))
    (testing (str b ": 扩展协商：声明的扩展交给执行器")
      (is (= [{"text" "urn:e2e:opt"}]
             (get-in (client/send-message (assoc c :extensions ["urn:e2e:opt" "urn:unknown"]) (msg "ext"))
                     ["task" "artifacts" 0 "parts"]))))
    (testing (str b ": 只回 Message：阻塞与流式都拿到 message")
      (is (= "just a message" (c/message-text (get (client/send-message c (msg "msg")) "message"))))
      (let [evs (atom [])]
        (is (contains? (client/send-streaming-message c (msg "msg") {:on-event #(swap! evs conj %)}) "message"))
        (is (= 1 (count @evs)))))
    (testing (str b ": 参数错误映射为 InvalidParams")
      (is (= :invalid-params (remote-type #(client/call c :send-message {"message" {"role" "ROLE_USER"}})))))))

(deftest jsonrpc-binding (client-cases :jsonrpc))
(deftest http-json-binding (client-cases :http-json))

;; ── 原始 HTTP ────────────────────────────────────────

(def ^:private ^HttpClient http-client (HttpClient/newHttpClient))

(defn- http
  ([method url] (http method url {} nil))
  ([method url headers body]
   (let [b (HttpRequest/newBuilder (URI/create url))]
     (doseq [[k v] headers] (.header b k v))
     (case method
       :get (.GET b)
       :post (.POST b (HttpRequest$BodyPublishers/ofString (or body "")))
       :delete (.DELETE b))
     (let [^HttpResponse r (.send http-client (.build b) (HttpResponse$BodyHandlers/ofString))]
       {:status (.statusCode r)
        :headers (into {} (map (fn [[k v]] [(str/lower-case k) (first v)])) (.map (.headers r)))
        :body (.body r)}))))

(defn- rpc [method params]
  (json/generate-string {"jsonrpc" "2.0" "id" 1 "method" method "params" params}))

(deftest agent-card-endpoint
  (let [url (str (:base *env*) "/.well-known/agent-card.json")
        {:keys [status headers body]} (http :get url)
        card (json/parse-string body)]
    (is (= 200 status))
    (is (= "1.0" (get-in card ["supportedInterfaces" 0 "protocolVersion"])))
    (is (= 304 (:status (http :get url {"If-None-Match" (get headers "etag")} nil))))))

(deftest version-negotiation
  (let [base (:base *env*)
        req (rpc "GetTask" {"id" "x"})]
    (is (= -32001 (get-in (json/parse-string (:body (http :post (str base "/a2a") {} req))) ["error" "code"])) "缺头按 1.0")
    (is (= -32009 (get-in (json/parse-string (:body (http :post (str base "/a2a") {"A2A-Version" "0.3"} req))) ["error" "code"])))
    (let [r (http :get (str base "/a2a/rest/tasks/x?A2A-Version=0.3"))]
      (is (= 400 (:status r)))
      (is (= "FAILED_PRECONDITION" (get-in (json/parse-string (:body r)) ["error" "status"]))))
    (is (= 404 (:status (http :get (str base "/a2a/rest/tasks/x")))))))

(deftest jsonrpc-edge-cases
  (let [url (str (:base *env*) "/a2a")]
    (is (= -32700 (get-in (json/parse-string (:body (http :post url {} "{not json"))) ["error" "code"])))
    (is (= -32601 (get-in (json/parse-string (:body (http :post url {} (rpc "message/send" {})))) ["error" "code"])))
    (let [batch (str "[" (rpc "GetTask" {"id" "a"}) "," (rpc "ListTasks" {}) ",1]")
          [r1 r2 r3] (json/parse-string (:body (http :post url {} batch)))]
      (is (= -32001 (get-in r1 ["error" "code"])))
      (is (contains? (get r2 "result") "tasks"))
      (is (= -32600 (get-in r3 ["error" "code"]))))))

(deftest rest-error-body
  (let [{:keys [status headers body]} (http :get (str (:base *env*) "/a2a/rest/tasks/none"))
        e (get (json/parse-string body) "error")]
    (is (= 404 status))
    (is (= "application/a2a+json" (get headers "content-type")))
    (is (= "NOT_FOUND" (get e "status")))
    (is (= "TASK_NOT_FOUND" (get-in e ["details" 0 "reason"])))))

(deftest jsonrpc-sse-frames
  (let [{:keys [headers body]} (http :post (str (:base *env*) "/a2a") {}
                                     (rpc "SendStreamingMessage" {"message" (msg "hi")}))
        frames (remove str/blank? (str/split body #"\n\n"))]
    (is (str/starts-with? (get headers "content-type") "text/event-stream"))
    (is (every? #(str/starts-with? % "data: ") frames))
    (is (contains? (get (json/parse-string (subs (first frames) 6)) "result") "task"))))

(deftest extension-header-echo
  (let [{:keys [headers]} (http :post (str (:base *env*) "/a2a") {"A2A-Extensions" "urn:e2e:opt, urn:nope"}
                                (rpc "ListTasks" {}))]
    (is (= "urn:e2e:opt" (get headers "a2a-extensions")))))

;; ── 换一个 Ring 服务端：http-kit（+ 流式垫片）────────

(deftest runs-on-http-kit
  (let [srv (a2a/server {:card {:name "hk" :description "http-kit host" :url "http://127.0.0.1/a2a"}
                         :executor executor})
        port (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s))
        stop ((requiring-resolve 'org.httpkit.server/run-server)
              (hk-shim/wrap-streaming (a2a-http/handler srv {:heartbeat-ms 1000})) {:port port})
        base (str "http://127.0.0.1:" port)]
    (try
      (doseq [b [:jsonrpc :http-json]]
        (let [cl (client/client (str base (if (= b :jsonrpc) "/a2a" "/a2a/rest")) {:binding b})
              evs (atom [])]
          (is (= "TASK_STATE_COMPLETED" (state (get (client/send-message cl (msg "hello")) "task"))) (name b))
          (is (= "TASK_STATE_COMPLETED"
                 (state (get (client/send-streaming-message cl (msg "slow") {:on-event #(swap! evs conj %)}) "task")))
              (name b))
          (is (>= (count @evs) 5) (name b))))
      (finally (stop) (a2a/close! srv)))))

;; ── 远端 agent ⇒ clj-agent 工具 ─────────────────────

(deftest remote-agent-tool-end-to-end
  (testing "一个 clj-agent 把问题委派给另一个经 A2A 暴露的 clj-agent"
    (let [handler (atom nil)
          web (jetty/start (fn [req] (@handler req)) {:port 0})
          base (str/replace (jetty/base-address web) #"/$" "")
          remote-cc (chat-client/build-chat-client
                      {:chat-model {:chat-fn (fn [messages _]
                                               (response/make-response
                                                 :text (str "远端收到：" (:content (last (filter #(= :user (:role %)) messages))))))}})
          srv (a2a/server {:card {:name "Weather Agent" :description "Answers weather questions" :url (str base "/a2a")}
                           :executor (agent-exec/executor remote-cc {})})]
      (reset! handler (a2a-http/handler srv {}))
      (try
        (let [tool (a2a-tools/remote-agent-tool (client/connect base {}) {})]
          (is (= "ask_weather_agent" (:name tool)))
          (is (= "Answers weather questions" (:description tool)))
          (is (= "远端收到：杭州天气" ((:handler tool) {:message "杭州天气"} nil)))
          (testing "主 agent 的工具循环里调用远端 agent"
            (let [main-cc (chat-client/build-chat-client
                            {:chat-model {:chat-fn (fn [messages _]
                                                     (if-let [r (some #(when (= :tool (:role %)) (:content %)) messages)]
                                                       (response/make-response :text (str "远端说：" r))
                                                       (response/make-response
                                                         :text nil
                                                         :tool-calls [{:id "c1" :name (:name tool)
                                                                       :args {:message "杭州天气"}}])))}
                             :tools [tool]})
                  r (react/invoke main-cc nil [{:role :user :content "帮我问问天气"}] {})]
              (is (= :completed (:status r)))
              (is (= "远端说：远端收到：杭州天气" (response/response-text (:response r)))))))
        (finally (jetty/stop! web) (a2a/close! srv))))))
