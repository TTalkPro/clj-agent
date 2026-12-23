(ns im.ttalk.agent.provider.reasoning-replay-test
  "OpenAI 兼容线的推理回传：响应里的 reasoning_content 抽成 :openai-reasoning，下一轮
   wire/openai 在那条 assistant 上原样带回。

   动机：DeepSeek 思考模式下带 tools 的请求，历史里每条 assistant 的 reasoning_content 都必须
   传回，缺了 400「The reasoning_content in the thinking mode must be passed back to the API」
   （https://api-docs.deepseek.com/guides/thinking_mode）。"
  (:require [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.model :as proto]
            [im.ttalk.agent.model.message :as msg]
            [im.ttalk.agent.provider.common.base :as base]
            [im.ttalk.agent.provider.deepseek :as deepseek]
            [im.ttalk.agent.provider.openai-compat-provider :as oc]
            [im.ttalk.agent.provider.wire.openai :as wire]
            [im.ttalk.agent.provider.zhipu :as zhipu]))

(def ^:private raw-with-reasoning
  {:id "r1" :model "deepseek-v4-pro"
   :choices [{:message {:role "assistant" :content nil
                        :reasoning_content "先查天气再回答"
                        :tool_calls [{:id "call_1" :type "function"
                                      :function {:name "get-weather" :arguments "{\"city\":\"北京\"}"}}]}
              :finish_reason "tool_calls"}]})

(deftest openai-compat-captures-reasoning
  (let [p (oc/create-provider {:base-url "http://localhost:1/v1" :api-key "k"})]
    (is (satisfies? proto/IReplayableResponse p))
    (testing "有推理原文 ⇒ :openai-reasoning"
      (is (= {:format :openai-reasoning :data "先查天气再回答"}
             (proto/replay-blocks p raw-with-reasoning))))
    (testing "没有 / 空串 ⇒ nil(照旧走重建路径)"
      (is (nil? (proto/replay-blocks p {:choices [{:message {:content "你好"}}]})))
      (is (nil? (proto/replay-blocks p {:choices [{:message {:content "你好" :reasoning_content ""}}]}))))))

(defn- assistant-wire [m]
  (first (:messages (wire/neutral->wire [m]))))

(deftest wire-sends-reasoning-back
  (testing ":openai-reasoning ⇒ 工具调用那条带回 reasoning_content"
    (let [m (msg/with-blocks (msg/assistant-tool-calls [(msg/tool-call "call_1" "get-weather" {:city "北京"})])
              {:format :openai-reasoning :data "先查天气再回答"})
          w (assistant-wire m)]
      (is (= "先查天气再回答" (:reasoning_content w)))
      (is (= "call_1" (get-in w [:tool_calls 0 :id])))))
  (testing "没调工具的那条也带(DeepSeek:带 tools 时每条都要)"
    (is (= "想好了" (:reasoning_content
                    (assistant-wire (msg/with-blocks (msg/assistant "答案")
                                      {:format :openai-reasoning :data "想好了"}))))))
  (testing "宿主按 Anthropic 块落库回放的历史:thinking 块文本按序拼接,redacted 跳过,字符串键也认"
    (let [m (msg/with-blocks (msg/assistant "答案")
              {:format :anthropic-content
               :data [{"type" "thinking" "thinking" "第一段"}
                      {:type "redacted_thinking" :data "xxx"}
                      {:type "thinking" :thinking "第二段" :signature "s"}
                      {"type" "text" "text" "答案"}]})]
      (is (= "第一段第二段" (:reasoning_content (assistant-wire m))))))
  (testing "没有载荷 / 认不出的格式 / 只有正文的 Anthropic 块 ⇒ 不加字段"
    (is (not (contains? (assistant-wire (msg/assistant "你好")) :reasoning_content)))
    (is (not (contains? (assistant-wire (msg/with-blocks (msg/assistant "你好") {:format :gemini-parts :data []}))
                        :reasoning_content)))
    (is (not (contains? (assistant-wire (msg/with-blocks (msg/assistant "你好")
                                          {:format :anthropic-content :data [{:type "text" :text "你好"}]}))
                        :reasoning_content)))))

;;; ── 回传开关 :replay-reasoning? ──

(def ^:private history-with-reasoning
  [(msg/user "北京天气?")
   (msg/with-blocks (msg/assistant-tool-calls [(msg/tool-call "call_1" "get-weather" {:city "北京"})])
     {:format :openai-reasoning :data "先查天气再回答"})
   (msg/tool-result "call_1" "get-weather" "晴")])

(deftest wire-replay-switch
  (testing "opts {:replay-reasoning? false} ⇒ 不带 reasoning_content,其余逐字不变"
    (let [on (:messages (wire/neutral->wire history-with-reasoning))
          off (:messages (wire/neutral->wire history-with-reasoning {:replay-reasoning? false}))]
      (is (= "先查天气再回答" (:reasoning_content (second on))))
      (is (not (contains? (second off) :reasoning_content)))
      (is (= (update on 1 dissoc :reasoning_content) off))))
  (testing "显式 true 与缺省一样"
    (is (= (wire/neutral->wire history-with-reasoning)
           (wire/neutral->wire history-with-reasoning {:replay-reasoning? true})))))

(defn- sent-messages
  "provider 实际发出去的 wire messages(截住 base/call-api,不连网)。"
  [p]
  (let [seen (atom nil)]
    (with-redefs [base/call-api (fn [_cfg _llm msgs _tools] (reset! seen msgs) {:choices []})]
      (proto/call-llm p {:model "m"} history-with-reasoning nil))
    @seen))

(deftest provider-replay-defaults
  (testing "通用 OpenAI 兼容 / DeepSeek:缺省回传(DeepSeek 带 tools 缺了 400)"
    (is (true? (base/replay-reasoning? (:config (oc/create-provider {:base-url "http://localhost:1/v1" :api-key "k"})))))
    (is (true? (base/replay-reasoning? (:config (deepseek/create-provider {:api-key "k"})))))
    (is (= "先查天气再回答"
           (:reasoning_content (second (sent-messages (oc/create-provider {:base-url "http://localhost:1/v1" :api-key "k"})))))))
  (testing "智谱:缺省不回传"
    (let [p (zhipu/create-provider {:api-key "k"})]
      (is (false? (base/replay-reasoning? (:config p))))
      (is (not (contains? (second (sent-messages p)) :reasoning_content)))
      (testing "捕获照旧(载荷还挂在消息上,宿主落库 / 换家回放不受影响)"
        (is (= {:format :openai-reasoning :data "先查天气再回答"} (proto/replay-blocks p raw-with-reasoning))))))
  (testing "先看来源再看主机:智谱预设换成本机代理地址仍不回传;通用 provider 给 :provider-name :zhipu / 直连智谱主机也不回传"
    (is (false? (base/replay-reasoning? (:config (zhipu/create-provider {:api-key "k" :base-url "http://127.0.0.1:18731/v1"})))))
    (let [p (oc/create-provider {:base-url "http://127.0.0.1:18731/v1" :api-key "k" :provider-name :zhipu})]
      (is (false? (base/replay-reasoning? (:config p))))
      (is (not (contains? (second (sent-messages p)) :reasoning_content))))
    (doseq [u ["https://open.bigmodel.cn/api/coding/paas/v4" "https://api.z.ai/api/paas/v4"]]
      (is (false? (base/replay-reasoning? (:config (oc/create-provider {:base-url u :api-key "k"})))) u))
    (doseq [u ["https://notbigmodel.cn/v1" "https://xyz.ai/v1" "不是地址"]]
      (is (true? (base/replay-reasoning? (:config (oc/create-provider {:base-url u :api-key "k"})))) u))
    (is (true? (base/replay-reasoning? (:config (oc/create-provider {:base-url "http://127.0.0.1:1/v1" :api-key "k"
                                                                      :provider-name :deepseek}))))))
  (testing "显式给的压过来源与主机"
    (is (true? (base/replay-reasoning? (:config (oc/create-provider {:base-url "https://open.bigmodel.cn/api/paas/v4" :api-key "k"
                                                                      :replay-reasoning? true}))))))
  (testing "选项覆盖预设"
    (is (true? (base/replay-reasoning? (:config (zhipu/create-provider {:api-key "k" :replay-reasoning? true})))))
    (let [p (oc/create-provider {:base-url "http://localhost:1/v1" :api-key "k" :replay-reasoning? false})]
      (is (false? (base/replay-reasoning? (:config p))))
      (is (not (contains? (second (sent-messages p)) :reasoning_content))))))
