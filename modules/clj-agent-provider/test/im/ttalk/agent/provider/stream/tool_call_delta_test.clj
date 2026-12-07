(ns im.ttalk.agent.provider.stream.tool-call-delta-test
  "SA-05：流式暂定工具调用增量（`:tool-call-deltas` + `:partial? true`）。"
  (:require [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.provider.stream.anthropic :as anth]
            [im.ttalk.agent.provider.stream.openai :as oai]))

(defn- run [step init items]
  (reduce (fn [[st toks] x]
            (let [[st' td] (step x st)]
              [st' (if td (conj toks td) toks)]))
          [init []]
          items))

(deftest openai-partial-tool-calls-test
  (let [[state toks] (run oai/process-chunk (oai/make-initial-state)
                          [{:choices [{:delta {:tool_calls [{:index 0 :id "a" :function {:name "f" :arguments "{\"x\""}}
                                                            {:index 1 :id "b" :function {:name "g" :arguments ""}}]}}]}
                           {:choices [{:delta {:tool_calls [{:index 0 :function {:arguments ":1}"}}]}}]}
                           {:choices [{:delta {:tool_calls [{:index 1 :function {:arguments "{}"}}]}}]}])
        deltas (mapcat :tool-call-deltas toks)]
    (is (every? :partial? toks))
    (testing "首块带 id / name，后续块只有参数增量"
      (is (= [{:index 0 :id "a" :name "f" :args-delta "{\"x\""}
              {:index 1 :id "b" :name "g" :args-delta ""}]
             (vec (take 2 deltas))))
      (is (= {:index 0 :args-delta ":1}"} (nth deltas 2))))
    (testing "最终调用仍以累积结果为准"
      (let [tcs (get-in (oai/build-response state) [:choices 0 :message :tool_calls])]
        (is (= ["{\"x\":1}" "{}"] (mapv #(get-in % [:function :arguments]) tcs)))))))

(deftest anthropic-partial-tool-calls-test
  (let [[state toks] (run anth/process-event (anth/make-initial-state)
                          [{:type "message_start" :message {:id "m" :model "c"}}
                           {:type "content_block_start" :index 0 :content_block {:type "text" :text ""}}
                           {:type "content_block_delta" :index 0 :delta {:type "text_delta" :text "查一下"}}
                           {:type "content_block_stop" :index 0}
                           {:type "content_block_start" :index 1
                            :content_block {:type "tool_use" :id "tu1" :name "weather" :input {}}}
                           {:type "content_block_delta" :index 1 :delta {:type "input_json_delta" :partial_json "{\"city\":"}}
                           {:type "content_block_delta" :index 1 :delta {:type "input_json_delta" :partial_json "\"BJ\"}"}}
                           {:type "content_block_stop" :index 1}
                           {:type "message_delta" :delta {:stop_reason "tool_use"} :usage {:output_tokens 5}}])
        partial (filter :partial? toks)]
    (is (= ["查一下"] (keep :token toks)) "正文 token 照旧")
    (is (= [{:index 1 :id "tu1" :name "weather" :args-delta ""}
            {:index 1 :id "tu1" :args-delta "{\"city\":"}
            {:index 1 :id "tu1" :args-delta "\"BJ\"}"}]
           (vec (mapcat :tool-call-deltas partial))))
    (is (= {:city "BJ"} (get-in state [:content-blocks 1 :input])) "最终参数以 content_block_stop 解析的为准")))
