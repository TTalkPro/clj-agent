(ns im.ttalk.agent.a2a.pause-test
  "clj-agent 执行器的审批挂起跨进程续跑：两套各自新建的 server / PauseStore / ChatMemory / chat-client
   （= 两个进程），只共享磁盘上的 SQLite 文件（A2A 任务存储 + clj-agent 的 sqlite-pause-store）。
   第二个进程的 ChatMemory 是空的内存实现 —— 对话历史靠快照自带的 transcript 回填。"
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.a2a.executor.agent :as agent-exec]
            [im.ttalk.agent.a2a.ops :as ops]
            [im.ttalk.agent.a2a.server :as server]
            [im.ttalk.agent.a2a.store.sqlite :as a2a-sqlite]
            [im.ttalk.agent.chat-client :as chat-client]
            [im.ttalk.agent.filter.memory :as mf]
            [im.ttalk.agent.memory :as memory]
            [im.ttalk.agent.model.response :as response]
            [im.ttalk.agent.pause :as pause]
            [im.ttalk.agent.tool :refer [deftool]])
  (:import (java.io File)))

(def ^:private executed (atom 0))
(def ^:private env-ok (atom false))

(deftool delete-files
  "删除文件（敏感，要审批）"
  [[path :string "路径"]]
  (swap! executed inc)
  (str "已删除 " path))

(deftool fetch-data
  "依赖外部凭证的取数工具"
  []
  (if @env-ok
    "数据到手"
    (throw (ex-info "凭证失效" {:error-class :environment}))))

(defn- model
  "看到工具结果 ⇒ 收尾（把结果复述出来）；否则按用户的话要求调对应工具。"
  []
  {:chat-fn (fn [messages _opts]
              (if-let [tool-result (some #(when (= :tool (:role %)) (:content %)) (reverse messages))]
                (response/make-response :text (str "结果：" tool-result))
                (let [user (str (:content (last (filter #(= :user (:role %)) messages))))]
                  (if (str/includes? user "取数")
                    (response/make-response :text nil :tool-calls [{:id "f1" :name "fetch-data" :args {}}])
                    (response/make-response :text nil :tool-calls [{:id "d1" :name "delete-files"
                                                                    :args {:path "/tmp/x"}}])))))})

(defn- temp-db [] (.getAbsolutePath (File/createTempFile "a2a-pause" ".db")))

(defn- start-process
  "一个「进程」：全部对象新建，只认磁盘上的两个库文件。"
  [{:keys [task-db pause-db invoke-opts]}]
  (let [ps (pause/sqlite-pause-store pause-db)
        mem (memory/in-memory-store)
        cc (chat-client/build-chat-client {:chat-model (model) :tools [#'delete-files #'fetch-data]
                                           :filters [(mf/memory-filter mem)]})]
    {:ps ps
     :srv (server/server {:card {:name "ops" :description "ops agent" :url "http://localhost/a2a"}
                          :store (a2a-sqlite/sqlite-store task-db)
                          :executor (agent-exec/executor cc {:memory-store mem :pause-store ps
                                                             :invoke-opts invoke-opts})})}))

(defn- stop-process [{:keys [srv ps]}]
  (server/close! srv)
  (.close ^java.io.Closeable ps))

(defn- send! [{:keys [srv]} text extra]
  (get-in (ops/call srv :send-message {"message" (merge (c/text-message :user text) extra)}) [:ok "task"]))

(defn- state [t] (get-in t ["status" "state"]))
(defn- artifact-text [t] (c/message-text (first (get t "artifacts"))))

(defmacro ^:private with-dbs [[task-db pause-db] & body]
  `(let [~task-db (temp-db) ~pause-db (temp-db)]
     (try ~@body
          (finally (io/delete-file ~task-db true) (io/delete-file ~pause-db true)))))

(defn- pause-across-restart
  "进程 1 跑到挂起后退出；返回 [task-id 进程 2]。"
  [task-db pause-db text invoke-opts]
  (let [p1 (start-process {:task-db task-db :pause-db pause-db :invoke-opts invoke-opts})
        t1 (send! p1 text {})]
    (is (= "TASK_STATE_INPUT_REQUIRED" (state t1)))
    (stop-process p1)
    [(get t1 "id") (start-process {:task-db task-db :pause-db pause-db :invoke-opts invoke-opts})]))

(def ^:private approval-opts {:tool-gate (fn [_] :pause)})

(deftest approval-resumes-in-another-process
  (reset! executed 0)
  (with-dbs [task-db pause-db]
    (let [[id p2] (pause-across-restart task-db pause-db "清理临时文件" approval-opts)]
      (try
        (is (zero? @executed) "挂起时工具还没执行")
        (is (some? (pause/pause-load (:ps p2) (agent-exec/pause-key id))) "快照在新进程里读得到")
        (testing "新进程里回 approve：resume 执行挂起的工具并收尾"
          (let [t (send! p2 "approve" {"taskId" id})]
            (is (= "TASK_STATE_COMPLETED" (state t)))
            (is (= 1 @executed))
            (is (= "结果：已删除 /tmp/x" (artifact-text t)))))
        (is (nil? (pause/pause-load (:ps p2) (agent-exec/pause-key id))) "续跑完成后快照清掉")
        (finally (stop-process p2))))))

(deftest rejection-resumes-in-another-process
  (reset! executed 0)
  (with-dbs [task-db pause-db]
    (let [[id p2] (pause-across-restart task-db pause-db "清理临时文件" approval-opts)]
      (try
        (let [t (send! p2 "no, keep them" {"taskId" id})]
          (is (= "TASK_STATE_COMPLETED" (state t)))
          (is (zero? @executed) "拒绝 ⇒ 工具没执行")
          (is (str/includes? (artifact-text t) "拒绝") "模型拿到的是拒绝结果"))
        (finally (stop-process p2))))))

(deftest env-retry-resumes-in-another-process
  (reset! env-ok false)
  (with-dbs [task-db pause-db]
    (let [[id p2] (pause-across-restart task-db pause-db "取数" {:on-env-error :pause})]
      (try
        (testing "环境修好后在新进程里回 approve ⇒ :retry 重跑失败的调用"
          (reset! env-ok true)
          (let [t (send! p2 "approve" {"taskId" id})]
            (is (= "TASK_STATE_COMPLETED" (state t)))
            (is (= "结果：数据到手" (artifact-text t)))))
        (finally (stop-process p2))))))

(deftest env-retry-proceed-hands-error-to-model
  (reset! env-ok false)
  (with-dbs [task-db pause-db]
    (let [[id p2] (pause-across-restart task-db pause-db "取数" {:on-env-error :pause})]
      (try
        (testing "回别的 ⇒ :proceed，错误结果交给模型"
          (let [t (send! p2 "skip it" {"taskId" id})]
            (is (= "TASK_STATE_COMPLETED" (state t)))
            (is (str/includes? (artifact-text t) "凭证失效"))))
        (finally (stop-process p2))))))
