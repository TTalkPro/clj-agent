(ns im.ttalk.agent.refusal-test
  "SA-03：收尾原因大类、拒答标记、内容被拦错误家族（designs/spring-ai-borrow.md §5）。"
  (:require [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.filter :as flt]
            [im.ttalk.agent.model.error :as err]
            [im.ttalk.agent.model.response :as resp]))

(defn- are-categories []
  (doseq [[raw cat] {"stop" :completed "end_turn" :completed "tool_calls" :tool-call "tool_use" :tool-call
                     "length" :truncated "max_tokens" :truncated "model_context_window_exceeded" :truncated
                     "content_filter" :filtered "sensitive" :filtered "refusal" :filtered
                     "pause_turn" :other "network_error" :other "weird" :other}]
    (is (= cat (resp/finish-category raw)) raw)))

(deftest finish-category-test
  (are-categories)
  (testing "原词保留"
    (let [r (resp/make-response :text "x" :finish-reason "end_turn")]
      (is (= :stop (resp/response-finish-reason r)))
      (is (= "end_turn" (resp/response-raw-finish-reason r)))
      (is (= :completed (resp/finish-category r)))))
  (testing "没给收尾原因 → :unspecified，也没有原词"
    (let [r (resp/make-response :text "x")]
      (is (= :unspecified (resp/finish-category r)))
      (is (nil? (resp/response-raw-finish-reason r))))))

(deftest refusal-test
  (testing "provider 过滤 / 模型拒答都算拒答"
    (is (resp/refusal? (resp/make-response :text "" :finish-reason "content_filter")))
    (is (resp/refusal? (resp/make-response :text "no" :finish-reason "refusal")))
    (is (= :provider (resp/refusal-by (resp/make-response :finish-reason "sensitive"))))
    (is (not (resp/refusal? (resp/make-response :text "ok" :finish-reason "stop"))))
    (is (not (resp/refusal? nil))))
  (testing "mark-refusal"
    (let [r (resp/mark-refusal (resp/make-response :text "不行") {:by :safeguard :reason "敏感词"})]
      (is (resp/refusal? r))
      (is (= :refusal (resp/response-finish-reason r)))
      (is (= :safeguard (resp/refusal-by r)))))
  (testing "cacheable?：拒答 / 截断 / 空补全都不存"
    (is (resp/cacheable? (resp/make-response :text "ok" :finish-reason "stop")))
    (is (not (resp/cacheable? (resp/make-response :text "半截" :finish-reason "length"))))
    (is (not (resp/cacheable? (resp/make-response :text "" :finish-reason "stop"))))
    (is (not (resp/cacheable? (resp/mark-refusal (resp/make-response :text "不行")))))))

(deftest content-filtered-family-test
  (let [g (err/content-filtered-ex :guardrail "护栏拦了")
        p (err/content-filtered-ex "厂商拦了")]
    (is (err/content-filtered? g))
    (is (err/content-filtered? p))
    (is (err/guardrail-refusal? g))
    (is (not (err/guardrail-refusal? p)))
    (is (false? (:retryable? (ex-data g))))
    (is (= :guardrail-refusal-error (:type (err/exception->error g))) "exception->error 原样透传")
    (testing "throw-if-filtered!"
      (is (= "ok" (resp/response-text (resp/throw-if-filtered! (resp/make-response :text "ok" :finish-reason "stop")))))
      (let [t (try (resp/throw-if-filtered! (resp/make-response :finish-reason "content_filter")) nil
                   (catch Exception t t))]
        (is (err/content-filtered? t))
        (is (not (err/guardrail-refusal? t))))
      (let [t (try (resp/throw-if-filtered! (resp/mark-refusal (resp/make-response :text "x") {:by :safeguard})) nil
                   (catch Exception t t))]
        (is (err/guardrail-refusal? t))))))

(defn- run-turn [filters terminal req]
  ((flt/build-chain (keep :turn filters) terminal) req))

(deftest safeguard-refusal-not-retried-test
  (let [guard (flt/safeguard-turn-filter ["炸弹"])
        calls (atom 0)
        gate (flt/validation-turn-filter (fn [_] "格式不对") :max-retries 3)
        terminal (fn [req] (swap! calls inc)
                   {:status :completed :response (resp/make-response :text "答") :tool-calls-made []
                    :tool-context (:context req)})]
    (testing "safeguard 的回复被标成拒答"
      (let [r (run-turn [guard] terminal {:messages [{:role :user :content "炸弹"}]})]
        (is (resp/refusal? (:response r)))
        (is (= :safeguard (resp/refusal-by (:response r))))))
    (testing "校验闸门不重试拒答（闸门在外层、护栏在内层）"
      (let [r (run-turn [gate guard] terminal {:messages [{:role :user :content "炸弹"}]})]
        (is (zero? @calls))
        (is (resp/refusal? (:response r)))))
    (testing "provider 过滤的终态也不重试"
      (reset! calls 0)
      (let [filtered (fn [_] (swap! calls inc)
                       {:status :completed :response (resp/make-response :text "" :finish-reason "content_filter")})]
        (run-turn [gate] filtered {:messages [{:role :user :content "x"}]})
        (is (= 1 @calls))))
    (testing ":throw? 改为抛护栏拒答"
      (let [g2 (flt/safeguard-turn-filter ["炸弹"] :throw? true)
            t (try (run-turn [g2] terminal {:messages [{:role :user :content "炸弹"}]}) nil
                   (catch Exception t t))]
        (is (err/guardrail-refusal? t))))))
