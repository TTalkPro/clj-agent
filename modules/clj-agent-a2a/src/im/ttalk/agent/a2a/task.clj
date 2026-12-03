(ns im.ttalk.agent.a2a.task
  "A2A 任务对象（designs/a2a-module.md §4.2 / §4.3）：替代 Erlang 版的「每任务一进程」。

   一个任务 = 一个 map：`:lock`（ReentrantLock）、`:st`（atom，只在锁内改）、`:subs`（订阅队列表）、
   `:executor`（执行器线程）以及 server 给的回调。所有变更在锁内完成：改状态 → 写穿存储（单写者）
   → 按序把事件放进各订阅者队列 → 交给推送。锁内顺序即事件顺序。

   订阅者从自己的 LinkedBlockingQueue 取事件 `[kind payload state]`：
   | kind | payload |
   |---|---|
   | :task | 任务快照（提交时发一次） |
   | :message | Message JSON（只回 Message；之后任务丢弃） |
   | :status-update | TaskStatusUpdateEvent JSON |
   | :artifact-update | TaskArtifactUpdateEvent JSON |

   临时任务：不登记、不写存储、不发事件；不带消息的非终态变化静默吸收；首个对外可见动作先提交
   （登记 + 写存储 + 发 :task），之后照常。`reply-message!` 在临时阶段 ⇒ 发 :message、丢弃任务；
   `abandon!`（等待方离开）⇒ 丢弃临时任务并中断执行器。

   状态机：终态之后不再变；非终态不能回到 :submitted；:working ⇒ :working 允许（进度消息）。

   执行器辅助（在执行器里直接调）：`working!` `complete!` `fail!` `request-input!` `request-auth!` `reject!`
   `add-artifact!` `append-artifact!` `reply-message!`。这些函数成功回 true，状态机不允许（如任务已取消）回 false。"
  (:refer-clojure :exclude [run!])
  (:require [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.a2a.store :as store]
            [im.ttalk.agent.a2a.types :as types])
  (:import (java.util.concurrent ConcurrentHashMap LinkedBlockingQueue)
           (java.util.concurrent.atomic AtomicLong AtomicReference)
           (java.util.concurrent.locks ReentrantLock)))

(set! *warn-on-reflection* true)

(defonce ^:private sub-ids (AtomicLong.))

;; ── 构造 ──────────────────────────────────────────────

(defn- make [st opts]
  {:id (:id st)
   :lock (ReentrantLock.)
   :st (atom st)
   :subs (ConcurrentHashMap.)
   :executor (AtomicReference.)
   :opts opts})

(defn- stamp [msg st]
  (assoc msg "taskId" (:id st) "contextId" (:context-id st)))

(defn- load-push-configs [st opts]
  (if-let [s (:store opts)] (assoc st :push-configs (store/list-push-configs s (:id st))) st))

(declare persist! apply-status)

(defn create
  "新任务。opts：
   - :context-id（必需）:task-id（缺省生成）:owner（缺省 \"anonymous\"）:tenant :metadata :message（首条用户消息）
   - :provisional?（临时身份起跑）
   - :store（TaskStore；不给则不持久化）:register!（(fn [task]) 提交时调）:on-change（(fn [task]) 每次变化后、锁外调）
     :push!（(fn [task-id configs stream-response])）"
  [{:keys [context-id task-id owner tenant metadata message provisional?] :as opts}]
  (let [now (types/now-ms)
        st0 {:id (or task-id (c/gen-id "task"))
             :context-id context-id
             :owner (or owner "anonymous")
             :tenant tenant
             :state :submitted
             :status-message nil
             :status-timestamp now
             :history []
             :artifacts []
             :metadata (or metadata {})
             :created-at now
             :provisional? (boolean provisional?)
             :discarded? false
             :push-configs []}
        st (cond-> st0 message (update :history conj (stamp message st0)))
        t (make st (select-keys opts [:store :register! :on-change :push!]))]
    (when-not provisional? (persist! t st))
    t))

(defn restore
  "按存储记录重建任务对象（已提交）。记录停在 :submitted / :working（执行器随旧进程丢了）⇒ 置 :failed。"
  [rec opts]
  (let [opts (select-keys opts [:store :register! :on-change :push!])
        st (load-push-configs (merge rec {:provisional? false :discarded? false :push-configs []}) opts)
        t (make st opts)]
    (when (#{:submitted :working} (:state st))
      (let [^ReentrantLock lock (:lock t)]
        (.lock lock)
        (try (apply-status t :failed "task was interrupted: the agent restarted")
             (finally (.unlock lock)))))
    t))

;; ── 查询 ──────────────────────────────────────────────

(defn- record [st]
  (-> st
      (select-keys [:id :context-id :owner :tenant :state :status-message :status-timestamp
                    :history :artifacts :metadata :created-at])
      (assoc :updated-at (types/now-ms))))

(defn snapshot
  "任务快照（字段同存储记录，另有 :provisional?）。"
  [t]
  (assoc (record @(:st t)) :provisional? (:provisional? @(:st t))))

(defn state "当前状态关键字。" [t] (:state @(:st t)))
(defn id "任务 ID。" [t] (:id t))
(defn provisional? "还在临时阶段。" [t] (:provisional? @(:st t)))
(defn discarded? "临时任务已丢弃（只回了 Message / 等待方离开）。" [t] (:discarded? @(:st t)))
(defn subscriber-count "订阅者数。" ^long [t] (.size ^ConcurrentHashMap (:subs t)))
(defn executor-running? "执行器线程还在跑。" [t] (some? (.get ^AtomicReference (:executor t))))

;; ── 锁内助手 ──────────────────────────────────────────

(defmacro ^:private locked [t & body]
  `(let [^ReentrantLock lock# (:lock ~t)]
     (.lock lock#)
     (try ~@body (finally (.unlock lock#)))))

(defn- changed! [t]
  (when-let [f (:on-change (:opts t))] (f t)))

(defn- persist! [t st]
  (when-let [s (:store (:opts t))]
    (when-not (or (:provisional? st) (:discarded? st))
      (store/put-task! s (record st)))))

(defn- emit! [t kind payload]
  (let [st @(:st t)
        ev [kind payload (:state st)]]
    (doseq [^LinkedBlockingQueue q (.values ^ConcurrentHashMap (:subs t))]
      (.offer q ev))
    (when (and (#{:status-update :artifact-update} kind) (seq (:push-configs st)))
      (when-let [push! (:push! (:opts t))]
        (push! (:id st) (:push-configs st) (c/stream-response kind payload))))))

(defn- ensure-committed! [t]
  (let [st @(:st t)]
    (when (:provisional? st)
      (let [st' (assoc st :provisional? false)]
        (reset! (:st t) st')
        (when-let [reg (:register! (:opts t))] (reg t))
        (persist! t st')
        (emit! t :task (assoc (record st') :provisional? false))))))

(defn- transition-ok? [from to]
  (and (not (types/terminal? from))
       (or (not= to :submitted) (= from :submitted))
       (some #{to} types/task-states)))

(defn- apply-status [t state message]
  (let [st @(:st t)
        now (types/now-ms)
        m (when (some? message) (stamp (c/->agent-message message) st))
        st' (cond-> (assoc st :state state :status-message m :status-timestamp now)
              m (update :history conj m))]
    (reset! (:st t) st')
    (persist! t st')
    (emit! t :status-update (c/status-update {:task-id (:id st) :context-id (:context-id st)
                                              :state state :message m :timestamp now}))))

;; ── 订阅 ──────────────────────────────────────────────

(defn subscribe!
  "订阅：原子地返回 `{:sub id :queue q :snapshot 快照}`（之后的变化一个不漏）。"
  [t]
  (let [q (LinkedBlockingQueue.)
        sid (.incrementAndGet ^AtomicLong sub-ids)
        r (locked t
            (.put ^ConcurrentHashMap (:subs t) sid q)
            {:sub sid :queue q :snapshot (snapshot t)})]
    (changed! t)
    r))

(defn unsubscribe!
  "退订。"
  [t sid]
  (.remove ^ConcurrentHashMap (:subs t) sid)
  (changed! t)
  nil)

;; ── 变更 ──────────────────────────────────────────────

(defn set-status!
  "设状态，可带一条 agent 消息（文本 / Part / Message；会进 history）。"
  [t state message]
  (let [ok (locked t
             (let [st @(:st t)]
               (cond
                 (not (transition-ok? (:state st) state)) false
                 (and (:provisional? st) (nil? message) (#{:working :submitted} state))
                 (do (swap! (:st t) assoc :state state :status-timestamp (types/now-ms)) true)
                 :else (do (ensure-committed! t) (apply-status t state message) true))))]
    (when ok (changed! t))
    ok))

(defn add-message!
  "追加一条用户消息到 history（终态 ⇒ false）。"
  [t message]
  (let [ok (locked t
             (let [st @(:st t)]
               (if (types/terminal? (:state st))
                 false
                 (let [st' (update st :history conj (stamp message st))]
                   (reset! (:st t) st')
                   (persist! t st')
                   true))))]
    (when ok (changed! t))
    ok))

(defn- merge-artifact [arts art append?]
  (let [aid (get art "artifactId")
        i (first (keep-indexed (fn [i a] (when (= aid (get a "artifactId")) i)) arts))]
    (cond
      (nil? i) (conj arts art)
      append? (update arts i (fn [old] (-> (merge old (dissoc art "parts"))
                                           (assoc "parts" (into (vec (get old "parts")) (get art "parts"))))))
      :else (assoc arts i art))))

(defn append-artifact!
  "产物分块：append? 为真时把 parts 接到同 id 产物之后。content 可以是完整 Artifact、文本、Part 或 Part 向量。"
  [t content append? last-chunk?]
  (let [art (c/->artifact content)
        ok (locked t
             (let [st @(:st t)]
               (if (types/terminal? (:state st))
                 false
                 (do (ensure-committed! t)
                     (let [st (swap! (:st t) update :artifacts merge-artifact art append?)]
                       (persist! t st)
                       (emit! t :artifact-update (c/artifact-update {:task-id (:id st) :context-id (:context-id st)
                                                                     :artifact art :append? append?
                                                                     :last-chunk? last-chunk?})))
                     true))))]
    (when ok (changed! t))
    ok))

(defn add-artifact!
  "添加（或整体替换同 id 的）产物。"
  [t content]
  (append-artifact! t content false true))

(defn commit!
  "提交临时任务（已提交 ⇒ 什么也不做），回快照。"
  [t]
  (let [s (locked t (ensure-committed! t) (snapshot t))]
    (changed! t)
    s))

(defn reply-message!
  "执行器以一条 Message 作答：临时阶段 ⇒ 发 :message、丢弃任务（不留记录）；已提交 ⇒ 以该消息置 :completed。"
  [t message]
  (let [r (locked t
            (let [st @(:st t)]
              (cond
                (:discarded? st) false
                (:provisional? st)
                (let [m (assoc (c/->agent-message message) "contextId" (:context-id st))]
                  (swap! (:st t) assoc :discarded? true)
                  (emit! t :message m)
                  true)
                (not (transition-ok? (:state st) :completed)) false
                :else (do (apply-status t :completed message) true))))]
    (when r (changed! t))
    r))

(defn abandon!
  "等待方离开：临时任务丢弃并中断执行器；已提交的任务不受影响。"
  [t]
  (let [thread (locked t
                 (when (and (provisional? t) (not (discarded? t)))
                   (swap! (:st t) assoc :discarded? true)
                   (.get ^AtomicReference (:executor t))))]
    (when thread (.interrupt ^Thread thread))
    (changed! t)
    nil))

(defn cancel!
  "取消：终态 ⇒ :not-cancelable；否则置 :canceled、中断执行器 ⇒ :ok。"
  [t]
  (let [[r thread] (locked t
                     (if (types/terminal? (state t))
                       [:not-cancelable nil]
                       (do (ensure-committed! t)
                           (apply-status t :canceled nil)
                           [:ok (.getAndSet ^AtomicReference (:executor t) nil)])))]
    (when thread (.interrupt ^Thread thread))
    (changed! t)
    r))

(defn refresh-push-configs!
  "推送配置有变（操作层写完存储后调），重读。"
  [t]
  (locked t (swap! (:st t) load-push-configs (:opts t)))
  nil)

(defn- crash-text [^Throwable e]
  (str "executor crashed: " (or (ex-message e) (.getName (class e)))))

(defn run!
  "在虚拟线程里跑执行器 `f`（零参）。回 :ok / :executor-running / :terminal。
   f 抛异常 ⇒ :failed（被取消 / 丢弃引起的中断除外）；f 正常结束而任务还在临时阶段 ⇒ 提交。"
  [t f]
  (let [ref ^AtomicReference (:executor t)
        go (locked t
             (cond (types/terminal? (state t)) :terminal
                   (some? (.get ref)) :executor-running
                   :else :ok))]
    (when (= :ok go)
      (let [started (promise)
            th (Thread/ofVirtual)
            body (fn []
                   @started
                   (try
                     (f)
                     (when (and (provisional? t) (not (discarded? t))) (commit! t))
                     (catch InterruptedException _ nil)
                     (catch Throwable e
                       (when-not (or (discarded? t) (types/terminal? (state t)))
                         (set-status! t :failed (crash-text e))))
                     (finally
                       (.compareAndSet ref (Thread/currentThread) nil)
                       (changed! t))))
            thread (.unstarted ^java.lang.Thread$Builder$OfVirtual th ^Runnable body)]
        (.set ref thread)
        (.start thread)
        (deliver started true)))
    go))

;; ── 执行器辅助 ────────────────────────────────────────

(defn working! "置 :working（可带进度消息）。" ([t] (set-status! t :working nil)) ([t m] (set-status! t :working m)))
(defn request-input! "置 :input-required，问题进状态消息。" [t q] (set-status! t :input-required q))
(defn request-auth! "置 :auth-required。" [t x] (set-status! t :auth-required x))
(defn reject! "置 :rejected。" [t r] (set-status! t :rejected r))

(defn fail!
  "置 :failed（原因写进状态消息；异常取其 message）。"
  [t reason]
  (set-status! t :failed (cond (instance? Throwable reason) (crash-text reason)
                               (or (string? reason) (map? reason)) reason
                               :else (pr-str reason))))

(defn complete!
  "产出结果并置 :completed（content 为 nil 时只改状态）。"
  [t content]
  (and (or (nil? content) (add-artifact! t content))
       (set-status! t :completed nil)))
