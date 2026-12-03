(ns im.ttalk.agent.a2a.ops
  "A2A 1.0 操作层（与绑定无关）：规范 §3 的 11 个抽象操作。入参是线上 JSON（串键）的请求消息，出参是线上 JSON 结果；
   JSON-RPC 与 HTTP+JSON 两个绑定都落到这里。操作在**调用方线程**里执行：阻塞 SendMessage 在这里等任务事件，
   流式操作回一个 stream，调用方用 `stream-next` 逐个取。

   `(handle srv op params ctx)` ⇒ `{:ok 结果}` / `{:stream s}` / `{:error 错误值}`（错误值见 im.ttalk.agent.a2a.errors）。
   op ∈ :send-message :send-streaming-message :get-task :list-tasks :cancel-task :subscribe-to-task
        :create-push-config :get-push-config :list-push-configs :delete-push-config :get-extended-agent-card。
   ctx（HTTP 层填）：`{:owner \"…\" :authenticated? 布尔 :extensions [URI…] :version \"1.0\"}`。

   读操作走存储；推进操作（续接、取消、订阅）经 server/activate（进程已退休的按记录重建）。
   SendMessage 的三种结局：只回 Message ⇒ `{\"message\" …}`；任务被提交 ⇒ `{\"task\" …}`；
   returnImmediately / 带推送配置 / 续接已有任务 ⇒ 任务一开始就提交。"
  (:require [clojure.string :as str]
            [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.a2a.errors :as e]
            [im.ttalk.agent.a2a.executor :as executor]
            [im.ttalk.agent.a2a.push :as push]
            [im.ttalk.agent.a2a.server :as server]
            [im.ttalk.agent.a2a.store :as store]
            [im.ttalk.agent.a2a.task :as task]
            [im.ttalk.agent.a2a.types :as types])
  (:import (java.util Base64)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(set! *warn-on-reflection* true)

(def operations
  [:send-message :send-streaming-message :get-task :list-tasks :cancel-task :subscribe-to-task
   :create-push-config :get-push-config :list-push-configs :delete-push-config :get-extended-agent-card])

(def ^:private default-page-size 50)
(def ^:private max-page-size 100)

;; ── 小助手 ────────────────────────────────────────────

(defn- cfg [srv] (server/config srv))

(defn- task-not-found [id] (e/throw! :task-not-found "Task not found" {:taskId id}))

(defn- req-string [p k]
  (let [v (get p k)]
    (if (and (string? v) (not= "" v)) v (e/throw! :invalid-params (str k " is required and must be a non-empty string")))))

(defn- opt-int [p k]
  (let [v (get p k)]
    (when (some? v)
      (or (c/decode-int v) (e/throw! :invalid-params (str k " must be an integer"))))))

(defn- opt-nonneg-int [p k]
  (let [n (opt-int p k)]
    (when (and n (neg? (long n))) (e/throw! :invalid-params (str k " must not be negative")))
    n))

(defn- tenant [p] (let [t (get p "tenant")] (when (and (string? t) (not= "" t)) t)))

(defn- scope [ctx p] {:owner (or (:owner ctx) "anonymous") :tenant (tenant p)})

(defn- encode-page-token [n]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) (.getBytes (str "o:" n) StandardCharsets/UTF_8)))

(defn- decode-page-token [t]
  (cond (or (nil? t) (= "" t)) 0
        (string? t) (try (let [s (String. (.decode (Base64/getUrlDecoder) ^String t) StandardCharsets/UTF_8)
                               [_ n] (re-matches #"o:(\d+)" s)]
                           (if n (Long/parseLong n) (e/throw! :invalid-params "invalid pageToken")))
                         (catch IllegalArgumentException _ (e/throw! :invalid-params "invalid pageToken")))
        :else (e/throw! :invalid-params "invalid pageToken")))

(defn- require-capability [srv cap]
  (when-not (get-in (cfg srv) [:capabilities cap])
    (if (= cap :push-notifications?)
      (e/throw! :push-notification-not-supported "push notifications are not supported")
      (e/throw! :unsupported-operation "streaming is not supported"))))

(defn- drain! [^LinkedBlockingQueue q] (.clear q))

;; ── 流 ────────────────────────────────────────────────

(defn- new-stream [t {:keys [sub queue]} mode first-events history-length]
  {:task t :sub sub :queue queue :mode mode :history-length history-length
   :pending (atom (vec first-events)) :closing (atom false) :closed (atom false)})

(defn- ends-stream? [mode state]
  (if (= mode :send)
    (or (types/terminal? state) (types/interrupted? state))
    (types/terminal? state)))

(defn stream-close!
  "关流（退订；临时任务还没结论时视为等待方离开 ⇒ 丢弃）。幂等。"
  [{:keys [task sub closed]}]
  (when (compare-and-set! closed false true)
    (when (task/provisional? task) (task/abandon! task))
    (task/unsubscribe! task sub))
  nil)

(defn stream-next
  "取下一个 StreamResponse ⇒ `[:event 包装]` / `:done`（流结束，已退订）/ `:timeout`（timeout-ms 内没事件）。"
  [{:keys [queue mode pending closing history-length task] :as s} timeout-ms]
  (cond
    (seq @pending) (let [ev (first @pending)] (swap! pending (comp vec rest)) [:event ev])
    @closing (do (stream-close! s) :done)
    :else
    ;; 丢弃（只回 Message）与发 :message 在同一把锁里 ⇒ 已丢弃时 :message 必已在队列里
    (let [gone? (task/discarded? task)]
      (if-let [[kind payload state] (.poll ^LinkedBlockingQueue queue (long (if gone? 0 timeout-ms)) TimeUnit/MILLISECONDS)]
        (case kind
          :task [:event (c/stream-response :task (c/encode-task payload {:history-length history-length}))]
          :message (do (reset! closing true) [:event (c/stream-response :message payload)])
          (do (when (and (= kind :status-update) (ends-stream? mode state)) (reset! closing true))
              [:event (c/stream-response kind payload)]))
        (if gone? (do (stream-close! s) :done) :timeout)))))

;; ── SendMessage / SendStreamingMessage ────────────────

(defn- media-type-accepted? [mt modes]
  (or (some #{"*/*"} modes) (some #{mt} modes)
      (let [[ty] (str/split mt #"/")] (some #{(str ty "/*")} modes))))

(defn- check-content-types [req srv]
  (let [{:keys [input-modes output-modes]} (cfg srv)
        accepted (:accepted-output-modes req)]
    (when (and (seq accepted)
               (not (or (some #{"*/*"} accepted) (some #{"*/*"} output-modes)
                        (some (set output-modes) accepted))))
      (e/throw! :content-type-not-supported "none of acceptedOutputModes is supported" {:supported output-modes}))
    (when-let [bad (first (keep #(let [mt (get % "mediaType")] (when (and mt (not (media-type-accepted? mt input-modes))) mt))
                                (get-in req [:message "parts"])))]
      (e/throw! :content-type-not-supported (str "unsupported input media type: " bad) {:supported input-modes}))))

(defn- terminal-error [id state]
  (e/throw! :unsupported-operation "task is in a terminal state"
            {:taskId id :state (types/state->str state)}))

(defn- continue-task [srv task-id msg sc]
  (let [[tag x] (or (server/activate srv task-id sc) (task-not-found task-id))
        t (case tag :ok x :terminal (terminal-error task-id (:state x)))
        {:keys [context-id state history]} (task/snapshot t)]
    (when-not (= context-id (get msg "contextId" context-id))
      (e/throw! :invalid-params "message.contextId does not match the task's contextId"))
    (when (types/terminal? state) (terminal-error task-id state))
    (when-not (task/add-message! t msg) (task-not-found task-id))
    {:task t :context-id context-id
     :history (conj (vec history) (assoc msg "taskId" task-id "contextId" context-id))}))

(defn- new-task [srv msg req sc provisional?]
  (let [ctx-id (or (get msg "contextId") (c/gen-id "ctx"))
        t (server/new-task srv {:context-id ctx-id :owner (:owner sc) :tenant (:tenant sc)
                                :metadata (:metadata req) :message msg :provisional? provisional?})]
    {:task t :context-id ctx-id :history [(assoc msg "taskId" (task/id t) "contextId" ctx-id)]}))

(declare create-push*)

(defn- wait-settled
  "等终态 / 中断态 / 只回 Message；超时则提交临时任务。⇒ [:message m] / :settled。"
  [t {:keys [queue] :as sub} timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) (long timeout-ms))
        r (loop []
            (let [left (- deadline (System/currentTimeMillis))]
              (if (<= left 0)
                :timeout
                (if-let [[kind payload state] (.poll ^LinkedBlockingQueue queue left TimeUnit/MILLISECONDS)]
                  (cond (= kind :message) [:message payload]
                        (and (= kind :status-update) (or (types/terminal? state) (types/interrupted? state))) :settled
                        :else (recur))
                  :timeout))))]
    (when (= :timeout r) (task/commit! t))
    (task/unsubscribe! t (:sub sub))
    (drain! queue)
    (if (vector? r) r :settled)))

(defn- task-result [srv t history-length]
  (let [snap (if (task/discarded? t) nil (task/snapshot t))
        snap (or snap (store/get-task (server/store-of srv) (task/id t))
                 (e/throw! :internal-error "task disappeared"))]
    (c/send-message-response :task (c/encode-task snap {:history-length history-length}))))

(defn- send-message [srv p ctx mode]
  (let [req (c/decode-send-request p)
        _ (check-content-types req srv)
        msg (:message req)
        sc (assoc (scope ctx p) :tenant (:tenant req))
        push-cfg (:push-config req)
        _ (when push-cfg (require-capability srv :push-notifications?))
        waiting? (or (= mode :streaming) (not (:return-immediately? req)))
        existing (get msg "taskId")
        provisional? (and waiting? (nil? push-cfg) (nil? existing))
        {t :task ctx-id :context-id history :history}
        (if existing (continue-task srv existing msg sc) (new-task srv msg req sc provisional?))
        _ (when push-cfg (create-push* srv (task/id t) push-cfg))
        sub (when waiting? (task/subscribe! t))
        exec-ctx {:task-id (task/id t) :context-id ctx-id :message msg :history history
                  :extensions (vec (:extensions ctx)) :tenant (:tenant sc) :owner (:owner sc)
                  :metadata (:metadata req) :accepted-output-modes (:accepted-output-modes req)}
        started (executor/start! t (:executor (cfg srv)) exec-ctx)]
    (when-not (= :ok started)
      (when sub (task/unsubscribe! t (:sub sub)))
      (e/throw! :unsupported-operation "task cannot accept a message now" {:taskId (task/id t) :reason started}))
    (let [hl (:history-length req)]
      (case mode
        :streaming {:stream (new-stream t sub :send
                                        (if provisional?
                                          []
                                          [(c/stream-response :task (c/encode-task (:snapshot sub) {:history-length hl}))])
                                        hl)}
        :blocking (if waiting?
                    (let [r (wait-settled t sub (:blocking-timeout-ms (cfg srv)))]
                      (if (vector? r)
                        {:ok (c/send-message-response :message (second r))}
                        {:ok (task-result srv t hl)}))
                    {:ok (task-result srv t hl)})))))

;; ── GetTask / ListTasks / CancelTask / SubscribeToTask ─

(defn- get-task [srv p ctx]
  (let [id (req-string p "id")
        hl (opt-nonneg-int p "historyLength")
        sc (scope ctx p)
        [tag x] (or (server/lookup srv id sc) (task-not-found id))
        rec (if (= tag :live)
              (task/snapshot x)
              (if (#{:submitted :working} (:state x))
                ;; 执行器已随旧进程丢失：重建一次，让它落到 :failed
                (let [[tag2 t] (server/activate srv id sc)] (if (= tag2 :ok) (task/snapshot t) x))
                x))]
    {:ok (c/encode-task rec {:history-length hl})}))

(defn- list-tasks [srv p ctx]
  (let [page-size (let [n (opt-int p "pageSize")]
                    (cond (nil? n) default-page-size
                          (<= 1 n max-page-size) n
                          :else (e/throw! :invalid-params "pageSize must be between 1 and 100")))
        state (let [s (get p "status")]
                (cond (or (nil? s) (= "" s) (= "TASK_STATE_UNSPECIFIED" s)) nil
                      :else (or (types/str->state s) (e/throw! :invalid-params "invalid status"))))
        since (when-let [ts (get p "statusTimestampAfter")]
                (or (types/iso->ms ts)
                    (e/throw! :invalid-params "statusTimestampAfter must be an ISO 8601 timestamp")))
        ctx-id (let [c (get p "contextId")] (when (and (string? c) (not= "" c)) c))
        hl (opt-nonneg-int p "historyLength")
        include? (let [b (c/decode-bool (get p "includeArtifacts" false))]
                   (if (= b :im.ttalk.agent.a2a.convert/invalid)
                     (e/throw! :invalid-params "includeArtifacts must be a boolean")
                     b))
        offset (decode-page-token (get p "pageToken"))
        {:keys [owner tenant]} (scope ctx p)
        {:keys [tasks total]} (store/list-tasks (server/store-of srv)
                                                {:owner owner :tenant tenant :context-id ctx-id :state state
                                                 :since since :offset offset :limit page-size})]
    {:ok {"tasks" (mapv #(c/encode-task % {:history-length hl :include-artifacts? include?}) tasks)
          "nextPageToken" (if (< (+ offset page-size) total) (encode-page-token (+ offset page-size)) "")
          "pageSize" page-size
          "totalSize" total}}))

(defn- not-cancelable [id state]
  (e/throw! :task-not-cancelable "task cannot be canceled" {:taskId id :state (types/state->str state)}))

(defn- cancel-task [srv p ctx]
  (let [id (req-string p "id")
        [tag x] (or (server/activate srv id (scope ctx p)) (task-not-found id))]
    (case tag
      :terminal (not-cancelable id (:state x))
      :ok (case (task/cancel! x)
            :ok {:ok (c/encode-task (task/snapshot x))}
            :not-cancelable (not-cancelable id (task/state x))))))

(defn- subscribe-to-task [srv p ctx]
  (let [id (req-string p "id")
        no-terminal #(e/throw! :unsupported-operation "cannot subscribe to a task in a terminal state" {:taskId id})
        [tag x] (or (server/activate srv id (scope ctx p)) (task-not-found id))
        t (if (= tag :ok) x (no-terminal))
        sub (task/subscribe! t)]
    (if (types/terminal? (:state (:snapshot sub)))
      (do (task/unsubscribe! t (:sub sub)) (no-terminal))
      {:stream (new-stream t sub :subscribe [(c/stream-response :task (c/encode-task (:snapshot sub)))] nil)})))

;; ── 推送配置（存在存储里）─────────────────────────────

(defn- create-push* [srv task-id cfg0]
  (let [{:keys [allow-private-webhooks? max-push-configs]} (cfg srv)
        st (server/store-of srv)
        _ (when-let [why (push/check-url (get cfg0 "url") allow-private-webhooks?)]
            (e/throw! :invalid-params (str "invalid webhook url: " why)))
        id (or (get cfg0 "id") (c/gen-id "push"))
        existing (store/list-push-configs st task-id)]
    (when-not (or (some #(= id (get % "id")) existing) (< (count existing) (long max-push-configs)))
      (e/throw! :invalid-params "too many push notification configs for this task"))
    (let [c (assoc (dissoc cfg0 "tenant") "id" id "taskId" task-id)]
      (store/put-push-config! st task-id c)
      (when-let [t (server/live srv task-id)] (task/refresh-push-configs! t))
      c)))

(defn- lookup-any [srv id ctx p]
  (or (server/lookup srv id (scope ctx p)) (task-not-found id)))

(defn- create-push-config [srv p ctx]
  (require-capability srv :push-notifications?)
  (let [id (req-string p "taskId")]
    (lookup-any srv id ctx p)
    {:ok (c/encode-push-config (create-push* srv id (c/decode-push-config p)))}))

(defn- get-push-config [srv p ctx]
  (require-capability srv :push-notifications?)
  (let [tid (req-string p "taskId") id (req-string p "id")]
    (lookup-any srv tid ctx p)
    (if-let [c (store/get-push-config (server/store-of srv) tid id)]
      {:ok (c/encode-push-config c)}
      (e/throw! :task-not-found "push notification config not found" {:taskId tid :id id}))))

(defn- list-push-configs [srv p ctx]
  (require-capability srv :push-notifications?)
  (let [tid (req-string p "taskId")
        _ (lookup-any srv tid ctx p)
        size (let [n (opt-int p "pageSize")] (if (and n (pos? (long n))) (min n max-page-size) max-page-size))
        offset (decode-page-token (get p "pageToken"))
        all (store/list-push-configs (server/store-of srv) tid)]
    {:ok {"configs" (mapv c/encode-push-config (->> all (drop offset) (take size)))
          "nextPageToken" (if (< (+ offset size) (count all)) (encode-page-token (+ offset size)) "")}}))

(defn- delete-push-config [srv p ctx]
  (require-capability srv :push-notifications?)
  (let [tid (req-string p "taskId") id (req-string p "id")]
    (lookup-any srv tid ctx p)
    (store/delete-push-config! (server/store-of srv) tid id)
    (when-let [t (server/live srv tid)] (task/refresh-push-configs! t))
    {:ok {}}))

;; ── GetExtendedAgentCard ──────────────────────────────

(defn- get-extended-agent-card [srv _p ctx]
  (let [{:keys [capabilities extended-card]} (cfg srv)]
    (when-not (:extended-agent-card? capabilities)
      (e/throw! :unsupported-operation "extended agent card is not supported"))
    (when-not (:authenticated? ctx)
      (e/throw! :unauthenticated "extended agent card requires authentication"))
    (if extended-card
      {:ok extended-card}
      (e/throw! :extended-agent-card-not-configured "extended agent card is not configured"))))

;; ── 分派 ──────────────────────────────────────────────

(defn handle
  "执行一个操作（见 ns 文档）。"
  [srv op params ctx]
  (try
    (when-not (map? params) (e/throw! :invalid-params "params must be an object"))
    (case op
      :send-message (send-message srv params ctx :blocking)
      :send-streaming-message (do (require-capability srv :streaming?) (send-message srv params ctx :streaming))
      :get-task (get-task srv params ctx)
      :list-tasks (list-tasks srv params ctx)
      :cancel-task (cancel-task srv params ctx)
      :subscribe-to-task (do (require-capability srv :streaming?) (subscribe-to-task srv params ctx))
      :create-push-config (create-push-config srv params ctx)
      :get-push-config (get-push-config srv params ctx)
      :list-push-configs (list-push-configs srv params ctx)
      :delete-push-config (delete-push-config srv params ctx)
      :get-extended-agent-card (get-extended-agent-card srv params ctx)
      (e/throw! :method-not-found "unknown operation" {:operation op}))
    (catch clojure.lang.ExceptionInfo ex
      (if-let [err (e/error-of ex)] {:error err} (throw ex)))))

(defn call
  "进程内直接调用（匿名主体；测试与嵌入用）。"
  ([srv op params] (call srv op params nil))
  ([srv op params ctx]
   (handle srv op params (merge {:owner "anonymous" :authenticated? false :extensions []
                                 :version types/protocol-version}
                                ctx))))
