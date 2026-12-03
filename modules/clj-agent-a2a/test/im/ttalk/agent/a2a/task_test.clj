(ns im.ttalk.agent.a2a.task-test
  "任务对象：状态机、history、产物分块、订阅事件、执行器生命周期、临时任务、重建。"
  (:require [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.a2a.store :as store]
            [im.ttalk.agent.a2a.task :as task])
  (:import (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(defn- new-task
  ([] (new-task nil))
  ([opts] (task/create (merge {:context-id "ctx" :message (c/text-message :user "hi")} opts))))

(defn- take! [^LinkedBlockingQueue q] (.poll q 2 TimeUnit/SECONDS))

(defn- wait-state [t want]
  (loop [n 100]
    (cond (= want (task/state t)) true
          (zero? n) (throw (ex-info "never reached" {:want want :got (task/state t)}))
          :else (do (Thread/sleep 20) (recur (dec n))))))

(deftest transitions
  (let [t (new-task)]
    (is (= :submitted (task/state t)))
    (is (= "ctx" (get-in (task/snapshot t) [:history 0 "contextId"])))
    (is (task/working! t))
    (is (task/working! t "still going"))
    (is (false? (task/set-status! t :submitted nil)))
    (is (task/request-input! t "name?"))
    (is (task/working! t))
    (is (task/complete! t "done"))
    (is (false? (task/working! t)))
    (is (= :not-cancelable (task/cancel! t)))
    (is (false? (task/add-message! t (c/text-message :user "x"))))
    (let [snap (task/snapshot t)]
      (is (= ["ROLE_USER" "ROLE_AGENT" "ROLE_AGENT"] (mapv #(get % "role") (:history snap))))
      (is (= [{"text" "done"}] (get-in snap [:artifacts 0 "parts"]))))))

(deftest artifact-append
  (let [t (new-task)
        a {"artifactId" "a" "parts" [{"text" "1"}]}]
    (task/append-artifact! t a false false)
    (task/append-artifact! t (assoc a "parts" [{"text" "2"}]) true true)
    (task/add-artifact! t {"artifactId" "b" "parts" [{"text" "x"}]})
    (task/add-artifact! t {"artifactId" "b" "parts" [{"text" "y"}]})
    (let [[a1 b] (:artifacts (task/snapshot t))]
      (is (= [{"text" "1"} {"text" "2"}] (get a1 "parts")))
      (is (= [{"text" "y"}] (get b "parts")) "不带 append 的同 id 产物整体替换"))))

(deftest subscriber-events-in-order
  (let [t (new-task)
        {:keys [queue]} (task/subscribe! t)]
    (task/working! t)
    (task/add-artifact! t "r")
    (task/complete! t nil)
    (let [evs (repeatedly 3 #(take! queue))]
      (is (= [:status-update :artifact-update :status-update] (mapv first evs)))
      (is (= "TASK_STATE_WORKING" (get-in (second (first evs)) ["status" "state"])))
      (is (= :completed (nth (last evs) 2))))))

(deftest executor-crash-fails-task
  (let [t (new-task)]
    (task/run! t (fn [] (task/working! t) (throw (RuntimeException. "boom"))))
    (wait-state t :failed)
    (is (= "executor crashed: boom" (c/message-text (:status-message (task/snapshot t)))))))

(deftest cancel-interrupts-executor
  (let [t (new-task)
        interrupted (promise)]
    (task/run! t (fn [] (try (Thread/sleep 60000) (catch InterruptedException _ (deliver interrupted true)))))
    (Thread/sleep 50)
    (is (= :executor-running (task/run! t (fn []))))
    (is (= :ok (task/cancel! t)))
    (is (true? (deref interrupted 2000 false)))
    (is (= :canceled (task/state t)))))

;; ── 临时任务 ─────────────────────────────────────────

(deftest provisional-reply-message
  (let [s (store/in-memory-store)
        t (new-task {:store s :provisional? true})
        {:keys [queue]} (task/subscribe! t)]
    (testing "不带消息的进度静默吸收：不发事件、不写存储"
      (task/working! t)
      (is (nil? (.poll ^LinkedBlockingQueue queue)))
      (is (nil? (store/get-task s (task/id t)))))
    (task/reply-message! t "hi there")
    (let [[kind m] (take! queue)]
      (is (= :message kind))
      (is (= "hi there" (c/message-text m))))
    (is (task/discarded? t))
    (is (nil? (store/get-task s (task/id t))) "不留记录")))

(deftest provisional-commit-on-visible-event
  (let [s (store/in-memory-store)
        registered (atom nil)
        t (new-task {:store s :provisional? true :register! #(reset! registered (task/id %))})
        {:keys [queue]} (task/subscribe! t)]
    (task/working! t "visible progress")
    (let [[kind snap state] (take! queue)]
      (is (= :task kind))
      (is (false? (:provisional? snap)))
      (is (= :submitted state)))
    (is (= :status-update (first (take! queue))))
    (is (= (task/id t) @registered))
    (is (= :working (:state (store/get-task s (task/id t)))))
    (testing "已提交后回 Message ⇒ 以该消息完成"
      (task/reply-message! t "final")
      (is (= :completed (task/state t)))
      (is (= "final" (c/message-text (:status-message (task/snapshot t))))))))

(deftest abandon-provisional
  (let [t (new-task {:provisional? true})
        interrupted (promise)]
    (task/run! t (fn [] (try (Thread/sleep 60000) (catch InterruptedException _ (deliver interrupted true)))))
    (Thread/sleep 50)
    (task/abandon! t)
    (is (true? (deref interrupted 2000 false)))
    (is (task/discarded? t))))

(deftest executor-silent-end-commits
  (let [registered (promise)
        t (new-task {:provisional? true :register! #(deliver registered %)})]
    (task/run! t (fn [] (task/working! t)))
    (is (some? (deref registered 2000 nil)))
    (is (false? (task/provisional? t)))))

;; ── 重建 ─────────────────────────────────────────────

(deftest restore-orphan-fails
  (let [s (store/in-memory-store)
        now (System/currentTimeMillis)
        rec {:id "t-r" :context-id "c" :owner "o" :tenant nil :state :working :status-message nil
             :status-timestamp now :history [] :artifacts [] :metadata {} :created-at now :updated-at now}]
    (is (= :failed (task/state (task/restore rec {:store s}))))
    (is (= :failed (:state (store/get-task s "t-r"))))
    (is (= :input-required (task/state (task/restore (assoc rec :id "t-i" :state :input-required) {:store s}))))))
