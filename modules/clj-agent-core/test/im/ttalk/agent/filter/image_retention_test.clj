(ns im.ttalk.agent.filter.image-retention-test
  "RT-04：`image-retention-filter` 只改**发送视图**，不改历史存储。"
  (:require [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.filter :as flt]
            [im.ttalk.agent.filter.image-retention :as ir]
            [im.ttalk.agent.model.content :as content]
            [im.ttalk.agent.model.message :as msg]))

(defn- img [n]
  (content/image-part (str "data:image/png;base64," n)))

(defn- round [id n]
  (msg/tool-result id "inspect_drawing"
                   [(content/text-part (str "round " n)) (img n)]))

(defn- text-parts [m]
  (mapv #(select-keys % [:type :text]) (:content m)))

(deftest retain-images-test
  (let [msgs [(round "c1" "AAAA")
              (round "c2" "BBBB")
              (round "c3" "CCCC")]
        out (ir/retain-images msgs {:keep-last 1})]
    (testing "只保留最后一张：更早的换成占位文本，文本部件不动"
      (is (= [(content/text-part "round AAAA")
              (content/text-part "[image from round 1 omitted]")]
             (text-parts (nth out 0))))
      (is (= [(content/text-part "round BBBB")
              (content/text-part "[image from round 2 omitted]")]
             (text-parts (nth out 1))))
      (is (= [(content/text-part "round CCCC") (img "CCCC")]
             (:content (nth out 2)))))

    (testing "入参不被改动（历史存储仍是原样）"
      (is (= [(content/text-part "round AAAA") (img "AAAA")]
             (:content (nth msgs 0)))))

    (testing "keep-last 覆盖全部 → 原样返回"
      (is (= msgs (ir/retain-images msgs {:keep-last 3})))
      (is (= msgs (ir/retain-images msgs {:keep-last 99}))))

    (testing "keep-last 0 → 全部占位"
      (is (every? (fn [m] (every? content/text-part? (:content m)))
                  (ir/retain-images msgs {:keep-last 0})))))

  (testing ":tools 只数匹配工具的图片；别的工具不受影响"
    (let [msgs [(msg/tool-result "x1" "other" [(content/text-part "x") (img "AAAA")])
                (round "c2" "BBBB")]
          out (ir/retain-images msgs {:keep-last 1 :tools #{"inspect_drawing"}})]
      (is (= (:content (first msgs)) (:content (first out))))
      (is (= (:content (second msgs)) (:content (second out)))
          "匹配工具只有 1 张图，keep-last 1 → 不动")))

  (testing "非 tool 消息与纯文本 tool 结果原样穿过"
    (let [msgs [(msg/user "hi")
                (msg/tool-result "c1" "plain" "文本结果")]
          out (ir/retain-images msgs {:keep-last 1})]
      (is (= msgs out)))))

(deftest image-retention-filter-test
  (let [msgs [(round "c1" "AAAA") (round "c2" "BBBB")]
        f (flt/as-filter (ir/image-retention-filter {:keep-last 1}))
        terminal (fn [req] {:messages (flt/req-messages req)})
        out ((flt/build-chain [(:chat f)] terminal) {:request {:messages msgs} :context {}})]
    (testing "filter 把改写后的消息交给下游，原消息不动"
      (is (= 2 (count (:messages out))))
      (is (content/text-part? (second (:content (first (:messages out))))))
      (is (content/image? (second (:content (first msgs))))))
    (testing "缺省 keep-last = 1"
      (let [f1 (flt/as-filter (ir/image-retention-filter))
            out1 ((flt/build-chain [(:chat f1)] terminal) {:request {:messages msgs} :context {}})]
        (is (= (:messages out) (:messages out1)))))))
