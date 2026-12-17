(ns im.ttalk.agent.model.message-test
  "中立消息构造的单测——重点是 `tool-result` 的 content 形态（RT-01）。"
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.model.content :as content]
            [im.ttalk.agent.model.message :as msg]))

(deftest tool-result-content-test
  (testing "字符串照旧"
    (is (= {:role :tool :tool-call-id "c1" :name "f" :content "ok"}
           (msg/tool-result "c1" "f" "ok"))))

  (testing "普通数据仍 pr-str——工具正常返回 JSON 数组不会被误当成部件"
    (is (= "{:a 1}" (:content (msg/tool-result "c1" "f" {:a 1}))))
    (is (= "[1 2]" (:content (msg/tool-result "c1" "f" [1 2])))))

  (testing "中立部件向量原样保存（前端工具结果带图）"
    (let [parts [(content/text-part "### Findings")
                 (content/image-part "data:image/png;base64,QUJD")]
          m (msg/tool-result "c1" "inspect_drawing" parts)]
      (is (= parts (:content m)))
      (is (content/parts? (msg/content m)))
      (is (nil? (:writes m)))))

  (testing "EDN 往返：部件（含 base64）逐字不变"
    (let [parts [(content/text-part "### Findings")
                 (content/image-part "data:image/png;base64,QUJD")]
          m (msg/tool-result "c1" "inspect_drawing" parts {:round 2})
          back (edn/read-string (pr-str m))]
      (is (= m back))
      (is (= parts (:content back))))))

(deftest tool-result-keyword-name-test
  (is (= "f" (:name (msg/tool-result "c1" :f "ok")))))
