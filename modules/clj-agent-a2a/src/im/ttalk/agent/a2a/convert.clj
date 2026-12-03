(ns im.ttalk.agent.a2a.convert
  "A2A 1.0 JSON 编解码。线上对象在内部就是串键 map（cheshire 以串键解析出来的样子）。

   1. 入口校验：`decode-message` `decode-part` `decode-artifact` `decode-send-request` `decode-push-config`
      把客户端给的 JSON 校验并收窄成只含规范字段的 map；不合规 ⇒ 抛 :invalid-params 协议错误；
   2. 出口编码：`encode-task` `status-update` `artifact-update` `stream-response` `send-message-response`；
   3. 便捷构造：`text-part` `data-part` `raw-part` `url-part` `text-message` `new-message` `->parts`
      `message-text` `new-artifact`，给执行器与客户端用。

   任务记录（存储里 / 任务快照）：
   `{:id :context-id :owner :tenant :state :status-message :status-timestamp :history :artifacts :metadata :created-at :updated-at}`。"
  (:require [clojure.string :as str]
            [im.ttalk.agent.a2a.errors :as e]
            [im.ttalk.agent.a2a.types :as types])
  (:import (java.util Base64 UUID)))

(set! *warn-on-reflection* true)

(defn- bad! [detail] (e/throw! :invalid-params detail))

(defn gen-id
  "带前缀的随机 ID（`task_…` / `ctx_…` / `msg_…`）；只含字母、数字、下划线、短横（REST 路径里安全）。"
  ^String [prefix]
  (str prefix "_" (System/currentTimeMillis) "_" (subs (str/replace (str (UUID/randomUUID)) "-" "") 0 20)))

;; ── 小校验器 ──────────────────────────────────────────

(defn- req-string [m k label]
  (let [v (get m k)]
    (if (and (string? v) (not (str/blank? v))) v (bad! (str label " is required and must be a non-empty string")))))

(defn- opt-string [src acc k]
  (let [v (get src k)]
    (cond (or (nil? v) (= "" v)) acc
          (string? v) (assoc acc k v)
          :else (bad! (str k " must be a string")))))

(defn- opt-object [src acc k]
  (let [v (get src k)]
    (cond (nil? v) acc
          (map? v) (assoc acc k v)
          :else (bad! (str k " must be an object")))))

(defn- string-list [src k]
  (let [v (get src k)]
    (cond (nil? v) []
          (and (sequential? v) (every? string? v)) (vec v)
          :else (bad! (str k " must be an array of strings")))))

(defn- opt-string-list [src acc k]
  (let [l (string-list src k)] (if (seq l) (assoc acc k l) acc)))

(defn decode-int
  "int32 字段：JSON 数或查询串里的十进制串 ⇒ long；不是 ⇒ nil。"
  [v]
  (cond (integer? v) (long v)
        (string? v) (try (Long/parseLong v) (catch NumberFormatException _ nil))
        :else nil))

(defn decode-bool
  "布尔字段：JSON 布尔或查询串里的 true / false ⇒ 布尔；不是 ⇒ ::invalid。"
  [v]
  (cond (boolean? v) v
        (= "true" v) true
        (= "false" v) false
        :else ::invalid))

;; ── 入口校验 ──────────────────────────────────────────

(defn decode-part
  "校验一个 Part（text / raw / url / data 恰好一个）。"
  [p]
  (when-not (map? p) (bad! "part must be an object"))
  (let [present (filterv #(contains? p %) ["text" "raw" "url" "data"])
        content (case (count present)
                  0 (bad! "part must contain one of text, raw, url, data")
                  1 (let [k (first present) v (get p k)]
                      (case k
                        "data" {"data" v}
                        (do (when-not (string? v) (bad! (str "part." k " must be a string")))
                            (when (= k "raw")
                              (try (.decode (Base64/getDecoder) ^String v)
                                   (catch IllegalArgumentException _ (bad! "part.raw must be base64"))))
                            {k v})))
                  (bad! "part must contain exactly one of text, raw, url, data"))]
    (as-> content acc
      (opt-object p acc "metadata")
      (opt-string p acc "filename")
      (opt-string p acc "mediaType"))))

(defn- decode-parts [ps label]
  (when-not (sequential? ps) (bad! (str label ".parts must be an array")))
  (when (empty? ps) (bad! (str label ".parts must not be empty")))
  (mapv decode-part ps))

(defn decode-message
  "校验并收窄一条 Message。"
  [m]
  (when-not (map? m) (bad! "message must be an object"))
  (let [mid (req-string m "messageId" "message.messageId")
        role (get m "role")]
    (when-not (types/str->role role) (bad! "message.role must be ROLE_USER or ROLE_AGENT"))
    (as-> {"messageId" mid "role" role "parts" (decode-parts (get m "parts") "message")} acc
      (opt-string m acc "contextId")
      (opt-string m acc "taskId")
      (opt-object m acc "metadata")
      (opt-string-list m acc "extensions")
      (opt-string-list m acc "referenceTaskIds"))))

(defn decode-artifact
  "校验一个 Artifact。"
  [a]
  (when-not (map? a) (bad! "artifact must be an object"))
  (as-> {"artifactId" (req-string a "artifactId" "artifact.artifactId")
         "parts" (decode-parts (get a "parts") "artifact")} acc
    (opt-string a acc "name")
    (opt-string a acc "description")
    (opt-object a acc "metadata")
    (opt-string-list a acc "extensions")))

(defn decode-push-config
  "校验 TaskPushNotificationConfig。"
  [c]
  (when-not (map? c) (bad! "push notification config must be an object"))
  (let [base (as-> {"url" (req-string c "url" "pushNotificationConfig.url")} acc
               (opt-string c acc "id")
               (opt-string c acc "taskId")
               (opt-string c acc "token")
               (opt-string c acc "tenant"))
        auth (get c "authentication")]
    (cond
      (nil? auth) base
      (map? auth) (let [scheme (req-string auth "scheme" "authentication.scheme")
                        cred (get auth "credentials")]
                    (when-not (or (nil? cred) (string? cred)) (bad! "authentication.credentials must be a string"))
                    (assoc base "authentication" (cond-> {"scheme" scheme} cred (assoc "credentials" cred))))
      :else (bad! "authentication must be an object"))))

(defn- tenant-of [params]
  (let [t (get params "tenant")] (when (and (string? t) (not= "" t)) t)))

(defn decode-send-request
  "校验 SendMessageRequest ⇒
   `{:message :tenant :metadata :accepted-output-modes :history-length :return-immediately? :push-config}`。"
  [params]
  (when-not (map? params) (bad! "params must be an object"))
  (let [msg (decode-message (get params "message"))
        conf (or (get params "configuration") {})
        _ (when-not (map? conf) (bad! "configuration must be an object"))
        hl (when (some? (get conf "historyLength"))
             (let [n (decode-int (get conf "historyLength"))]
               (if (and n (>= (long n) 0)) n (bad! "configuration.historyLength must be a non-negative integer"))))
        ri (decode-bool (get conf "returnImmediately" false))
        _ (when (= ::invalid ri) (bad! "configuration.returnImmediately must be a boolean"))
        push (some-> (get conf "taskPushNotificationConfig") decode-push-config)
        md (or (get params "metadata") {})]
    (when-not (map? md) (bad! "metadata must be an object"))
    {:message msg
     :tenant (tenant-of params)
     :metadata md
     :accepted-output-modes (string-list conf "acceptedOutputModes")
     :history-length hl
     :return-immediately? ri
     :push-config push}))

;; ── 出口编码 ──────────────────────────────────────────

(defn trim-history
  "按 historyLength 截取最近 N 条（nil = 全部，0 = 空）。"
  [history n]
  (cond (nil? n) (vec history)
        (<= (long n) 0) []
        :else (let [h (vec history) c (count h)] (if (<= c n) h (subvec h (- c n))))))

(defn encode-status
  "TaskStatus。"
  [state message ts]
  (cond-> {"state" (types/state->str state)}
    (map? message) (assoc "message" message)
    ts (assoc "timestamp" (types/ms->iso ts))))

(defn encode-task
  "任务记录 ⇒ Task JSON。opts：:history-length（nil 全部 / 0 不出 / N 最近 N 条）、:include-artifacts?（缺省 true）。"
  ([rec] (encode-task rec nil))
  ([{:keys [id context-id state status-message status-timestamp history artifacts metadata]} opts]
   (let [hist (trim-history history (:history-length opts))]
     (cond-> {"id" id "status" (encode-status state status-message status-timestamp)}
       context-id (assoc "contextId" context-id)
       (and (get opts :include-artifacts? true) (seq artifacts)) (assoc "artifacts" (vec artifacts))
       (seq hist) (assoc "history" hist)
       (seq metadata) (assoc "metadata" metadata)))))

(defn status-update
  "TaskStatusUpdateEvent（入参 {:task-id :context-id :state :message :timestamp :metadata}）。"
  [{:keys [task-id context-id state message timestamp metadata]}]
  (cond-> {"taskId" task-id "contextId" context-id "status" (encode-status state message timestamp)}
    (seq metadata) (assoc "metadata" metadata)))

(defn artifact-update
  "TaskArtifactUpdateEvent（入参 {:task-id :context-id :artifact :append? :last-chunk? :metadata}）。"
  [{:keys [task-id context-id artifact append? last-chunk? metadata]}]
  (cond-> {"taskId" task-id "contextId" context-id "artifact" artifact}
    append? (assoc "append" true)
    last-chunk? (assoc "lastChunk" true)
    (seq metadata) (assoc "metadata" metadata)))

(defn stream-response
  "StreamResponse 包装：kind ∈ :task :message :status-update :artifact-update。"
  [kind j]
  {(case kind :task "task" :message "message" :status-update "statusUpdate" :artifact-update "artifactUpdate") j})

(defn send-message-response
  "SendMessageResponse 包装：kind ∈ :task :message。"
  [kind j]
  {(case kind :task "task" :message "message") j})

(defn encode-push-config
  "推送配置出线：credentials 打码。"
  [cfg]
  (if (contains? (get cfg "authentication") "credentials")
    (assoc-in cfg ["authentication" "credentials"] "***")
    cfg))

;; ── 便捷构造 ──────────────────────────────────────────

(defn text-part "文本 Part。" [text] {"text" (str text)})

(defn data-part "结构化数据 Part。" [data] {"data" data "mediaType" "application/json"})

(defn raw-part
  "原始字节 Part（自动 base64）。"
  [^bytes bs media-type]
  {"raw" (.encodeToString (Base64/getEncoder) bs) "mediaType" media-type})

(defn url-part "URL 引用 Part。" [url media-type] {"url" url "mediaType" media-type})

(defn generate-message-id "消息 ID。" ^String [] (gen-id "msg"))

(defn ->parts
  "文本 / Part / Part 向量 ⇒ Part 向量。"
  [x]
  (cond (string? x) [(text-part x)]
        (map? x) [x]
        (sequential? x) (vec x)
        (nil? x) []
        :else [(text-part (str x))]))

(defn new-message
  "新消息（自动 messageId）。role ∈ :user :agent。"
  [role parts]
  {"messageId" (generate-message-id) "role" (types/role->str role) "parts" (->parts parts)})

(defn text-message
  "文本消息（自动 messageId）。"
  [role text]
  (new-message role [(text-part text)]))

(defn message-text
  "消息里全部 text Part 的文本，换行连接。"
  [m]
  (str/join "\n" (keep #(let [t (get % "text")] (when (string? t) t)) (get m "parts"))))

(defn new-artifact
  "新产物（自动 artifactId）。content：文本 / Part / Part 向量；opts：:artifact-id :name :description :metadata。"
  ([content] (new-artifact content nil))
  ([content {:keys [artifact-id name description metadata]}]
   (cond-> {"artifactId" (or artifact-id (gen-id "artifact")) "parts" (->parts content)}
     name (assoc "name" name)
     description (assoc "description" description)
     (seq metadata) (assoc "metadata" metadata))))

(defn ->artifact
  "完整 Artifact 原样；文本 / Part / Part 向量 ⇒ 新产物。"
  [x]
  (if (and (map? x) (contains? x "artifactId") (contains? x "parts")) x (new-artifact x)))

(defn ->agent-message
  "完整 Message（补 messageId / role）；文本 / Part / Part 向量 ⇒ agent 消息。"
  [x]
  (if (and (map? x) (contains? x "parts"))
    (merge {"messageId" (generate-message-id) "role" "ROLE_AGENT"} x)
    (new-message :agent x)))
