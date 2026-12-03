(ns im.ttalk.agent.a2a.store.sqlite
  "A2A 任务存储 —— SQLite adapter（designs/a2a-module.md §4）。**按需加载**：不 require 本 ns 就不碰 JDBC。

   **零新依赖**：`next.jdbc` / `sqlite-jdbc` 本来就是 `clj-agent-client` 的依赖（`im.ttalk.agent.memory.sqlite`
   在用），本模块依赖 client，传递可得。可以与 `memory.sqlite`、AG-UI 的 `thread-store.sqlite` 共用一个库文件（表名不撞）。

   表结构：
     a2a_tasks(id TEXT PK, owner TEXT, tenant TEXT, context_id TEXT, state TEXT, status_ts INTEGER, record TEXT)
     a2a_push_configs(task_id TEXT, id TEXT, seq INTEGER, config TEXT, PRIMARY KEY (task_id, id))
   record / config 存 JSON（`store/record->json`）；过滤与排序用的列单独存，`list-tasks` 整个下推成 SQL。

   ```clojure
   (require '[im.ttalk.agent.a2a.store.sqlite :as a2a-sqlite])
   (def store (a2a-sqlite/sqlite-store \"agent.db\"))
   (a2a.server/server {... :store store})
   ```"
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [im.ttalk.agent.a2a.store :as store]
            [im.ttalk.agent.a2a.types :as types]
            [next.jdbc :as jdbc]))

(set! *warn-on-reflection* true)

(defn- ensure-schema! [conn]
  (jdbc/execute! conn
    ["CREATE TABLE IF NOT EXISTS a2a_tasks (
        id TEXT PRIMARY KEY,
        owner TEXT NOT NULL,
        tenant TEXT,
        context_id TEXT NOT NULL,
        state TEXT NOT NULL,
        status_ts INTEGER NOT NULL,
        record TEXT NOT NULL)"])
  (jdbc/execute! conn
    ["CREATE INDEX IF NOT EXISTS idx_a2a_tasks_owner
        ON a2a_tasks(owner, tenant, status_ts DESC, id DESC)"])
  (jdbc/execute! conn
    ["CREATE TABLE IF NOT EXISTS a2a_push_configs (
        task_id TEXT NOT NULL,
        id TEXT NOT NULL,
        seq INTEGER NOT NULL,
        config TEXT NOT NULL,
        PRIMARY KEY (task_id, id))"]))

(defn- row->record [row]
  (when row (store/json->record (json/parse-string (:a2a_tasks/record row)))))

(defn- where-clause
  "query ⇒ [SQL 片段 参数…]。tenant 为 nil 时匹配 NULL（调用者隔离要精确匹配）。"
  [{:keys [owner tenant context-id state since]}]
  (let [conds (cond-> [["owner = ?" owner]
                       (if tenant ["tenant = ?" tenant] ["tenant IS NULL"])]
                context-id (conj ["context_id = ?" context-id])
                state (conj ["state = ?" (types/state->str state)])
                since (conj ["status_ts >= ?" since]))]
    (into [(str " WHERE " (str/join " AND " (map first conds)))]
          (mapcat rest conds))))

;; 单个常开连接 + locking 串行化（同 memory.sqlite：java.sql.Connection 不保证线程安全，`:memory:` 库也要它常开）
(defrecord SqliteStore [conn]
  store/TaskStore
  (put-task! [_ rec]
    (locking conn
      (jdbc/execute! conn
        ["INSERT INTO a2a_tasks (id, owner, tenant, context_id, state, status_ts, record)
          VALUES (?, ?, ?, ?, ?, ?, ?)
          ON CONFLICT(id) DO UPDATE SET owner = excluded.owner, tenant = excluded.tenant,
            context_id = excluded.context_id, state = excluded.state, status_ts = excluded.status_ts,
            record = excluded.record"
         (:id rec) (:owner rec) (:tenant rec) (:context-id rec) (types/state->str (:state rec))
         (:status-timestamp rec) (json/generate-string (store/record->json rec))]))
    nil)
  (get-task [_ id]
    (locking conn
      (row->record (jdbc/execute-one! conn ["SELECT record FROM a2a_tasks WHERE id = ?" id]))))
  (list-tasks [_ {:keys [offset limit] :as q}]
    (locking conn
      (let [[where & params] (where-clause q)
            total (:n (jdbc/execute-one! conn (into [(str "SELECT COUNT(*) AS n FROM a2a_tasks" where)] params)))
            rows (jdbc/execute! conn (into [(str "SELECT record FROM a2a_tasks" where
                                                 " ORDER BY status_ts DESC, id DESC LIMIT ? OFFSET ?")]
                                           (concat params [(or limit 50) (or offset 0)])))]
        {:tasks (mapv row->record rows) :total (long total)})))
  (delete-task! [_ id]
    (locking conn
      (jdbc/with-transaction [tx conn]
        (jdbc/execute! tx ["DELETE FROM a2a_tasks WHERE id = ?" id])
        (jdbc/execute! tx ["DELETE FROM a2a_push_configs WHERE task_id = ?" id])))
    nil)
  (put-push-config! [_ task-id cfg]
    (locking conn
      (jdbc/execute! conn
        ["INSERT INTO a2a_push_configs (task_id, id, seq, config)
          VALUES (?, ?, (SELECT COALESCE(MAX(seq), 0) + 1 FROM a2a_push_configs), ?)
          ON CONFLICT(task_id, id) DO UPDATE SET config = excluded.config"
         task-id (get cfg "id") (json/generate-string cfg)]))
    nil)
  (get-push-config [_ task-id id]
    (locking conn
      (some-> (jdbc/execute-one! conn ["SELECT config FROM a2a_push_configs WHERE task_id = ? AND id = ?" task-id id])
              :a2a_push_configs/config json/parse-string)))
  (list-push-configs [_ task-id]
    (locking conn
      (mapv #(json/parse-string (:a2a_push_configs/config %))
            (jdbc/execute! conn ["SELECT config FROM a2a_push_configs WHERE task_id = ? ORDER BY seq" task-id]))))
  (delete-push-config! [_ task-id id]
    (locking conn
      (jdbc/execute! conn ["DELETE FROM a2a_push_configs WHERE task_id = ? AND id = ?" task-id id]))
    nil)
  (close! [_]
    (.close ^java.sql.Connection conn)
    nil))

(defn sqlite-store
  "SQLite 存储 adapter。db-path：文件路径（\":memory:\" 为进程内库）。首次调用自动建表；持有一个常开连接，
   用完 `(store/close! s)`（server/close! 会调）。"
  [db-path]
  (let [conn (jdbc/get-connection {:dbtype "sqlite" :dbname db-path})]
    (ensure-schema! conn)
    (->SqliteStore conn)))
