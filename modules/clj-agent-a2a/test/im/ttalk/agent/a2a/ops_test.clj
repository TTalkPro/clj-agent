(ns im.ttalk.agent.a2a.ops-test
  "操作层（绑定无关）测试：进程内直接调 im.ttalk.agent.a2a.ops。"
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.a2a.ops :as ops]
            [im.ttalk.agent.a2a.server :as server]
            [im.ttalk.agent.a2a.store :as store]
            [im.ttalk.agent.a2a.task :as task]
            [im.ttalk.agent.a2a.types :as types]))

(defn executor [{:keys [message task]}]
  (case (c/message-text message)
    "ask" [:input-required "what is your name?"]
    "auth" [:auth-required "please sign in"]
    "reject" [:rejected "no"]
    "fail" [:error "broken"]
    "crash" (throw (RuntimeException. "boom"))
    "block" (Thread/sleep 600000)
    "msg" [:message "quick answer"]
    "emit-then-msg" (do (task/working! task "thinking") [:message "done thinking"])
    "slow-msg" (do (Thread/sleep 300) [:message "late"])
    "silent" nil
    "stream" (let [art (c/new-artifact "part-1" {:artifact-id "a1"})]
               (task/working! task "step 1")
               (task/append-artifact! task art false false)
               (task/append-artifact! task (assoc art "parts" [(c/text-part "part-2")]) true true)
               (task/complete! task nil)
               nil)
    [:ok (str "echo: " (c/message-text message))]))

(defn- make [extra]
  (server/server (merge {:card {:name "t" :description "test agent" :url "http://localhost/a2a"}
                         :executor executor
                         :allow-private-webhooks? true}
                        extra)))

(defmacro with-server [[sym extra] & body]
  `(let [~sym (make ~extra)]
     (try ~@body (finally (server/close! ~sym)))))

(defn- msg [text] (c/text-message :user text))
(defn- send! ([s text] (send! s text {})) ([s text extra] (ops/call s :send-message (merge {"message" (msg text)} extra))))
(defn- state [t] (get-in t ["status" "state"]))
(defn- err-type [r] (get-in r [:error :type]))

(defn- drain [st]
  (loop [acc []]
    (let [r (ops/stream-next st 2000)]
      (case r
        :done acc
        :timeout (throw (ex-info "stream timeout" {:acc acc}))
        (recur (conj acc (second r)))))))

(defn- wait-until [f]
  (loop [n 150] (cond (f) true (zero? n) (throw (ex-info "condition never met" {})) :else (do (Thread/sleep 20) (recur (dec n))))))

;; ── SendMessage ──────────────────────────────────────

(deftest send-message-basics
  (with-server [s {}]
    (testing "阻塞发送等到终态，产物与历史齐全"
      (let [t (get-in (send! s "hi") [:ok "task"])
            [user-msg] (get t "history")]
        (is (= "TASK_STATE_COMPLETED" (state t)))
        (is (= [{"text" "echo: hi"}] (get-in t ["artifacts" 0 "parts"])))
        (is (= "ROLE_USER" (get user-msg "role")))
        (is (= (get t "id") (get user-msg "taskId")))
        (is (string? (get t "contextId")))))
    (testing "returnImmediately 立即返回未完成任务，可取消"
      (let [t (get-in (send! s "block" {"configuration" {"returnImmediately" true}}) [:ok "task"])]
        (is (not= "TASK_STATE_COMPLETED" (state t)))
        (is (= "TASK_STATE_CANCELED" (state (:ok (ops/call s :cancel-task {"id" (get t "id")})))))))
    (testing "historyLength = 0 不出 history"
      (is (not (contains? (get-in (send! s "hi" {"configuration" {"historyLength" 0}}) [:ok "task"]) "history"))))
    (testing "客户端给的 contextId 被沿用"
      (is (= "ctx-1" (get-in (ops/call s :send-message {"message" (assoc (msg "hi") "contextId" "ctx-1")})
                             [:ok "task" "contextId"]))))
    (testing "各种结果映射到对应状态"
      (doseq [[in want] [["ask" "TASK_STATE_INPUT_REQUIRED"] ["auth" "TASK_STATE_AUTH_REQUIRED"]
                         ["reject" "TASK_STATE_REJECTED"] ["fail" "TASK_STATE_FAILED"] ["crash" "TASK_STATE_FAILED"]]]
        (is (= want (state (get-in (send! s in) [:ok "task"]))) in)))))

(deftest multi-turn-and-errors
  (with-server [s {}]
    (testing "input-required 多轮：带 taskId 续接"
      (let [t1 (get-in (send! s "ask") [:ok "task"])
            id (get t1 "id")
            t2 (get-in (ops/call s :send-message {"message" (assoc (msg "Ada") "taskId" id)}) [:ok "task"])]
        (is (= "what is your name?" (c/message-text (get-in t1 ["status" "message"]))))
        (is (= id (get t2 "id")))
        (is (= "TASK_STATE_COMPLETED" (state t2)))
        (is (= ["ROLE_USER" "ROLE_AGENT" "ROLE_USER"] (mapv #(get % "role") (get t2 "history"))))))
    (testing "终态任务再发消息 ⇒ UnsupportedOperation"
      (let [id (get-in (send! s "hi") [:ok "task" "id"])]
        (is (= :unsupported-operation (err-type (ops/call s :send-message {"message" (assoc (msg "x") "taskId" id)}))))))
    (is (= :task-not-found (err-type (ops/call s :send-message {"message" (assoc (msg "x") "taskId" "task_nope")}))))
    (testing "contextId 与任务不符 ⇒ InvalidParams"
      (let [id (get-in (send! s "ask") [:ok "task" "id"])]
        (is (= :invalid-params (err-type (ops/call s :send-message {"message" (assoc (msg "x") "taskId" id
                                                                                       "contextId" "other")}))))))
    (testing "消息校验"
      (doseq [bad [{"role" "ROLE_USER" "parts" [{"text" "x"}]}
                   {"messageId" "m" "role" "ROLE_USER" "parts" []}]]
        (is (= :invalid-params (err-type (ops/call s :send-message {"message" bad}))))))
    (is (= :content-type-not-supported
           (err-type (send! s "hi" {"configuration" {"acceptedOutputModes" ["image/png"]}}))))))

;; ── Get / List / Cancel ──────────────────────────────

(deftest task-ops
  (with-server [s {}]
    (let [id (get-in (send! s "ask") [:ok "task" "id"])]
      (is (= 1 (count (get (:ok (ops/call s :get-task {"id" id "historyLength" 1})) "history"))))
      (is (= :task-not-found (err-type (ops/call s :get-task {"id" "nope"}))))
      (is (= :invalid-params (err-type (ops/call s :get-task {})))))
    (let [id (get-in (send! s "hi") [:ok "task" "id"])]
      (is (= :task-not-cancelable (err-type (ops/call s :cancel-task {"id" id})))))))

(deftest list-tasks
  (with-server [s {}]
    (dotimes [_ 5] (ops/call s :send-message {"message" (assoc (msg "hi") "contextId" "list-ctx")}))
    (send! s "ask")
    (let [p1 (:ok (ops/call s :list-tasks {"contextId" "list-ctx" "pageSize" 2}))
          p2 (:ok (ops/call s :list-tasks {"contextId" "list-ctx" "pageSize" 2 "pageToken" (get p1 "nextPageToken")}))
          p3 (:ok (ops/call s :list-tasks {"contextId" "list-ctx" "pageSize" 2 "pageToken" (get p2 "nextPageToken")}))]
      (is (= 5 (get p1 "totalSize")))
      (is (= 2 (count (get p1 "tasks"))))
      (is (every? #(not (contains? % "artifacts")) (get p1 "tasks")))
      (is (= "" (get p3 "nextPageToken")))
      (is (= 5 (count (distinct (map #(get % "id") (mapcat #(get % "tasks") [p1 p2 p3])))))))
    (is (= 1 (get (:ok (ops/call s :list-tasks {"status" "TASK_STATE_INPUT_REQUIRED"})) "totalSize")))
    (is (every? #(contains? % "artifacts")
                (get (:ok (ops/call s :list-tasks {"contextId" "list-ctx" "includeArtifacts" true})) "tasks")))
    (doseq [p [{"pageSize" 0} {"pageSize" 101} {"status" "done"} {"pageToken" "garbage!"} {"statusTimestampAfter" "yesterday"}]]
      (is (= :invalid-params (err-type (ops/call s :list-tasks p))) (pr-str p)))
    (is (zero? (get (:ok (ops/call s :list-tasks {"statusTimestampAfter" (types/ms->iso (+ (types/now-ms) 60000))}))
                    "totalSize")))))

(deftest isolation
  (with-server [s {}]
    (let [alice {:owner "key:alice" :authenticated? true}
          bob {:owner "key:bob" :authenticated? true}
          id (get-in (ops/call s :send-message {"message" (msg "hi")} alice) [:ok "task" "id"])]
      (is (contains? (ops/call s :get-task {"id" id} alice) :ok))
      (is (= :task-not-found (err-type (ops/call s :get-task {"id" id} bob))))
      (is (= :task-not-found (err-type (ops/call s :cancel-task {"id" id} bob))))
      (is (zero? (get (:ok (ops/call s :list-tasks {} bob)) "totalSize")))
      (is (= :task-not-found (err-type (ops/call s :get-task {"id" id "tenant" "t2"} alice))) "换 tenant 也看不到"))))

;; ── 流式 ─────────────────────────────────────────────

(deftest streaming
  (with-server [s {}]
    (testing "SendStreamingMessage：提交时的 Task 起头，状态 / 产物分块，终态关流"
      (let [[first-ev & more] (drain (:stream (ops/call s :send-streaming-message {"message" (msg "stream")})))
            id (get-in first-ev ["task" "id"])]
        (is (= "TASK_STATE_WORKING" (get-in first-ev ["task" "status" "state"])))
        (is (= ["statusUpdate" "artifactUpdate" "artifactUpdate" "statusUpdate"] (mapv #(first (keys %)) more)))
        (is (true? (get-in (nth more 2) ["artifactUpdate" "lastChunk"])))
        (is (= "TASK_STATE_COMPLETED" (get-in (last more) ["statusUpdate" "status" "state"])))
        (is (= ["part-1" "part-2"] (mapv #(get % "text") (get-in (:ok (ops/call s :get-task {"id" id}))
                                                                 ["artifacts" 0 "parts"]))))))
    (testing "流式在中断态关流"
      (is (= "TASK_STATE_INPUT_REQUIRED"
             (get-in (last (drain (:stream (ops/call s :send-streaming-message {"message" (msg "ask")}))))
                     ["statusUpdate" "status" "state"]))))
    (testing "SubscribeToTask：首事件是当前 Task，终态关流；终态任务不可订阅"
      (let [id (get-in (send! s "block" {"configuration" {"returnImmediately" true}}) [:ok "task" "id"])
            st (:stream (ops/call s :subscribe-to-task {"id" id}))]
        (is (= id (get-in (second (ops/stream-next st 1000)) ["task" "id"])))
        (ops/call s :cancel-task {"id" id})
        ;; 执行器的 WORKING 可能先到：读到 CANCELED 为止，之后流结束
        (is (= "TASK_STATE_CANCELED"
               (last (map #(get-in % ["statusUpdate" "status" "state"]) (drain st)))))
        (is (= :unsupported-operation (err-type (ops/call s :subscribe-to-task {"id" id}))))))))

(deftest capabilities-off
  (with-server [s {:streaming? false :push-notifications? false}]
    (is (= :unsupported-operation (err-type (ops/call s :send-streaming-message {"message" (msg "x")}))))
    (let [id (get-in (send! s "hi") [:ok "task" "id"])]
      (is (= :push-notification-not-supported
             (err-type (ops/call s :create-push-config {"taskId" id "url" "http://x/"})))))
    (is (= :unsupported-operation (err-type (ops/call s :get-extended-agent-card {}))))))

;; ── 只回 Message ─────────────────────────────────────

(deftest message-only
  (with-server [s {}]
    (testing "执行器只回 Message：结果是 message，不留任务"
      (let [m (get-in (send! s "msg") [:ok "message"])]
        (is (= "quick answer" (c/message-text m)))
        (is (= "ROLE_AGENT" (get m "role")))
        (is (string? (get m "contextId")))
        (is (not (contains? m "taskId")))
        (is (zero? (get (:ok (ops/call s :list-tasks {})) "totalSize")))))
    (testing "流式只回 Message：单个 message 事件后关流"
      (let [evs (drain (:stream (ops/call s :send-streaming-message {"message" (msg "msg")})))]
        (is (= 1 (count evs)))
        (is (contains? (first evs) "message"))))
    (testing "先发了带消息的状态再回 Message：以该消息完成"
      (let [t (get-in (send! s "emit-then-msg") [:ok "task"])]
        (is (= "TASK_STATE_COMPLETED" (state t)))
        (is (= "done thinking" (c/message-text (get-in t ["status" "message"]))))))
    (testing "returnImmediately 下回 Message 退化为完成"
      (let [id (get-in (send! s "msg" {"configuration" {"returnImmediately" true}}) [:ok "task" "id"])]
        (wait-until #(= "TASK_STATE_COMPLETED" (state (:ok (ops/call s :get-task {"id" id})))))))))

(deftest blocking-timeout
  (with-server [s {:blocking-timeout-ms 100}]
    (testing "超时：临时任务被提交并返回；之后再回的 Message 让任务完成"
      (let [t (get-in (send! s "slow-msg") [:ok "task"])]
        (is (= "TASK_STATE_WORKING" (state t)))
        (wait-until #(= "TASK_STATE_COMPLETED" (state (:ok (ops/call s :get-task {"id" (get t "id")})))))))
    (testing "执行器什么也没说就结束：任务被提交，等到超时返回 WORKING"
      (is (= "TASK_STATE_WORKING" (state (get-in (send! s "silent") [:ok "task"]))))))
  (testing "流被关掉（等待方离开）⇒ 临时任务丢弃"
    (with-server [s {}]
      (let [st (:stream (ops/call s :send-streaming-message {"message" (msg "block")}))]
        (is (= :timeout (ops/stream-next st 100)))
        (ops/stream-close! st)
        (is (zero? (get (:ok (ops/call s :list-tasks {})) "totalSize")))))))

;; ── 推送配置 / 扩展名片 ──────────────────────────────

(deftest push-configs
  (with-server [s {:max-push-configs 2}]
    (let [id (get-in (send! s "ask") [:ok "task" "id"])
          cfg {"taskId" id "url" "http://127.0.0.1:1/hook"
               "authentication" {"scheme" "Bearer" "credentials" "s3"}}
          c1 (:ok (ops/call s :create-push-config cfg))
          cid (get c1 "id")]
      (is (= "***" (get-in c1 ["authentication" "credentials"])))
      (is (= cid (get (:ok (ops/call s :get-push-config {"taskId" id "id" cid})) "id")))
      (is (contains? (ops/call s :create-push-config (assoc cfg "id" "second")) :ok))
      (is (= :invalid-params (err-type (ops/call s :create-push-config (assoc cfg "id" "third")))))
      (is (= 2 (count (get (:ok (ops/call s :list-push-configs {"taskId" id})) "configs"))))
      (is (= {} (:ok (ops/call s :delete-push-config {"taskId" id "id" cid}))))
      (is (= {} (:ok (ops/call s :delete-push-config {"taskId" id "id" cid}))) "删除幂等")
      (is (= :task-not-found (err-type (ops/call s :get-push-config {"taskId" id "id" cid})))))))

(deftest ssrf
  (with-server [s {:allow-private-webhooks? false}]
    (let [id (get-in (send! s "ask") [:ok "task" "id"])]
      (doseq [u ["http://127.0.0.1/h" "http://localhost/h" "http://10.1.2.3/h" "http://[::1]/h" "ftp://example.com/h"]]
        (is (= :invalid-params (err-type (ops/call s :create-push-config {"taskId" id "url" u}))) u)))))

(deftest extended-card
  (with-server [s {:extended-card {:description "secret details"}}]
    (is (= :unauthenticated (err-type (ops/call s :get-extended-agent-card {}))))
    (is (= "secret details" (get (:ok (ops/call s :get-extended-agent-card {} {:owner "key:x" :authenticated? true}))
                                 "description")))
    (is (= "test agent" (get-in (server/config s) [:card "description"])))
    (is (true? (get-in (server/config s) [:card "capabilities" "extendedAgentCard"])))))

;; ── 存储与重建 ───────────────────────────────────────

(deftest persistence
  (with-server [s {:task-retention-ms 0 :task-idle-timeout-ms 50}]
    (testing "任务对象退休后仍可查询（读存储）"
      (let [t (get-in (send! s "hi") [:ok "task"])
            id (get t "id")]
        (wait-until #(nil? (server/live s id)))
        (let [g (:ok (ops/call s :get-task {"id" id}))]
          (is (= "TASK_STATE_COMPLETED" (state g)))
          (is (= (get t "artifacts") (get g "artifacts"))))
        (is (= :task-not-cancelable (err-type (ops/call s :cancel-task {"id" id}))))))
    (testing "中断态任务空闲退休后，续接时从存储重建"
      (let [id (get-in (send! s "ask") [:ok "task" "id"])]
        (wait-until #(nil? (server/live s id)))
        (let [t2 (get-in (ops/call s :send-message {"message" (assoc (msg "Ada") "taskId" id)}) [:ok "task"])]
          (is (= "TASK_STATE_COMPLETED" (state t2)))
          (is (= 3 (count (get t2 "history")))))))
    (testing "推送配置存在存储里，任务退休后仍可读"
      (let [id (get-in (send! s "ask") [:ok "task" "id"])]
        (ops/call s :create-push-config {"taskId" id "url" "http://127.0.0.1:1/h" "id" "p1"})
        (wait-until #(nil? (server/live s id)))
        (is (= "p1" (get (:ok (ops/call s :get-push-config {"taskId" id "id" "p1"})) "id")))))
    (testing "孤儿任务（记录停在 WORKING、对象不在）读取时置 FAILED"
      (let [now (types/now-ms)]
        (store/put-task! (server/store-of s) {:id "task_orphan" :context-id "c" :owner "anonymous" :tenant nil
                                              :state :working :status-message nil :status-timestamp now
                                              :history [] :artifacts [] :metadata {} :created-at now :updated-at now})
        (is (= "TASK_STATE_FAILED" (state (:ok (ops/call s :get-task {"id" "task_orphan"})))))))))
