(ns im.ttalk.agent.a2a.adapter-test
  "存储与执行器的 adapter：SQLite 与内存两个存储实现同一套行为（含服务端重启后续接）；
   普通 fn / 自定义 record / clj-agent 工具循环三种执行器。"
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.a2a.executor :as executor]
            [im.ttalk.agent.a2a.executor.agent :as agent-exec]
            [im.ttalk.agent.a2a.ops :as ops]
            [im.ttalk.agent.a2a.server :as server]
            [im.ttalk.agent.a2a.store :as store]
            [im.ttalk.agent.a2a.store.sqlite :as sqlite]
            [im.ttalk.agent.chat-client :as chat-client]
            [im.ttalk.agent.filter.memory :as mf]
            [im.ttalk.agent.memory :as memory]
            [im.ttalk.agent.model.response :as response]
            [im.ttalk.agent.tool :refer [deftool]])
  (:import (java.io File)))

;; ── 存储：两个 adapter 同一套行为 ────────────────────

(defn- rec [id ctx state ts & {:keys [owner tenant] :or {owner "o"}}]
  {:id id :context-id ctx :owner owner :tenant tenant :state state :status-message nil :status-timestamp ts
   :history [{"messageId" "m" "role" "ROLE_USER" "parts" [{"text" "hi"}]}] :artifacts [] :metadata {}
   :created-at ts :updated-at ts})

(defn- q [extra]
  (merge {:owner "o" :tenant nil :context-id nil :state nil :since nil :offset 0 :limit 10} extra))

(defn- contract [s]
  (doseq [i (range 1 6)]
    (store/put-task! s (rec (str "t" i) (if (even? i) "even" "odd") (if (= i 3) :completed :working) i)))
  (store/put-task! s (rec "other" "odd" :working 9 :owner "x"))
  (store/put-task! s (rec "tenanted" "odd" :working 9 :tenant "acme"))
  (is (= ["t5" "t4" "t3" "t2" "t1"] (mapv :id (:tasks (store/list-tasks s (q {}))))))
  (is (= 3 (:total (store/list-tasks s (q {:context-id "odd" :limit 2})))))
  (is (= ["t3"] (mapv :id (:tasks (store/list-tasks s (q {:state :completed}))))))
  (is (= 2 (:total (store/list-tasks s (q {:since 4})))))
  (is (= ["t2"] (mapv :id (:tasks (store/list-tasks s (q {:offset 3 :limit 1}))))))
  (is (= ["tenanted"] (mapv :id (:tasks (store/list-tasks s (q {:tenant "acme"}))))) "tenant 精确匹配")
  (is (= (rec "t1" "odd" :working 1) (store/get-task s "t1")) "记录原样往返")
  (store/put-task! s (assoc (rec "t1" "odd" :working 1) :state :failed :status-timestamp 99))
  (is (= :failed (:state (store/get-task s "t1"))) "覆盖写")
  (is (nil? (store/get-task s "nope")))
  (store/put-push-config! s "t2" {"id" "b" "url" "u1"})
  (store/put-push-config! s "t2" {"id" "a" "url" "u2"})
  (store/put-push-config! s "t2" {"id" "b" "url" "u3"})
  (is (= ["u3" "u2"] (mapv #(get % "url") (store/list-push-configs s "t2"))) "覆盖不改变顺序")
  (is (= "u2" (get (store/get-push-config s "t2" "a") "url")))
  (store/delete-push-config! s "t2" "a")
  (is (= 1 (count (store/list-push-configs s "t2"))))
  (store/delete-task! s "t2")
  (is (nil? (store/get-task s "t2")))
  (is (= [] (store/list-push-configs s "t2")) "删任务连带删配置"))

(deftest in-memory-store-contract (contract (store/in-memory-store)))

(deftest sqlite-store-contract
  (let [s (sqlite/sqlite-store ":memory:")]
    (try (contract s) (finally (store/close! s)))))

(defn- executor-fn [{:keys [message]}]
  (case (c/message-text message)
    "ask" [:input-required "name?"]
    [:ok (str "hello " (c/message-text message))]))

(deftest sqlite-survives-server-restart
  (let [f (File/createTempFile "a2a-store" ".db")
        path (.getAbsolutePath f)
        card {:name "t" :description "d" :url "http://localhost/a2a"}]
    (try
      (let [s1 (server/server {:card card :executor executor-fn :store (sqlite/sqlite-store path)})
            id (get-in (ops/call s1 :send-message {"message" (c/text-message :user "ask")}) [:ok "task" "id"])]
        (server/close! s1)
        (testing "新的 server、同一个库文件：任务还在，停在中断态的能续接"
          (let [s2 (server/server {:card card :executor executor-fn :store (sqlite/sqlite-store path)})]
            (try
              (is (= "TASK_STATE_INPUT_REQUIRED" (get-in (ops/call s2 :get-task {"id" id}) [:ok "status" "state"])))
              (let [t (get-in (ops/call s2 :send-message {"message" (assoc (c/text-message :user "Ada") "taskId" id)})
                              [:ok "task"])]
                (is (= "TASK_STATE_COMPLETED" (get-in t ["status" "state"])))
                (is (= "hello Ada" (c/message-text (first (get t "artifacts")))))
                (is (= 3 (count (get t "history")))))
              (is (= 1 (get (:ok (ops/call s2 :list-tasks {})) "totalSize")))
              (finally (server/close! s2))))))
      (finally (io/delete-file f true)))))

;; ── 执行器：三种 adapter ─────────────────────────────

(defrecord Upper []
  executor/Executor
  (execute [_ {:keys [message]}] [:ok (str/upper-case (c/message-text message))]))

(deftest custom-executor-record
  (let [s (server/server {:card {:name "t" :description "d" :url "http://localhost/a2a"} :executor (->Upper)})]
    (try
      (is (= "SHOUT" (c/message-text (first (get-in (ops/call s :send-message {"message" (c/text-message :user "shout")})
                                                    [:ok "task" "artifacts"])))))
      (finally (server/close! s)))))

(deftest executor-option-required
  (is (= :missing-option (im.ttalk.agent.a2a.errors/kind
                           (try (server/server {:card {:name "t" :description "d" :url "u"}}) (catch Exception ex ex))))))

(deftool get-weather
  "查城市天气"
  [[city :string "城市"]]
  (str city "：晴，22℃"))

(defn- user-texts [messages]
  (keep #(when (= :user (:role %)) (let [x (:content %)] (if (string? x) x (pr-str x)))) messages))

(defn echo-model
  "假模型：问天气 ⇒ 先调工具再收尾；否则复述用户说过的全部话（看得出记忆）。"
  []
  {:chat-fn (fn [messages _opts]
              (let [last-user (last (user-texts messages))
                    tool-result (some #(when (= :tool (:role %)) (:content %)) (reverse messages))]
                (cond
                  tool-result (response/make-response :text (str "天气：" tool-result))
                  (and last-user (str/includes? last-user "天气"))
                  (response/make-response :text nil :tool-calls [{:id "t1" :name "get-weather" :args {:city "杭州"}}])
                  :else (response/make-response :text (str "你说过：" (str/join " / " (user-texts messages)))))))})

(defn- agent-server [opts]
  (let [mem (memory/in-memory-store)
        cc (chat-client/build-chat-client {:chat-model (echo-model) :tools [#'get-weather]
                                           :filters [(mf/memory-filter mem)]})]
    (server/server {:card {:name "Weather Agent" :description "Answers weather questions" :url "http://localhost/a2a"}
                    :executor (agent-exec/executor cc (merge {:memory-store mem} opts))})))

(defn- send! [s text extra]
  (:ok (ops/call s :send-message {"message" (merge (c/text-message :user text) extra)})))

(deftest agent-executor-runs-tool-loop
  (let [s (agent-server {})]
    (try
      (let [t (get (send! s "杭州天气怎么样" {}) "task")]
        (is (= "TASK_STATE_COMPLETED" (get-in t ["status" "state"])))
        (is (= "天气：杭州：晴，22℃" (c/message-text (first (get t "artifacts"))))))
      (testing "同一 contextId 多轮：记忆接上"
        (send! s "第一句" {"contextId" "conv-1"})
        (let [text (c/message-text (first (get-in (send! s "第二句" {"contextId" "conv-1"}) ["task" "artifacts"])))]
          (is (str/includes? text "第一句"))
          (is (str/includes? text "第二句"))))
      (finally (server/close! s)))))

(deftest agent-executor-reply-as-message
  (let [s (agent-server {:reply :message})]
    (try
      (is (= "你说过：你好" (c/message-text (get (send! s "你好" {}) "message"))))
      (is (zero? (get (:ok (ops/call s :list-tasks {})) "totalSize")) "只回 Message，不留任务")
      (finally (server/close! s)))))

(deftest agent-executor-helpers
  (is (= "hi\n{\"k\":1}\n[file: https://x/a.png]\n[file: a.pdf]"
         (agent-exec/message->text {"parts" [{"text" "hi"} {"data" {"k" 1}} {"url" "https://x/a.png"}
                                             {"raw" "AQID" "filename" "a.pdf"}]})))
  (is (= :approved (agent-exec/default-decision (c/text-message :user " Approve "))))
  (is (= :approved (agent-exec/default-decision (c/text-message :user "同意"))))
  (is (= :rejected (agent-exec/default-decision (c/text-message :user "no way"))))
  (is (= :approved (agent-exec/default-decision {"parts" [{"data" {"approve" true}}]})))
  (is (= :rejected (agent-exec/default-decision {"parts" [{"data" {"approve" false}} {"text" "yes"}]}))))
