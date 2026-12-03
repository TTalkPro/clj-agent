(ns im.ttalk.agent.a2a.server
  "A2A 服务端实例（designs/a2a-module.md §4.1 / §4.2）：一个实例对应一个对外的 Agent —— 名片、执行器、存储、
   活任务表、退休调度器与推送投递器。它**不处理请求本身**：请求在调用方线程里由 im.ttalk.agent.a2a.ops 执行，
   与框架无关的 HTTP 端点见 im.ttalk.agent.a2a.endpoint，Ring 路由在 clj-agent-server 的 im.ttalk.agent.server.a2a。

   ```clojure
   (def srv (server/server
              {:card {:name \"Echo\" :description \"Echoes\" :url \"http://127.0.0.1:8080/a2a\"}
               :executor (fn [{:keys [message]}] [:ok (str \"echo: \" (convert/message-text message))])}))
   (server/close! srv)
   ```

   选项：
   | 键 | 缺省 | 说明 |
   |---|---|---|
   | :card | 必需 | 名片配置（im.ttalk.agent.a2a.card/generate） |
   | :extended-card | 无 | 认证后可见的扩展名片（覆盖 :card 的字段） |
   | :executor | 必需 | 执行器 adapter（im.ttalk.agent.a2a.executor/Executor；普通 fn 即可） |
   | :store | (store/in-memory-store) | 存储 adapter（im.ttalk.agent.a2a.store/TaskStore） |
   | :streaming? / :push-notifications? | true | 能力开关 |
   | :supported-versions | [\"1.0\"] | 接受的 A2A-Version（缺头按 1.0） |
   | :blocking-timeout-ms | 60000 | 阻塞 SendMessage 最长等待 |
   | :task-retention-ms | 60000 | 终态任务对象在内存里留多久（记录仍在存储） |
   | :task-idle-timeout-ms | 300000 | 中断态、无人订阅的任务对象多久后退休 |
   | :max-push-configs | 10 | 每任务推送配置上限 |
   | :allow-private-webhooks? | false | 允许推送到回环 / 私网地址（测试用） |
   | :push | {} | 投递器选项（im.ttalk.agent.a2a.push/pusher：:http-transport :retries :retry-delay-ms） |
   | :authenticate | 无 | (fn [request] {:owner … :authenticated? …} 或 nil)；request 是端点收到的请求 map（见 im.ttalk.agent.a2a.endpoint） |"
  (:require [im.ttalk.agent.a2a.card :as card]
            [im.ttalk.agent.a2a.errors :as e]
            [im.ttalk.agent.a2a.push :as push]
            [im.ttalk.agent.a2a.store :as store]
            [im.ttalk.agent.a2a.task :as task]
            [im.ttalk.agent.a2a.types :as types]
            )
  (:import (java.util.concurrent ConcurrentHashMap Executors ScheduledExecutorService ScheduledFuture ThreadFactory
                                 TimeUnit)
           (java.util.function BiFunction)))

(set! *warn-on-reflection* true)

(defn- missing! [k] (throw (e/lib-error :missing-option (str "A2A 服务端缺少选项 " k) {:option k})))

(defn- scheduler ^ScheduledExecutorService []
  (Executors/newSingleThreadScheduledExecutor
    (reify ThreadFactory
      (newThread [_ r] (doto (Thread. ^Runnable r "a2a-task-retire") (.setDaemon true))))))

(declare schedule-retire!)

(defn server
  "建一个服务端实例（选项见 ns 文档）。"
  [{:keys [card extended-card executor store streaming? push-notifications? supported-versions
           blocking-timeout-ms task-retention-ms task-idle-timeout-ms max-push-configs allow-private-webhooks?
           authenticate] :as opts}]
  (when-not card (missing! :card))
  (when-not executor (missing! :executor))
  (let [caps {:streaming? (if (some? streaming?) streaming? true)
              :push-notifications? (if (some? push-notifications?) push-notifications? true)
              :extended-agent-card? (some? extended-card)}
        public (card/generate card caps)
        ext (when extended-card (card/generate (merge card extended-card) caps))]
    {:config {:card public
              :card-etag (card/etag public)
              :extended-card ext
              :capabilities caps
              :required-extensions (card/required-extensions public)
              :declared-extensions (card/declared-extensions public)
              :input-modes (get public "defaultInputModes")
              :output-modes (get public "defaultOutputModes")
              :executor executor
              :supported-versions (vec (or supported-versions [types/protocol-version]))
              :blocking-timeout-ms (or blocking-timeout-ms 60000)
              :task-retention-ms (or task-retention-ms 60000)
              :task-idle-timeout-ms (or task-idle-timeout-ms 300000)
              :max-push-configs (or max-push-configs 10)
              :allow-private-webhooks? (boolean allow-private-webhooks?)
              :authenticate authenticate}
     :store (or store (store/in-memory-store))
     :live (ConcurrentHashMap.)
     :retire (ConcurrentHashMap.)
     :scheduler (scheduler)
     :pusher (push/pusher (:push opts))}))

(defn close!
  "停调度器、中断活任务的执行器、关存储。"
  [srv]
  (.shutdownNow ^ScheduledExecutorService (:scheduler srv))
  (doseq [t (vals (:live srv))]
    (when-let [^Thread th (.get ^java.util.concurrent.atomic.AtomicReference (:executor t))] (.interrupt th)))
  (.clear ^ConcurrentHashMap (:live srv))
  (store/close! (:store srv))
  nil)

(defn config "运行时配置。" [srv] (:config srv))
(defn store-of "存储。" [srv] (:store srv))

;; ── 任务 ──────────────────────────────────────────────

(defn- task-opts [srv]
  {:store (:store srv)
   :register! (fn [t] (.put ^ConcurrentHashMap (:live srv) (task/id t) t))
   :on-change (fn [t] (schedule-retire! srv t))
   :push! (fn [id cfgs payload] (push/deliver! (:pusher srv) id cfgs payload))})

(defn new-task
  "起新任务。opts：:context-id :owner :tenant :metadata :message :provisional?。非临时任务立即登记。"
  [srv opts]
  (let [t (task/create (merge opts (task-opts srv)))]
    (when-not (:provisional? opts)
      (.put ^ConcurrentHashMap (:live srv) (task/id t) t))
    t))

(defn live
  "活着的任务对象或 nil。"
  [srv task-id]
  (.get ^ConcurrentHashMap (:live srv) task-id))

(defn- in-scope? [rec {:keys [owner tenant]}]
  (and (= owner (:owner rec)) (= tenant (:tenant rec))))

(defn lookup
  "按 ID 查任务（只在调用者的 owner + tenant 范围内）⇒ `[:live 任务]` / `[:stored 记录]` / nil。"
  [srv task-id scope]
  (when (string? task-id)
    (if-let [t (live srv task-id)]
      (when (in-scope? (task/snapshot t) scope) [:live t])
      (when-let [rec (store/get-task (:store srv) task-id)]
        (when (in-scope? rec scope) [:stored rec])))))

(defn activate
  "拿可推进的任务对象：活着就给，否则按存储记录重建（同一任务只重建一份；孤儿置 :failed）。
   ⇒ `[:ok 任务]` / `[:terminal 记录]` / nil。"
  [srv task-id scope]
  (let [[tag x] (lookup srv task-id scope)]
    (case tag
      nil nil
      :live [:ok x]
      :stored (let [rec x]
              (if (types/terminal? (:state rec))
                [:terminal rec]
                (let [opts (task-opts srv)
                      t (.compute ^ConcurrentHashMap (:live srv) task-id
                                  (reify BiFunction
                                    (apply [_ _ existing]
                                      (or existing (task/restore (store/get-task (:store srv) task-id) opts)))))]
                  (schedule-retire! srv t)
                  [:ok t]))))))

;; ── 退休 ──────────────────────────────────────────────

(defn- retire-delay [srv t]
  (let [{:keys [task-retention-ms task-idle-timeout-ms]} (:config srv)
        s (task/state t)]
    (cond
      (or (task/provisional? t) (task/discarded? t)) nil
      (types/terminal? s) task-retention-ms
      (and (types/interrupted? s) (zero? (task/subscriber-count t)) (not (task/executor-running? t)))
      task-idle-timeout-ms
      :else nil)))

(defn- schedule-retire! [srv t]
  (let [^ConcurrentHashMap retire (:retire srv)
        id (task/id t)]
    (when-let [^ScheduledFuture old (.remove retire id)] (.cancel old false))
    (when-let [d (retire-delay srv t)]
      (let [^ScheduledExecutorService sch (:scheduler srv)]
        (when-not (.isShutdown sch)
          (.put retire id
                (.schedule sch
                           ^Runnable (fn []
                                       (when (= d (retire-delay srv t))
                                         (.remove ^ConcurrentHashMap (:live srv) id t))
                                       (.remove retire id))
                           (long d) TimeUnit/MILLISECONDS)))))))
