(ns im.ttalk.agent.a2a.tools-test
  "远端 A2A agent ⇒ 内联工具：工具名是外来的，发给模型前清洗（TS-08）。"
  (:require [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.a2a.tools :as a2a-tools]
            [im.ttalk.agent.tool :as tool]))

(deftest remote-agent-tool-name-test
  (testing "缺省名取自名片：ask_<小写、非法字符换 _>"
    (let [t (a2a-tools/remote-agent-tool {:card {"name" "Travel Agent v2"}} {})]
      (is (= "ask_travel_agent_v2" (:name t)))
      (is (tool/valid-name? (:name t)))))
  (testing "宿主给的名字不合规 ⇒ 清洗，:original-name 记原名"
    (let [t (a2a-tools/remote-agent-tool {:card {}} {:name "ask.remote/agent"})]
      (is (= "ask_remote_agent" (:name t) (:wire-name t)))
      (is (= "ask.remote/agent" (:original-name t)))))
  (testing "名片名很长 ⇒ 截到 64 + 哈希"
    (let [t (a2a-tools/remote-agent-tool {:card {"name" (apply str (repeat 90 "a"))}} {})]
      (is (= 64 (count (:name t))))
      (is (tool/valid-name? (:name t))))))
