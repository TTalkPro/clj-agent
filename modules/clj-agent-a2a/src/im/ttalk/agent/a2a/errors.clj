(ns im.ttalk.agent.a2a.errors
  "A2A 1.0 线协议错误：错误表与两种绑定的渲染、对端错误的还原。

   错误值是普通 map：`{:type 关键字 :message 串 :metadata map}`。操作层内部用 `throw!` 抛（ex-info，
   ex-data 里 ::error 是这个 map），`handle` 边界接住后渲染：
   - JSON-RPC：`error = {code message data: [ErrorInfo]}`（规范 §9.5）；
   - HTTP+JSON：HTTP 状态码 + `google.rpc.Status` 体 `{\"error\": {code status message details}}`（§11.6）。
   客户端用 `from-jsonrpc` / `from-http` 还原成同一个 map，再经 `remote-exception` 抛给调用方。
   库级错误（配置、名片、传输）另走 `lib-error`。

   :type 取值：:task-not-found :task-not-cancelable :push-notification-not-supported :unsupported-operation
   :content-type-not-supported :invalid-agent-response :extended-agent-card-not-configured :extension-support-required
   :version-not-supported :parse-error :invalid-request :method-not-found :invalid-params :internal-error
   :unauthenticated :permission-denied :rate-limited，以及对端给了表外码时的 [:remote 码]。"
  (:require [clojure.string :as str]
            [im.ttalk.agent.a2a.types :as types]
            [cheshire.core :as json]))

(set! *warn-on-reflection* true)

(def ^:private error-info-type "type.googleapis.com/google.rpc.ErrorInfo")
(def ^:private bad-request-type "type.googleapis.com/google.rpc.BadRequest")

;; ── 构造 / 抛 ─────────────────────────────────────────

(defn error
  "错误值。"
  ([type message] (error type message nil))
  ([type message metadata]
   {:type type :message (str message) :metadata (or metadata {})}))

(defn throw!
  "抛协议错误（操作层内部用）。"
  ([type message] (throw! type message nil))
  ([type message metadata]
   (let [e (error type message metadata)]
     (throw (ex-info (:message e) {::error e})))))

(defn error-of
  "异常里的协议错误；不是 ⇒ nil。"
  [t]
  (::error (ex-data t)))

;; ── 查表 ──────────────────────────────────────────────

(def ^:private codes
  {:task-not-found -32001
   :task-not-cancelable -32002
   :push-notification-not-supported -32003
   :unsupported-operation -32004
   :content-type-not-supported -32005
   :invalid-agent-response -32006
   :extended-agent-card-not-configured -32007
   :extension-support-required -32008
   :version-not-supported -32009
   :parse-error -32700
   :invalid-request -32600
   :method-not-found -32601
   :invalid-params -32602
   :internal-error -32603
   ;; 认证 / 限流不是 A2A 定义的错误：沿用 beamai_a2a 的码位
   :unauthenticated -32010
   :permission-denied -32013
   :rate-limited -32020})

(def ^:private code->type
  (merge (into {} (map (fn [[k v]] [v k])) codes)
         {-32011 :unauthenticated -32012 :unauthenticated}))

(defn jsonrpc-code
  "JSON-RPC 错误码。"
  ^long [type]
  (if (vector? type) (long (second type)) (long (codes type))))

(defn http-status
  "HTTP 状态码（HTTP+JSON 绑定；JSON-RPC 下认证 / 限流也用它）。"
  ^long [type]
  (case type
    :task-not-found 404
    (:invalid-agent-response :internal-error) 500
    :unauthenticated 401
    :permission-denied 403
    :rate-limited 429
    :method-not-found 404
    (if (vector? type) 500 400)))

(defn grpc-status
  "google.rpc.Status 的 status 名。"
  ^String [type]
  (case type
    :task-not-found "NOT_FOUND"
    (:content-type-not-supported :parse-error :invalid-request :invalid-params) "INVALID_ARGUMENT"
    (:invalid-agent-response :internal-error) "INTERNAL"
    :method-not-found "UNIMPLEMENTED"
    :unauthenticated "UNAUTHENTICATED"
    :permission-denied "PERMISSION_DENIED"
    :rate-limited "RESOURCE_EXHAUSTED"
    (if (vector? type) "UNKNOWN" "FAILED_PRECONDITION")))

(def ^:private reasons
  {:task-not-found "TASK_NOT_FOUND"
   :task-not-cancelable "TASK_NOT_CANCELABLE"
   :push-notification-not-supported "PUSH_NOTIFICATION_NOT_SUPPORTED"
   :unsupported-operation "UNSUPPORTED_OPERATION"
   :content-type-not-supported "CONTENT_TYPE_NOT_SUPPORTED"
   :invalid-agent-response "INVALID_AGENT_RESPONSE"
   :extended-agent-card-not-configured "EXTENDED_AGENT_CARD_NOT_CONFIGURED"
   :extension-support-required "EXTENSION_SUPPORT_REQUIRED"
   :version-not-supported "VERSION_NOT_SUPPORTED"
   :unauthenticated "UNAUTHENTICATED"
   :permission-denied "PERMISSION_DENIED"
   :rate-limited "RATE_LIMITED"})

(def ^:private reason->type (into {} (map (fn [[k v]] [v k])) reasons))

(defn reason
  "ErrorInfo.reason（无 Error 后缀的 UPPER_SNAKE_CASE）；非 A2A 错误 ⇒ nil。"
  [type]
  (reasons type))

;; ── 渲染 ──────────────────────────────────────────────

(defn- ->str [v]
  (cond (string? v) v
        (keyword? v) (name v)
        (sequential? v) (str/join "," (map ->str v))
        :else (str v)))

(defn- details [{:keys [type message metadata]}]
  (if-let [r (reason type)]
    (let [info {"@type" error-info-type "reason" r "domain" types/a2a-domain}
          md (into {} (map (fn [[k v]] [(->str k) (->str v)])) metadata)]
      [(cond-> info (seq md) (assoc "metadata" md))])
    (if (= type :invalid-params)
      [{"@type" bad-request-type "fieldViolations" [{"description" message}]}]
      [])))

(defn jsonrpc-error-object
  "JSON-RPC 的 error 对象。"
  [{:keys [type message] :as e}]
  (let [ds (details e)]
    (cond-> {"code" (jsonrpc-code type) "message" message}
      (seq ds) (assoc "data" ds))))

(defn jsonrpc-response
  "完整的 JSON-RPC 错误响应。"
  [id e]
  {"jsonrpc" "2.0" "id" id "error" (jsonrpc-error-object e)})

(defn http-body
  "HTTP+JSON 错误体（google.rpc.Status）。"
  [{:keys [type message] :as e}]
  {"error" {"code" (http-status type) "status" (grpc-status type) "message" message "details" (details e)}})

;; ── 还原（客户端）─────────────────────────────────────

(defn- info-of [ds]
  (when (sequential? ds)
    (first (filter #(and (map? %) (= error-info-type (get % "@type"))) ds))))

(defn from-jsonrpc
  "JSON-RPC error 对象 ⇒ 错误值。"
  [obj]
  (if (and (map? obj) (integer? (get obj "code")))
    (let [code (long (get obj "code"))]
      (error (get code->type code [:remote code])
             (let [m (get obj "message")] (if (string? m) m ""))
             (or (get (info-of (get obj "data")) "metadata") {})))
    (error :invalid-agent-response "malformed JSON-RPC error" {:raw (pr-str obj)})))

(defn- status->type [status]
  (case (long status)
    400 :invalid-params 401 :unauthenticated 403 :permission-denied 404 :task-not-found
    429 :rate-limited 500 :internal-error
    [:remote status]))

(defn from-http
  "HTTP 状态码 + 响应体（map 或 JSON 串）⇒ 错误值。同为 400 的错误靠 ErrorInfo.reason 区分。"
  [status body]
  (let [body (if (string? body) (try (json/parse-string body) (catch Exception _ body)) body)]
    (if (and (map? body) (map? (get body "error")))
      (let [e (get body "error")
            info (info-of (get e "details"))
            type (or (some-> info (get "reason") reason->type) (status->type status))]
        (error type (let [m (get e "message")] (if (string? m) m "")) (or (get info "metadata") {})))
      (error (status->type status) (if (string? body) body (str "HTTP " status))))))

(defn lib-error
  "库级错误（配置、名片、签名、传输）：ex-info，`::kind` 是分类关键字，按它判别、不比对消息。
   kind：:missing-option :bad-card :invalid-agent-card :no-compatible-interface :sign-failed
         :remote-error :transport-error。"
  ([kind message] (lib-error kind message nil nil))
  ([kind message data] (lib-error kind message data nil))
  ([kind message data cause] (ex-info (str message) (assoc data ::kind kind) cause)))

(defn kind
  "库级错误的分类；不是 ⇒ nil。"
  [t]
  (::kind (ex-data t)))

(defn remote-exception
  "对端错误 ⇒ 抛给客户端调用方的 ex-info（`::kind :remote-error`，`::remote` 是错误值）。"
  [{:keys [type message] :as e}]
  (lib-error :remote-error
             (str "远端 A2A agent 返回错误 " (if (vector? type) (str (second type)) (name type)) "：" message)
             {::remote e}))

(defn remote-error
  "ex-info 里的对端错误值；不是对端错误 ⇒ nil。"
  [t]
  (::remote (ex-data t)))
