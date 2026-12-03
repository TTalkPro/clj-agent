(ns im.ttalk.agent.a2a.store
  "任务与推送配置的存储接口（designs/a2a-module.md §4.5）。

   写入模型：一个任务只有它自己的任务对象写 `put-task!`（每次变化整条写穿，锁内调用 ⇒ 单写者，不需要乐观锁）；
   推送配置由操作层写。实现必须允许多线程并发调用。

   任务记录：
   ```clojure
   {:id :context-id :owner :tenant :state :status-message :status-timestamp
    :history [Message…] :artifacts [Artifact…] :metadata :created-at :updated-at}
   ```
   :state 是关键字，时间戳是毫秒 long，Message / Artifact 是串键 JSON map。要序列化的实现用
   `record->json` / `json->record`。

   `list-tasks` 的 query：
   ```clojure
   {:owner \"…\" :tenant \"…\"|nil :context-id \"…\"|nil :state :working|nil :since 毫秒|nil :offset 0 :limit 50}
   ```
   owner / tenant 必须精确匹配（调用者隔离）；结果按 :status-timestamp 倒序、同时间按 :id 倒序，回 `{:tasks […] :total n}`。"
  (:require [im.ttalk.agent.a2a.types :as types])
  (:import (java.util.concurrent ConcurrentHashMap)
           (java.util.concurrent.atomic AtomicLong)))

(set! *warn-on-reflection* true)

(defprotocol TaskStore
  (put-task! [store record] "整条写入（新建或覆盖）。")
  (get-task [store task-id] "记录或 nil。")
  (list-tasks [store query] "过滤 + 排序 + 分页 ⇒ {:tasks :total}。")
  (delete-task! [store task-id] "删任务，连带删它的推送配置。")
  (put-push-config! [store task-id config] "写一份推送配置（config 是串键 map，含 \"id\"）；覆盖不改变它在列表里的位置。")
  (get-push-config [store task-id id] "推送配置或 nil。")
  (list-push-configs [store task-id] "某任务的推送配置（按创建顺序）。")
  (delete-push-config! [store task-id id] "删一份推送配置（幂等）。")
  (close! [store] "释放资源。"))

;; ── 序列化辅助 ────────────────────────────────────────

(defn record->json
  "任务记录 ⇒ 纯 JSON map（串键，状态写 proto 枚举名）。"
  [r]
  {"id" (:id r)
   "contextId" (:context-id r)
   "owner" (:owner r)
   "tenant" (:tenant r)
   "state" (types/state->str (:state r))
   "statusMessage" (:status-message r)
   "statusTimestamp" (:status-timestamp r)
   "history" (vec (:history r))
   "artifacts" (vec (:artifacts r))
   "metadata" (or (:metadata r) {})
   "createdAt" (:created-at r)
   "updatedAt" (or (:updated-at r) (:status-timestamp r))})

(defn json->record
  "纯 JSON map ⇒ 任务记录。"
  [j]
  {:id (get j "id")
   :context-id (get j "contextId")
   :owner (get j "owner")
   :tenant (get j "tenant")
   :state (types/str->state (get j "state"))
   :status-message (get j "statusMessage")
   :status-timestamp (get j "statusTimestamp")
   :history (vec (get j "history"))
   :artifacts (vec (get j "artifacts"))
   :metadata (or (get j "metadata") {})
   :created-at (get j "createdAt")
   :updated-at (get j "updatedAt" (get j "statusTimestamp"))})

;; ── 内存实现 ──────────────────────────────────────────

(defn- expired? [{:keys [state status-timestamp]} ttl-ms]
  (and ttl-ms (types/terminal? state)
       (> (- (types/now-ms) (long status-timestamp)) (long ttl-ms))))

(defn- newest-first [a b]
  (compare [(:status-timestamp b) (:id b)] [(:status-timestamp a) (:id a)]))

(deftype InMemoryStore [^ConcurrentHashMap tasks ^ConcurrentHashMap push ^AtomicLong seq-no ttl-ms max-tasks]
  TaskStore
  (put-task! [this {:keys [id] :as rec}]
    (let [new? (nil? (.put tasks id rec))]
      (when (and new? max-tasks (> (.size tasks) (long max-tasks)))
        (when-let [oldest (first (sort-by (juxt :status-timestamp :id)
                                          (filter #(types/terminal? (:state %)) (vals tasks))))]
          (delete-task! this (:id oldest))))
      nil))
  (get-task [this id]
    (when-let [rec (.get tasks id)]
      (if (expired? rec ttl-ms)
        (do (delete-task! this id) nil)
        rec)))
  (list-tasks [_ {:keys [owner tenant context-id state since offset limit]}]
    (let [hits (->> (vals tasks)
                    (filter #(and (= owner (:owner %)) (= tenant (:tenant %))
                                  (or (nil? context-id) (= context-id (:context-id %)))
                                  (or (nil? state) (= state (:state %)))
                                  (or (nil? since) (>= (long (:status-timestamp %)) (long since)))
                                  (not (expired? % ttl-ms))))
                    (sort newest-first)
                    vec)]
      {:tasks (->> hits (drop (or offset 0)) (take (or limit 50)) vec)
       :total (count hits)}))
  (delete-task! [_ id]
    (.remove tasks id)
    (.remove push id)
    nil)
  (put-push-config! [_ task-id cfg]
    (let [^ConcurrentHashMap m (.computeIfAbsent push task-id (reify java.util.function.Function
                                                                (apply [_ _] (ConcurrentHashMap.))))
          id (get cfg "id")
          old (.get m id)]
      (.put m id [(if old (first old) (.incrementAndGet seq-no)) cfg])
      nil))
  (get-push-config [_ task-id id]
    (when-let [^ConcurrentHashMap m (.get push task-id)]
      (second (.get m id))))
  (list-push-configs [_ task-id]
    (if-let [^ConcurrentHashMap m (.get push task-id)]
      (mapv second (sort-by first (vals m)))
      []))
  (delete-push-config! [_ task-id id]
    (when-let [^ConcurrentHashMap m (.get push task-id)]
      (.remove m id))
    nil)
  (close! [_]
    (.clear tasks)
    (.clear push)
    nil))

(defn in-memory-store
  "内存存储（缺省实现）。opts：:ttl-ms（终态记录保留多久，缺省不过期，过期记录在读与列时剔除）、
   :max-tasks（最多保留多少任务；写入新任务超限时淘汰最早到终态的任务）。"
  ([] (in-memory-store nil))
  ([{:keys [ttl-ms max-tasks]}]
   (->InMemoryStore (ConcurrentHashMap.) (ConcurrentHashMap.) (AtomicLong.) ttl-ms max-tasks)))
