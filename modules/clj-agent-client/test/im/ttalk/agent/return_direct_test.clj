(ns im.ttalk.agent.return-direct-test
  "ToolCallingAdvisor 缺口补齐：return-direct + 可插拔续跑判据

   对标 Spring AI 2.0 ToolCallingAdvisor 的 return direct 与
   ToolExecutionEligibilityChecker。"
  (:require [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.chat-client :as chat-client]
            [im.ttalk.agent.context :as ctx]
            [im.ttalk.agent.tool :as tool :refer [deftool]]
            [im.ttalk.agent.memory :as memory]
            [im.ttalk.agent.model.response :as response]
            [im.ttalk.agent.filter.memory :as ma]
            [im.ttalk.agent.react :as react]))

(deftool handoff
  "转人工客服"
  [[reason :string "转接原因"]]
  {:return-direct true}
  (str "已转人工：" reason))

(deftool escalate
  "升级工单"
  [[level :string "级别"]]
  {:return-direct true}
  (str "已升级到 " level))

(deftool normal-tool
  "普通工具"
  [[x :string "输入"]]
  (str "处理了 " x))

(defn- build [tools cm store & {:keys [eligibility-fn]}]
  (chat-client/build-chat-client
    (cond-> {:chat-model cm
             :tools (vec tools)
             :filters (if store [(ma/memory-filter store)] [])}
      eligibility-fn (assoc :eligibility-fn eligibility-fn))))

;;; ============================================================
;;; return-direct
;;; ============================================================

(deftest return-direct-short-circuits-llm-test
  (let [calls (atom 0)
        cm {:chat-fn (fn [_ _]
                        (swap! calls inc)
                        (response/make-response
                          :text nil
                          :tool-calls [{:id "h1" :name "handoff"
                                        :args {:reason "退款纠纷"}}]))}
        store (memory/in-memory-store)
        k (build [#'handoff] cm store)
        result (react/invoke k store
                             [{:role :user :content "我要退款"}]
                             {:context (ctx/create)})]

    (testing "工具结果即最终答案"
      (is (= :completed (:status result)))
      (is (= "已转人工：退款纠纷" (response/response-text (:response result))))
      (is (true? (:return-direct result))))

    (testing "LLM 只被调用一次——结果不回灌（若回灌 chat-fn 会再返回 tool-call 而死循环）"
      (is (= 1 @calls)))

    (testing ":direct-messages 是内部键，不外泄给调用方"
      (is (not (contains? result :direct-messages))))))

(deftest return-direct-persists-transcript-test
  (testing "工具结果补落库 → 历史无悬空 tool_use（正常路径靠下一次 invoke-chat 落库，这里没有下一次）"
    (let [cm {:chat-fn (fn [_ _]
                          (response/make-response
                            :text nil
                            :tool-calls [{:id "h1" :name "handoff" :args {:reason "投诉"}}]))}
          store (memory/in-memory-store)
          k (build [#'handoff] cm store)
          cid "conv-direct"]
      (react/invoke k store
                    [{:role :user :content "投诉"}]
                    {:context (ctx/with-conversation-id (ctx/create) cid)})
      (let [history (memory/mem-get store cid)]
        (is (= [:user :assistant :tool] (mapv :role history))
            "完整 transcript：user → assistant(tool_calls) → tool(result)")
        (is (= "已转人工：投诉" (:content (last history))))
        (is (empty? (#'react/dangling-tool-call-ids history))
            "无悬空 tool_use——否则下个 turn 会被 heal 整条摘掉"))

      (testing "下一个 turn 的 heal 不会摘掉任何东西（历史完整）"
        (let [svc2 {:chat-fn (fn [_ _] (response/make-response :text "好的"))}
              k2 (build [#'handoff] svc2 store)]
          (react/invoke k2 store
                        [{:role :user :content "谢谢"}]
                        {:context (ctx/with-conversation-id (ctx/create) cid)})
          (is (= [:user :assistant :tool :user :assistant]
                 (mapv :role (memory/mem-get store cid)))))))))

(deftest return-direct-all-match-semantics-test
  (testing "混批（部分声明 return-direct）→ 照常回灌 LLM（与 Spring 的 allMatch 一致）"
    (let [calls (atom 0)
          cm {:chat-fn (fn [_ _]
                          (if (= 1 (swap! calls inc))
                            (response/make-response
                              :text nil
                              :tool-calls [{:id "h1" :name "handoff" :args {:reason "x"}}
                                           {:id "n1" :name "normal-tool" :args {:x "y"}}])
                            (response/make-response :text "综合回复")))}
          store (memory/in-memory-store)
          k (build [#'handoff #'normal-tool] cm store)
          result (react/invoke k store [{:role :user :content "hi"}] {:context (ctx/create)})]
      (is (= "综合回复" (response/response-text (:response result))))
      (is (nil? (:return-direct result)))
      (is (= 2 @calls) "混批仍回灌 → 第二次 LLM 调用")))

  (testing "整批都是 return-direct（多个）→ 结果按序拼接为最终答案"
    (let [cm {:chat-fn (fn [_ _]
                          (response/make-response
                            :text nil
                            :tool-calls [{:id "h1" :name "handoff" :args {:reason "a"}}
                                         {:id "e1" :name "escalate" :args {:level "P1"}}]))}
          store (memory/in-memory-store)
          k (build [#'handoff #'escalate] cm store)
          result (react/invoke k store [{:role :user :content "hi"}] {:context (ctx/create)})]
      (is (= "已转人工：a\n已升级到 P1" (response/response-text (:response result)))))))

(deftest return-direct-records-tool-calls-test
  (testing "return-direct 的工具照常出现在 :tool-calls-made"
    (let [cm {:chat-fn (fn [_ _]
                          (response/make-response
                            :text nil
                            :tool-calls [{:id "h1" :name "handoff" :args {:reason "z"}}]))}
          store (memory/in-memory-store)
          k (build [#'handoff] cm store)
          result (react/invoke k store [{:role :user :content "hi"}] {:context (ctx/create)})]
      (is (= [:handoff] (mapv :name (:tool-calls-made result)))))))

;;; ============================================================
;;; 可插拔续跑判据（ToolExecutionEligibilityChecker）
;;; ============================================================

(deftest eligibility-fn-test
  (testing "判据返回 false → 带 tool-call 的响应按最终答案收尾，工具不执行"
    (let [executed (atom false)
          cm {:chat-fn (fn [_ _]
                          (response/make-response
                            :text "我本想调工具"
                            :tool-calls [{:id "n1" :name "normal-tool" :args {:x "a"}}]))}
          store (memory/in-memory-store)
          k (build [#'normal-tool] cm store :eligibility-fn (fn [_resp _ctx] false))
          result (react/invoke k store [{:role :user :content "hi"}] {:context (ctx/create)})]
      (is (= :completed (:status result)))
      (is (= "我本想调工具" (response/response-text (:response result))))
      (is (false? @executed))
      (is (empty? (:tool-calls-made result)) "工具一个都没执行")))

  (testing "判据可读 context —— 预算耗尽即停"
    (let [calls (atom 0)
          cm {:chat-fn (fn [_ _]
                          (swap! calls inc)
                          (response/make-response
                            :text "停"
                            :tool-calls [{:id (str "n" @calls) :name "normal-tool" :args {:x "a"}}]))}
          store (memory/in-memory-store)
          k (build [#'normal-tool] cm store
                   :eligibility-fn (fn [_resp ctx] (pos? (ctx/get-var ctx :budget 0))))
          result (react/invoke k store [{:role :user :content "hi"}]
                               {:context (ctx/create {:budget 0})})]
      (is (= :completed (:status result)))
      (is (= 1 @calls))
      (is (empty? (:tool-calls-made result)))))

  (testing "缺省判据（未声明）→ 有 tool-call 就跑（行为不变）"
    (let [calls (atom 0)
          cm {:chat-fn (fn [_ _]
                          (if (= 1 (swap! calls inc))
                            (response/make-response
                              :text nil
                              :tool-calls [{:id "n1" :name "normal-tool" :args {:x "a"}}])
                            (response/make-response :text "完成")))}
          store (memory/in-memory-store)
          k (build [#'normal-tool] cm store)
          result (react/invoke k store [{:role :user :content "hi"}] {:context (ctx/create)})]
      (is (= "完成" (response/response-text (:response result))))
      (is (= [:normal-tool] (mapv :name (:tool-calls-made result)))))))

;;; ============================================================
;;; 失败先于交卷（Keelson 反馈 2026-12-16）
;;; ============================================================

(def ^:private selection "原选段（自编示例，假装它有四百多字）")

(deftool submit-throw
  "提交整段改写（太短就抛异常）"
  [[rewritten :string "整段改写"]]
  {:return-direct true}
  (if (< (count rewritten) (count selection))
    (throw (ex-info (str "rewritten 只有 " (count rewritten) " 字，请重新提交完整的整段改写") {}))
    rewritten))

(deftool submit-checked
  "提交整段改写（太短回业务错误；谓词认得它）"
  [[rewritten :string "整段改写"]]
  {:return-direct (fn [r] (not (re-find #"^\{\"error\"" (str r))))}
  (if (< (count rewritten) (count selection))
    (str "{\"error\":\"rewritten 只有 " (count rewritten) " 字，请重新提交\"}")
    rewritten))

(deftool submit-bad-pred
  "谓词自己抛异常"
  [[rewritten :string "整段改写"]]
  {:return-direct (fn [_] (throw (ex-info "谓词坏了" {})))}
  rewritten)

(deftool submit-stop
  "提交整段改写（成功才用 end-turn 收尾）"
  [[rewritten :string "整段改写"]]
  (if (< (count rewritten) (count selection))
    (throw (ex-info "太短，请重新提交完整的整段改写" {}))
    (tool/end-turn rewritten :submit)))

(defn- retry-model
  "第 1 次交 first-args，第 2 次交全稿，之后回一句文本。"
  [tool-name first-args calls]
  {:chat-fn (fn [_ _]
              (case (int (swap! calls inc))
                1 (response/make-response :text nil :tool-calls [{:id "c1" :name tool-name :args first-args}])
                2 (response/make-response :text nil :tool-calls [{:id "c2" :name tool-name :args {:rewritten (str selection "（改）")}}])
                (response/make-response :text "（模型又被问了一次）")))})

(defn- run-retry [tool-var first-args & [opts]]
  (let [calls (atom 0)
        store (memory/in-memory-store)
        k (build [tool-var] (retry-model (name (:name (meta tool-var))) first-args calls) store)
        r (react/invoke k store [{:role :user :content "把选段整段改写"}]
                        (merge {:context (ctx/create)} opts))]
    {:r r :calls @calls :text (response/response-text (:response r))}))

(deftest return-direct-failure-is-not-delivery-test
  (testing "抛异常 ⇒ 回灌，模型第 2 次交全稿才收尾"
    (let [{:keys [r calls text]} (run-retry #'submit-throw {:rewritten "短"})]
      (is (= 2 calls))
      (is (true? (:return-direct r)))
      (is (= (str selection "（改）") text))))
  (testing "参数校验不过 ⇒ 回灌（库自己写的「请修正后重试」不当答案）"
    (let [{:keys [r calls text]} (run-retry #'submit-throw {})]
      (is (= 2 calls))
      (is (= (str selection "（改）") text))
      (is (true? (:return-direct r)))))
  (testing "gate 拒绝 ⇒ 回灌（拒绝文案不当答案）"
    (let [n (atom 0)
          gate (fn [_] (if (= 1 (swap! n inc)) {:reject "先别交"} :proceed))
          {:keys [calls text]} (run-retry #'submit-throw {:rewritten (str selection "（改）")} {:tool-gate gate})]
      (is (= 2 calls))
      (is (= (str selection "（改）") text)))))

(deftest return-direct-predicate-test
  (testing "谓词不认（业务打回）⇒ 回灌；认了 ⇒ 收尾"
    (let [{:keys [r calls text]} (run-retry #'submit-checked {:rewritten "短"})]
      (is (= 2 calls))
      (is (true? (:return-direct r)))
      (is (= (str selection "（改）") text))))
  (testing "一次就交对 ⇒ 1 次收尾"
    (let [{:keys [calls text]} (run-retry #'submit-checked {:rewritten (str selection "（改）")})]
      (is (= 1 calls))
      (is (= (str selection "（改）") text))))
  (testing "谓词抛异常 ⇒ 按未交卷：照常回灌，不炸回合"
    (let [{:keys [r calls]} (run-retry #'submit-bad-pred {:rewritten "x"})]
      (is (= 3 calls))
      (is (= :completed (:status r)))
      (is (nil? (:return-direct r)))))
  (testing "声明了谓词也算声明了 return-direct"
    (is (true? (tool/return-direct-tool? #'submit-checked)))
    (is (fn? (tool/return-direct-spec #'submit-checked)))
    (is (true? (tool/return-direct-spec #'handoff)))
    (is (false? (tool/return-direct-spec #'normal-tool)))))

(deftest end-turn-test
  (testing "end-turn：打回（抛异常）有下一轮，成功才停回合"
    (let [{:keys [r calls text]} (run-retry #'submit-stop {:rewritten "短"})]
      (is (= 2 calls))
      (is (= :completed (:status r)))
      (is (= :submit (:stopped-by r)))
      (is (= (str selection "（改）") text))))
  (testing "形状"
    (is (= {:result "x" :writes {:loop/stop {:reason "x" :by :tool}}} (tool/end-turn "x")))))
