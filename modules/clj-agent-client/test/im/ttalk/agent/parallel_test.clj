(ns im.ttalk.agent.parallel-test
  "SA-07：并行分支选取策略 + 子 agent 上下文传递（designs/spring-ai-borrow.md §9）。"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.chat-client :as cc]
            [im.ttalk.agent.memory :as memory]
            [im.ttalk.agent.model.message :as msg]
            [im.ttalk.agent.model.response :as response]
            [im.ttalk.agent.parallel :as par]
            [im.ttalk.agent.subagent.delegate :as dl]))

(defn- after [ms v] (fn [] (Thread/sleep (long ms)) v))
(defn- boom [ms] (fn [] (Thread/sleep (long ms)) (throw (ex-info "坏了" {}))))

(deftest all-policy-test
  (let [r (par/run-parallel [(after 30 :a) (boom 10) (after 5 :c)] (par/all))]
    (is (= [:a nil :c] (:values r)) "声明顺序；失败的为 nil")
    (is (= [:selected :failed :selected] (:status r)))
    (is (contains? (:errors r) 1))
    (is (false? (:timed-out? r)))))

(deftest first-n-test
  (let [cancelled (atom #{})
        r (par/run-parallel [(after 2000 :slow) (after 10 :fast) (after 40 :mid)] (par/first-n 2)
                            :on-cancel #(swap! cancelled conj %))]
    (is (= [nil :fast :mid] (:values r)))
    (is (= #{1 2} (:selected r)))
    (is (= :cancelled ((:status r) 0)))
    (is (= #{0} @cancelled) "没结束的分支被取消")
    (is (:satisfied? r)))
  (testing "成功不够 n 个：全部结束后收，satisfied? false"
    (let [r (par/run-parallel [(boom 5) (after 5 :ok)] (par/first-n 2))]
      (is (= [nil :ok] (:values r)))
      (is (false? (:satisfied? r))))))

(deftest first-matching-test
  (let [r (par/run-parallel [(after 10 1) (after 20 4) (after 2000 6)] (par/first-matching even?))]
    (is (= [nil 4 nil] (:values r)))
    (is (= [:succeeded :selected :cancelled] (:status r)))))

(deftest timeout-policies-test
  (testing "succeeded-within：到点收下已成功的"
    (let [r (par/run-parallel [(after 10 :a) (after 3000 :b)] (par/succeeded-within 150))]
      (is (= [:a nil] (:values r)))
      (is (:timed-out? r))
      (is (:satisfied? r))))
  (testing "at-least：到点够数 → 收；不够 → 失败"
    (let [ok (par/run-parallel [(after 10 :a) (after 3000 :b)] (par/at-least 1 150))
          bad (par/run-parallel [(after 3000 :a) (after 3000 :b)] (par/at-least 1 100))]
      (is (= [:a nil] (:values ok)))
      (is (:satisfied? ok))
      (is (= [nil nil] (:values bad)))
      (is (false? (:satisfied? bad)))))
  (testing "with-timeout：all 到点判失败"
    (let [r (par/run-parallel [(after 10 :a) (after 3000 :b)] (par/with-timeout (par/all) 100))]
      (is (= #{} (:selected r)))
      (is (false? (:satisfied? r)))
      (is (:timed-out? r)))))

;;; ------------------------------------------------------------ 子 agent

(defn- echo-cm
  "子 agent 的模型：回「我看到 N 条消息，最后一条：…」，记下收到的消息。"
  [seen & [delay-ms]]
  {:chat-fn (fn [ms _]
              (when delay-ms (Thread/sleep (long delay-ms)))
              (swap! seen conj (vec ms))
              (response/make-response :text (str "看到" (count ms) "条：" (:content (last ms)))))})

(deftest without-dangling-test
  (let [h [(msg/user "q") (msg/assistant-tool-calls [(msg/tool-call "1" "t" {})]) (msg/tool-result "1" "t" "r")
           (msg/assistant-tool-calls [(msg/tool-call "2" "delegate" {})])]]
    (is (= 3 (count (dl/without-dangling h))))))

(deftest context-mode-test
  (let [parent (memory/in-memory-store)
        _ (memory/mem-add parent "p" [(msg/user "我叫小明") (msg/assistant "好的")
                                      (msg/user "帮我查资料")
                                      (msg/assistant-tool-calls [(msg/tool-call "c9" "research" {:task "x"})])])
        seen (atom [])
        mk (fn [mode] (dl/delegate-tool {:name "research"
                                         :subagent-fn (fn [_ _] {:chat-client (cc/build-chat-client {:chat-model (echo-cm seen)})})
                                         :context-mode mode
                                         :parent-memory parent}))]
    (testing ":isolated（缺省）：只看到任务"
      ((:handler (mk :isolated)) {:task "查天气"} {:conversation-id "p"})
      (is (= ["查天气"] (map :content (last @seen)))))
    (testing ":forked：父历史副本（去掉悬空调用）+ 任务"
      ((:handler (mk :forked)) {:task "查天气"} {:conversation-id "p"})
      (is (= ["我叫小明" "好的" "帮我查资料" "查天气"] (map :content (last @seen))))
      (is (= 4 (count (memory/mem-get parent "p"))) "父历史没被子 agent 写"))
    (testing "自定义"
      ((:handler (mk (fn [ms _ _] (take 1 ms)))) {:task "查天气"} {:conversation-id "p"})
      (is (= ["我叫小明" "查天气"] (map :content (last @seen)))))))

(deftest fanout-select-test
  (let [mk-cm (fn [task] {:chat-fn (fn [_ _]
                                     (Thread/sleep (if (str/includes? task "慢") 3000 20))
                                     (response/make-response :text (str task "完成")))})
        tool (dl/fanout-tool {:name "fan"
                              :subagent-fn (fn [args _] {:chat-client (cc/build-chat-client {:chat-model (mk-cm (:task args))})})
                              :select (par/first-n 1)
                              :timeout 10000})
        t0 (System/currentTimeMillis)
        out ((:handler tool) {:tasks ["慢任务" "快任务"]} {:conversation-id "x"})]
    (is (str/includes? out "快任务完成"))
    (is (str/includes? out "未采用"))
    (is (< (- (System/currentTimeMillis) t0) 2500) "不等慢的那个")))
