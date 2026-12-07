(ns im.ttalk.agent.tool-availability-test
  "SA-08：`flt/tool-availability-filter`——暂时不可用的工具这一轮不给模型看。"
  (:require [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.chat-client :as chat-client]
            [im.ttalk.agent.filter :as flt]
            [im.ttalk.agent.model.response :as resp]))

(deftest tool-availability-filter-test
  (let [seen (atom nil)
        down (atom #{"b"})
        k (chat-client/build-chat-client
           {:chat-model {:chat-fn (fn [_ opts] (reset! seen opts) (resp/make-response :text "ok"))}
            :filters [(flt/tool-availability-filter #(not (contains? @down %)))]})]
    (chat-client/invoke-chat k [{:role :user :content "hi"}] {:tools [{:name "a"} {:name "b"}]})
    (is (= [{:name "a"}] (:tools @seen)))
    (testing "恢复后重新出现"
      (reset! down #{})
      (chat-client/invoke-chat k [{:role :user :content "hi"}] {:tools [{:name "a"} {:name "b"}]})
      (is (= 2 (count (:tools @seen))))))
  (testing "谓词抛异常 → 按可用处理"
    (let [seen (atom nil)
          k (chat-client/build-chat-client
             {:chat-model {:chat-fn (fn [_ opts] (reset! seen opts) (resp/make-response :text "ok"))}
              :filters [(flt/tool-availability-filter (fn [_] (throw (ex-info "x" {}))))]})]
      (chat-client/invoke-chat k [{:role :user :content "hi"}] {:tools [{:name "a"}]})
      (is (= [{:name "a"}] (:tools @seen))))))
