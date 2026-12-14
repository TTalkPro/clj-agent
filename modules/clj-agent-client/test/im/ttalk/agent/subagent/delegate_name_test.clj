(ns im.ttalk.agent.subagent.delegate-name-test
  "delegate / fan-out 工具名是宿主动态给的（外来）：发给模型前清洗，原名记在 :original-name（TS-08）。"
  (:require [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.chat-client :as cc]
            [im.ttalk.agent.subagent.delegate :as dl]
            [im.ttalk.agent.tool-registry :as registry]))

(deftest delegate-tool-name-sanitized-test
  (testing "非法名清洗；合法名原样"
    (let [t (dl/delegate-tool {:name "research.v2" :subagent-fn (fn [_ _] {})})]
      (is (= "research_v2" (:name t)))
      (is (= "research.v2" (:original-name t))))
    (is (= "fan" (:name (dl/fanout-tool {:name "fan" :subagent-fn (fn [_ _] {})})))))
  (testing "两个委派工具清洗后撞名 ⇒ 装配期加哈希改名，不再整体报「工具名重复」"
    (let [c (cc/build-chat-client {:chat-model {:chat-fn (fn [_ _] {:text ""})}
                                   :tools [(dl/delegate-tool {:name "a.b" :subagent-fn (fn [_ _] {})})
                                           (dl/delegate-tool {:name "a/b" :subagent-fn (fn [_ _] {})})]})
          names (mapv :name (registry/tool-schemas c))]
      (is (= 2 (count (distinct names))))
      (is (= "a_b" (first names))))))
