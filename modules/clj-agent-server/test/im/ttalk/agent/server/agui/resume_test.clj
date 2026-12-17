(ns im.ttalk.agent.server.agui.resume-test
  "interrupt 协议走真 HTTP（C# 那边这一段在 ChatAguiAgent 里测；这里是 clj-agent-agui 的 HITL 经 im.ttalk.agent.server.agui.resume 接上来）：
   前端工具 ⇒ RUN_FINISHED outcome=interrupt；下一次 /run 的 resume[] 续跑；坏答复在起 run 之前就回 4xx。"
  (:require [cheshire.core :as json]
            [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.agui.registry :as registry]
            [im.ttalk.agent.model.content :as content]
            [im.ttalk.agent.server.agui.support :as s :refer [with-agui]]))

(set! *warn-on-reflection* true)

(def ^:private confirm-tool
  {:name "confirm" :description "问用户要不要继续" :parameters {:type "object" :properties {}}})

(defn- run-body [rid & [extra]]
  (s/body "t-h" rid "帮我做" (merge {:tools [confirm-tool]} extra)))

(deftest frontend-tool-interrupt-and-resume
  (let [p (s/provider [(s/tool-call "tc-1" "confirm" {}) (s/text "好的，继续")])]
    (with-agui [c (s/start (registry/registry [(s/entry "keel" p)]))]
      (let [evs (:events (s/sse! c "agent/keel/run" (run-body "r-1")))
            fin (peek evs)
            iid (get-in fin [:outcome :interrupts 0 :id])]
        (is (= "RUN_FINISHED" (:type fin)))
        (is (= "interrupt" (get-in fin [:outcome :type])) "暂停走 interrupt 协议：收口与告知是同一条")
        (is (string? iid))
        (testing "暂停中又来一句、也没再声明那个前端工具 ⇒ 409（⛔ 不开一条永远等不到事件的流）"
          (let [r (s/post! c "agent/keel/run" (s/body "t-h" "r-x" "别管了"))]
            (is (= 409 (:status r)))
            (is (= "thread_awaiting_resume" (get-in r [:json :error])))))
        (testing "答复对不上 ⇒ 409 interrupt_mismatch；形状不对 ⇒ 400"
          (is (= "interrupt_mismatch" (get-in (s/post! c "agent/keel/run" (run-body "r-2" {:resume [{:interruptId "nope" :status "resolved"}]}))
                                              [:json :error])))
          (let [bad (s/post! c "agent/keel/run" (run-body "r-2" {:resume [{:status "resolved"}]}))]
            (is (= 400 (:status bad)))
            (is (= "interrupt_bad_resume" (get-in bad [:json :error])))))
        (let [evs2 (:events (s/sse! c "agent/keel/run" (run-body "r-2" {:resume [{:interruptId iid :status "resolved" :payload {:result "要"}}]})))]
          (is (= "RUN_STARTED" (:type (first evs2))))
          (is (= "r-2" (:runId (first evs2))))
          (is (= "RUN_FINISHED" (:type (peek evs2))))
          (is (nil? (:outcome (peek evs2))))
          (is (some #(= "好的，继续" (:delta %)) evs2))
          (is (some (fn [msgs] (some #(= "要" (:content %)) msgs)) @(:asked p)) "载荷即工具结果，回到了模型那里"))))))

(deftest resume-without-pause-is-409
  (with-agui [c (s/start (registry/registry [(s/entry "keel" (s/provider []))]))]
    (let [r (s/post! c "agent/keel/run" (s/body "t-z" "r-1" "hi" {:resume [{:interruptId "x" :status "resolved"}]}))]
      (is (= 409 (:status r)))
      (is (= "no_pending_interrupt" (get-in r [:json :error]))))
    (is (= 400 (:status (s/post! c "agent/keel/run" (json/generate-string {:threadId "t" :runId "r" :resume {}}))))
        "resume 不是数组 ⇒ RunAgentInput 校验就回 400")))

;; 续跑照常带本次请求声明的前端工具（feedbacks/2026-12-17-resume-drops-frontend-tools）：
;; 「检查 → 改 → 再检查」的第二轮还要能调同一把前端工具，并且挂起仍被认成前端工具而不是审批。
(deftest resume-keeps-frontend-tools
  (let [p (s/provider [(s/tool-call "tc-1" "confirm" {}) (s/tool-call "tc-2" "confirm" {}) (s/text "两次都确认了")])]
    (with-agui [c (s/start (registry/registry [(s/entry "keel" p)]))]
      (let [iid-1 (get-in (peek (:events (s/sse! c "agent/keel/run" (run-body "r-1"))))
                          [:outcome :interrupts 0 :id])
            evs-2 (:events (s/sse! c "agent/keel/run"
                                   (run-body "r-2" {:resume [{:interruptId iid-1 :status "resolved"
                                                             :payload {:result "第一次"}}]})))
            fin-2 (peek evs-2)
            itr-2 (get-in fin-2 [:outcome :interrupts 0])]
        (testing "① 续跑那一轮模型手上有前端工具 ⇒ 第二次调用照常挂起"
          (is (= "interrupt" (get-in fin-2 [:outcome :type])))
          (is (= "tc-2" (:id itr-2)))
          (is (= "frontend-tool" (get-in itr-2 [:metadata :kind])))
          "挂起分类靠的也是这份工具列表：少了它会被报成审批")
        (testing "② provider 前两轮收到的工具列表都含前端工具"
          (is (= [["confirm"] ["confirm"]] (vec (take 2 @(:tool-sets p))))))
        (testing "③ 第三次 resume 收尾"
          (let [evs-3 (:events (s/sse! c "agent/keel/run"
                                      (run-body "r-3" {:resume [{:interruptId (:id itr-2) :status "resolved"
                                                                :payload {:result "第二次"}}]})))]
            (is (nil? (:outcome (peek evs-3))))
            (is (= "RUN_FINISHED" (:type (peek evs-3))))
            (is (some #(= "两次都确认了" (:delta %)) evs-3))))))))

(deftest frontend-tool-result-with-image
  (let [p (s/provider [(s/tool-call "tc-1" "confirm" {}) (s/text "看到了")])]
    (with-agui [c (s/start (registry/registry [(s/entry "keel" p)]))]
      (let [evs (:events (s/sse! c "agent/keel/run" (run-body "r-1")))
            iid (get-in (peek evs) [:outcome :interrupts 0 :id])
            resume [{:interruptId iid :status "resolved"
                     :payload {:result "### Findings"
                               :content [{:type "image"
                                          :source {:type "data" :value "QUJD" :mimeType "image/png"}}]}}]
            evs2 (:events (s/sse! c "agent/keel/run" (run-body "r-2" {:resume resume})))]
        (is (= "RUN_FINISHED" (:type (peek evs2))))
        (let [tool-msg (last (mapcat #(filter (fn [m] (contains? #{:tool "tool"} (:role m))) %) @(:asked p)))]
          (is (= "### Findings" (content/text-of (:content tool-msg)))
              "result 文本在前")
          (is (= 1 (count (filter content/image? (:content tool-msg))))
              "content 里的图跟着进了同一条 tool 消息"))))))
