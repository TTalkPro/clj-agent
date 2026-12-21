(ns im.ttalk.agent.provider.reasoning-replay-test
  "OpenAI 兼容线的推理回传：响应里的 reasoning_content 抽成 :openai-reasoning，下一轮
   wire/openai 在那条 assistant 上原样带回。

   动机：DeepSeek 思考模式下带 tools 的请求，历史里每条 assistant 的 reasoning_content 都必须
   传回，缺了 400「The reasoning_content in the thinking mode must be passed back to the API」
   （https://api-docs.deepseek.com/guides/thinking_mode）。"
  (:require [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.model :as proto]
            [im.ttalk.agent.model.message :as msg]
            [im.ttalk.agent.provider.openai-compat-provider :as oc]
            [im.ttalk.agent.provider.wire.openai :as wire]))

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
