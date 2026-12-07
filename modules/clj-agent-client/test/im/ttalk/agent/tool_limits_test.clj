(ns im.ttalk.agent.tool-limits-test
  "SA-04：每回合工具调用上限 + 跨轮 usage 合计（designs/spring-ai-borrow.md §6）。"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.chat-client :as cc]
            [im.ttalk.agent.filter.memory :as mf]
            [im.ttalk.agent.memory :as memory]
            [im.ttalk.agent.model.response :as response]
            [im.ttalk.agent.react :as react]
            [im.ttalk.agent.simple-agent :as sa]))

(defn- tool [nm ran]
  {:name nm :description nm
   :input_schema {:type "object" :properties {}}
   :handler (fn [_ _] (swap! ran conj nm) (str nm "-ok"))})

(defn- scripted
  "依次返回给定响应；用完后回文本。"
  [responses seen]
  (let [q (atom responses)]
    (fn [ms _]
      (swap! seen conj (vec ms))
      (let [r (first @q)]
        (swap! q rest)
        (or r (response/make-response :text "完" :usage {:input_tokens 1 :output_tokens 1}))))))

(defn- calls-resp [& names]
  (response/make-response
   :tool-calls (vec (map-indexed (fn [i n] {:id (str n "-" i "-" (random-uuid)) :name n :args {}}) names))
   :usage {:input_tokens 10 :output_tokens 2}))

(defn- client [chat-fn ran]
  (let [store (memory/in-memory-store)]
    [(cc/build-chat-client {:chat-model {:chat-fn chat-fn}
                            :tools [(tool "a" ran) (tool "b" ran)]
                            :filters [(mf/memory-filter store)]})
     store]))

(deftest over-limit-calls-test
  (let [lim {:per-tool 2 :total 3}]
    (is (= [] (react/over-limit-calls lim [] [{:id 1 :name "a"} {:id 2 :name "a"}])))
    (is (= ["a"] (map (comp :name first)
                      (react/over-limit-calls lim [{:name :a}] [{:id 1 :name "a"} {:id 2 :name "a"}]))))
    (is (= [4] (map (comp :id first)
                    (react/over-limit-calls lim [{:name :a} {:name :b}] [{:id 3 :name "b"} {:id 4 :name "c"}])))
        "b 第 2 次、合计第 3 次都没超；c 是合计第 4 次 → 超"))
  (testing ":tools 给个别工具单独上限"
    (is (= 1 (count (react/over-limit-calls {:per-tool 10 :total 100 :tools {"a" 1}}
                                            [] [{:id 1 :name "a"} {:id 2 :name "a"}]))))))

(deftest tell-mode-test
  (let [ran (atom [])
        seen (atom [])
        [c store] (client (scripted [(calls-resp "a" "a") (calls-resp "a" "b")] seen) ran)
        r (react/invoke c store [{:role :user :content "go"}]
                        {:context {:conversation-id "x"} :tool-call-limits {:per-tool 2 :total 10}})]
    (is (= :completed (:status r)))
    (is (= ["a" "a" "b"] @ran) "第三次 a 没执行，b 照常")
    (let [tool-msgs (filter #(= :tool (:role %)) (memory/mem-get store "x"))]
      (is (some #(str/includes? (:content %) "上限") tool-msgs) "模型拿到「已达上限」的说明"))
    (testing "usage 跨轮合计：2 轮工具 + 1 轮收尾"
      (is (= {:input-tokens 21 :output-tokens 5 :total-tokens 26} (:usage r))))))

(deftest throw-mode-test
  (let [ran (atom [])
        [c store] (client (scripted [(calls-resp "a" "a" "a")] (atom [])) ran)
        t (try (react/invoke c store [{:role :user :content "go"}]
                             {:context {:conversation-id "y"}
                              :tool-call-limits {:per-tool 2 :mode :throw}})
               nil
               (catch Exception t t))]
    (is (= :tool-call-limit-exceeded (:reason (ex-data t))))
    (is (= ["a"] (:over (ex-data t))))
    (is (empty? @ran) "整批都不执行")))

(deftest defaults-and-off-test
  (testing "缺省开 = 每个工具 40"
    (let [ran (atom [])
          [c store] (client (scripted [(apply calls-resp (repeat 45 "a"))] (atom [])) ran)]
      (react/invoke c store [{:role :user :content "go"}] {:context {:conversation-id "z"}})
      (is (= 40 (count @ran)))))
  (testing "false = 不设限"
    (let [ran (atom [])
          [c store] (client (scripted [(apply calls-resp (repeat 45 "a"))] (atom [])) ran)]
      (react/invoke c store [{:role :user :content "go"}] {:context {:conversation-id "z1"}
                                                           :tool-call-limits false})
      (is (= 45 (count @ran)))))
  (testing "simple-agent 缺省也开"
    (let [ran (atom [])
          [c _] (client (scripted [(apply calls-resp (repeat 45 "a"))] (atom [])) ran)
          r (sa/chat (sa/create-agent {:chat-client c}) "go")]
      (is (= :completed (:status r)))
      (is (= 40 (count @ran)))))
  (testing "true = 缺省值（每个工具 40）"
    (let [ran (atom [])
          [c store] (client (scripted [(apply calls-resp (repeat 45 "a"))] (atom [])) ran)]
      (react/invoke c store [{:role :user :content "go"}] {:context {:conversation-id "z2"}
                                                           :tool-call-limits true})
      (is (= 40 (count @ran))))))

(deftest simple-agent-passthrough-test
  (let [ran (atom [])
        [c _] (client (scripted [(calls-resp "a" "a" "a")] (atom [])) ran)
        agent (sa/create-agent {:chat-client c :tool-call-limits {:per-tool 1}})
        r (sa/chat agent "go")]
    (is (= :completed (:status r)))
    (is (= ["a"] @ran))
    (is (= 2 (count (filter #(= :rejected (:result %)) (:tool-calls-made r)))))
    (is (map? (:usage r)) "simple-agent 的结果也带 usage")))
