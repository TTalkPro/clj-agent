(ns im.ttalk.agent.a2a.client
  "A2A 1.0 客户端（designs/a2a-module.md §5）：JSON-RPC 与 HTTP+JSON 两种绑定、全部 11 个操作。
   HTTP 走 clj-http 的 transport 契约（缺省 JDK；与 clj-agent provider 同一套口径）：一元调用用 `:request`，
   SSE 用 `:stream-lines`。

   ```clojure
   (def c (client/connect \"https://agent.example.com\" {:api-key \"…\"}))   ; 取名片、按名片顺序挑接口
   (client/send-message c (client/text-message \"hi\"))                     ; => {\"task\" …} 或 {\"message\" …}
   (client/send-streaming-message c msg {:on-event (fn [sr] …)})            ; => 聚合后的 {\"task\" …} / {\"message\" …}
   (client/client \"https://host/a2a/rest\" {:binding :http-json})            ; 直接指定端点
   ```

   选项：:http-transport（clj-http transport map，缺省 JDK）、:headers、:api-key（Bearer）、:extensions、:timeout-ms（缺省 30000；
   流式缺省 300000 的空闲上限）、:tenant、:bindings（connect 的偏好，缺省 [:jsonrpc :http-json]）。

   错误：对端 A2A 错误 ⇒ ex-info，`(errors/kind e)` = :remote-error，`(remote-error e)` = `{:type :message :metadata}`；
   传输失败 ⇒ `(errors/kind e)` = :transport-error（cause 是 transport 的异常）。"
  (:require [clojure.string :as str]
            [im.ttalk.agent.a2a.card :as card]
            [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.a2a.errors :as e]
            [im.ttalk.agent.a2a.jsonrpc :as jsonrpc]
            [im.ttalk.agent.a2a.rest :as rest]
            [im.ttalk.agent.a2a.types :as types]
            [cheshire.core :as json]
            [im.ttalk.http.transport :as ht]
            [im.ttalk.http.jdk-transport :as jdk])
  (:import (java.net URLEncoder)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CompletableFuture ExecutionException)))

(set! *warn-on-reflection* true)

(def ^:private card-path "/.well-known/agent-card.json")

(defn- strip-slash [^String u] (if (str/ends-with? u "/") (subs u 0 (dec (count u))) u))

(defn- transport-error [^Throwable t]
  (e/lib-error :transport-error (str "调用远端 A2A agent 失败：" (or (ex-message t) (.getName (class t)))) nil t))

(defn- transport-of [opts] (or (:http-transport opts) (jdk/transport)))

;; ── 发现与连接 ────────────────────────────────────────

(defn get-agent-card
  "从完整 URL 取名片并校验。opts：:transport :headers :timeout-ms。"
  [url opts]
  (let [resp (try (ht/request (transport-of opts) {:method :get :url (str url) :headers (or (:headers opts) {})
                                                   :as :string :timeout-ms (or (:timeout-ms opts) 30000)})
                  (catch Exception t (throw (transport-error t))))]
    (if (<= 200 (long (:status resp)) 299)
      (card/decode (:body resp))
      (throw (e/lib-error :invalid-agent-card (str "取远端 Agent Card 失败：HTTP " (:status resp)))))))

(defn discover
  "取 `base-url` + /.well-known/agent-card.json。"
  ([base-url] (discover base-url nil))
  ([base-url opts] (get-agent-card (str (strip-slash (str base-url)) card-path) opts)))

(defn client
  "直接指定端点。opts：:binding（:jsonrpc | :http-json，缺省 :jsonrpc）及 ns 文档里的选项。"
  [url opts]
  (merge (select-keys opts [:http-transport :headers :api-key :extensions :timeout-ms :tenant])
         {:url (strip-slash (str url))
          :binding (card/binding-name (or (:binding opts) :jsonrpc))
          :version (or (:version opts) types/protocol-version)}))

(defn connect
  "发现（或直接用给定的名片 map）并按名片顺序挑双方都支持的接口。"
  [base-url-or-card opts]
  (let [card (if (map? base-url-or-card) base-url-or-card (discover base-url-or-card opts))
        iface (card/select-interface card opts)]
    (cond-> (assoc (client (get iface "url") (assoc opts :binding (get iface "protocolBinding"))) :card card)
      (get iface "tenant") (assoc :tenant (get iface "tenant")))))

;; ── 请求构造 ──────────────────────────────────────────

(defn- common-headers [cl content-type]
  (cond-> (merge {"content-type" content-type "a2a-version" (:version cl types/protocol-version)}
                 (:headers cl))
    (seq (:extensions cl)) (assoc "a2a-extensions" (str/join ", " (:extensions cl)))
    (:api-key cl) (assoc "authorization" (str "Bearer " (:api-key cl)))))

(defn- with-tenant [cl params]
  (if (and (:tenant cl) (not (contains? params "tenant"))) (assoc params "tenant" (:tenant cl)) params))

(defn- enc ^String [s] (str/replace (URLEncoder/encode (str s) StandardCharsets/UTF_8) "+" "%20"))

(defn- query-string [params]
  (str/join "&" (for [[k v] (sort-by key params)]
                  (str (enc k) "=" (enc (cond (boolean? v) (if v "true" "false") (keyword? v) (name v) :else v))))))

(defn- request-map
  "⇒ clj-http 请求（不含 :as）。"
  [cl op params accept]
  (let [params (with-tenant cl params)]
    (if (= "JSONRPC" (:binding cl))
      {:method :post :url (:url cl)
       :headers (cond-> (common-headers cl "application/json") accept (assoc "accept" accept))
       :body (json/generate-string {"jsonrpc" "2.0" "id" (c/gen-id "req") "method" (jsonrpc/op->method op) "params" params})}
      (let [[m path] (rest/path-for op params)
            rest-params (apply dissoc params (rest/path-keys op))
            url (str (:url cl) path)]
        (if (#{"GET" "DELETE"} m)
          {:method (keyword (str/lower-case m))
           :url (if (seq rest-params) (str url "?" (query-string rest-params)) url)
           :headers (cond-> (common-headers cl "application/a2a+json") accept (assoc "accept" accept))}
          {:method :post :url url
           :headers (cond-> (common-headers cl "application/a2a+json") accept (assoc "accept" accept))
           :body (json/generate-string rest-params)})))))

(defn- parse-body [s]
  (cond (map? s) s
        (or (nil? s) (= "" s)) {}
        :else (try (json/parse-string (str s)) (catch Exception _ s))))

;; ── 一元调用 ──────────────────────────────────────────

(defn call
  "通用调用（非流式操作）⇒ 结果 JSON；错误按 ns 文档抛。"
  [cl op params]
  (let [req (assoc (request-map cl op params nil) :as :string :timeout-ms (or (:timeout-ms cl) 30000))
        resp (try (ht/request (transport-of cl) req) (catch Exception t (throw (transport-error t))))
        status (long (:status resp))
        body (parse-body (:body resp))]
    (if (= "JSONRPC" (:binding cl))
      (cond
        (and (map? body) (contains? body "result")) (get body "result")
        (and (map? body) (map? (get body "error"))) (throw (e/remote-exception (e/from-jsonrpc (get body "error"))))
        :else (throw (e/remote-exception (e/error :invalid-agent-response (str "malformed JSON-RPC response (HTTP " status ")")))))
      (if (<= 200 status 299)
        body
        (throw (e/remote-exception (e/from-http status body)))))))

;; ── 流式 ──────────────────────────────────────────────

(defn- aggregate
  "StreamResponse ⇒ 聚合成 {\"task\" …} / {\"message\" …}。"
  [acc sr]
  (cond
    (contains? sr "task") {"task" (get sr "task")}
    (contains? sr "message") {"message" (get sr "message")}
    :else
    (let [ev (or (get sr "statusUpdate") (get sr "artifactUpdate"))
          t (or (get acc "task") {"id" (get ev "taskId") "contextId" (get ev "contextId")
                                  "status" {"state" "TASK_STATE_UNSPECIFIED"}})]
      (if (contains? sr "statusUpdate")
        {"task" (assoc t "status" (get ev "status"))}
        (let [art (get ev "artifact")
              aid (get art "artifactId")
              arts (vec (get t "artifacts"))
              i (first (keep-indexed (fn [i a] (when (= aid (get a "artifactId")) i)) arts))
              arts' (cond (nil? i) (conj arts art)
                          (get ev "append") (update arts i #(assoc % "parts" (into (vec (get % "parts")) (get art "parts"))))
                          :else (assoc arts i art))]
          {"task" (assoc t "artifacts" arts')})))))

(defn- stream
  [cl op params {:keys [on-event]}]
  (let [jsonrpc? (= "JSONRPC" (:binding cl))
        state (atom {:data [] :result nil :error nil :raw []})
        cancel-p (promise)
        dispatch! (fn []
                    (let [{:keys [data]} @state]
                      (when (seq data)
                        (swap! state assoc :data [])
                        (let [payload (try (json/parse-string (str/join "\n" data)) (catch Exception _ nil))
                              sr (cond (not (map? payload)) nil
                                       (and jsonrpc? (contains? payload "result")) (get payload "result")
                                       (and jsonrpc? (map? (get payload "error")))
                                       (do (swap! state assoc :error (e/from-jsonrpc (get payload "error"))) nil)
                                       (map? (get payload "error")) (do (swap! state assoc :error (e/from-http 500 payload)) nil)
                                       :else payload)]
                          (if sr
                            (do (swap! state update :result aggregate sr)
                                (when (and on-event (= :stop (on-event sr)) (realized? cancel-p)) (@cancel-p)))
                            (when (and (:error @state) (realized? cancel-p)) (@cancel-p)))))))
        on-line (fn [^String line]
                  (cond
                    (= "" line) (dispatch!)
                    (str/starts-with? line "data:") (swap! state update :data conj
                                                           (let [v (subs line 5)] (if (str/starts-with? v " ") (subs v 1) v)))
                    (str/starts-with? line ":") nil
                    :else (swap! state update :raw conj line)))
        req (assoc (request-map cl op params "text/event-stream")
                   :on-line on-line
                   :idle-ms (or (:timeout-ms cl) 300000))
        {:keys [future cancel]} (try (ht/stream-lines (transport-of cl) req)
                                     (catch Exception t (throw (transport-error t))))
        _ (deliver cancel-p cancel)
        done (try (.get ^CompletableFuture future)
                  (catch java.util.concurrent.CancellationException _ ::cancelled)
                  (catch ExecutionException x (throw (transport-error (or (.getCause x) x)))))]
    (dispatch!)
    (let [{:keys [result error raw]} @state]
      (cond
        error (throw (e/remote-exception error))
        (and (map? done) (not (<= 200 (long (:status done)) 299)))
        (let [body (parse-body (:body done))]
          (throw (e/remote-exception (if (and jsonrpc? (map? body) (map? (get body "error")))
                                       (e/from-jsonrpc (get body "error"))
                                       (e/from-http (:status done) body)))))
        result result
        :else
        ;; 没有任何 SSE 事件：对端可能直接回了一个 JSON 错误
        (let [body (parse-body (str/join "\n" raw))]
          (throw (e/remote-exception
                   (cond (and jsonrpc? (map? body) (map? (get body "error"))) (e/from-jsonrpc (get body "error"))
                         (and (map? body) (map? (get body "error"))) (e/from-http 500 body)
                         :else (e/error :invalid-agent-response "empty stream")))))))))

;; ── 操作 ──────────────────────────────────────────────

(defn text-message
  "用户文本消息（自动 messageId）。"
  ([text] (c/text-message :user text))
  ([text role] (c/text-message role text)))

(defn- send-params [message {:keys [context-id task-id history-length return-immediately? accepted-output-modes
                                    push-config metadata]}]
  (let [m (cond-> (merge {"messageId" (c/generate-message-id)} message)
            context-id (assoc "contextId" context-id)
            task-id (assoc "taskId" task-id))
        conf (cond-> {}
               (seq accepted-output-modes) (assoc "acceptedOutputModes" (vec accepted-output-modes))
               history-length (assoc "historyLength" history-length)
               (some? return-immediately?) (assoc "returnImmediately" return-immediately?)
               push-config (assoc "taskPushNotificationConfig" push-config))]
    (cond-> {"message" m}
      (seq conf) (assoc "configuration" conf)
      (seq metadata) (assoc "metadata" metadata))))

(defn send-message
  "SendMessage（阻塞，缺省等到终态 / 中断态）。opts：:context-id :task-id（续接）:history-length
   :return-immediately? :accepted-output-modes :push-config :metadata。"
  ([cl message] (send-message cl message nil))
  ([cl message opts] (call cl :send-message (send-params message opts))))

(defn send-streaming-message
  "SendStreamingMessage：:on-event 逐个收 StreamResponse（回 :stop 提前断开）；返回聚合结果。其余选项同 send-message。"
  [cl message opts]
  (stream cl :send-streaming-message (send-params message opts) opts))

(defn get-task
  "GetTask（opts：:history-length）。"
  ([cl id] (get-task cl id nil))
  ([cl id {:keys [history-length]}]
   (call cl :get-task (cond-> {"id" id} history-length (assoc "historyLength" history-length)))))

(defn list-tasks
  "ListTasks。filters：:context-id :status（关键字或枚举名）:page-size :page-token :history-length
   :status-timestamp-after（毫秒或 ISO 串）:include-artifacts?。"
  [cl {:keys [context-id status page-size page-token history-length status-timestamp-after include-artifacts?]}]
  (call cl :list-tasks
        (cond-> {}
          context-id (assoc "contextId" context-id)
          status (assoc "status" (if (keyword? status) (types/state->str status) status))
          page-size (assoc "pageSize" page-size)
          page-token (assoc "pageToken" page-token)
          history-length (assoc "historyLength" history-length)
          status-timestamp-after (assoc "statusTimestampAfter" (if (integer? status-timestamp-after)
                                                                 (types/ms->iso status-timestamp-after)
                                                                 status-timestamp-after))
          (some? include-artifacts?) (assoc "includeArtifacts" include-artifacts?))))

(defn cancel-task "CancelTask。" [cl id] (call cl :cancel-task {"id" id}))

(defn subscribe-to-task
  "SubscribeToTask：:on-event 逐个收 StreamResponse；返回聚合结果（流在任务终态时结束）。"
  [cl id opts]
  (stream cl :subscribe-to-task {"id" id} opts))

(defn create-push-config
  "CreateTaskPushNotificationConfig（config：{\"url\" … \"token\" … \"authentication\" … \"id\" …}）。"
  [cl task-id config]
  (call cl :create-push-config (assoc config "taskId" task-id)))

(defn get-push-config "GetTaskPushNotificationConfig。" [cl task-id id]
  (call cl :get-push-config {"taskId" task-id "id" id}))

(defn list-push-configs
  "ListTaskPushNotificationConfigs（opts：:page-size :page-token）。"
  [cl task-id {:keys [page-size page-token]}]
  (call cl :list-push-configs (cond-> {"taskId" task-id}
                                page-size (assoc "pageSize" page-size)
                                page-token (assoc "pageToken" page-token))))

(defn delete-push-config "DeleteTaskPushNotificationConfig。" [cl task-id id]
  (call cl :delete-push-config {"taskId" task-id "id" id}))

(defn get-extended-agent-card "GetExtendedAgentCard。" [cl] (call cl :get-extended-agent-card {}))

(defn remote-error
  "ex-info 里的对端错误值 `{:type :message :metadata}`（不是对端错误 ⇒ nil）。"
  [ex]
  (e/remote-error ex))
