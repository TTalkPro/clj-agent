(ns im.ttalk.agent.provider.strict-wire-test
  "TS-07（designs/tool-schema-wire.md §1）：provider 感知的 strict，钉在**真正发出去的请求体**上
   （拦截 http/post）——OpenAI Chat / Responses ⇒ `:openai-strict` + `strict: true`；Anthropic ⇒ `:anthropic-strict`
   + `strict: true` + `input_examples`；不认 strict 的 provider（智谱 OpenAI 线、MiniMax Anthropic 线）原样、不带 strict。"
  (:require [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.model :as proto]
            [im.ttalk.agent.model.message :as msg]
            [im.ttalk.agent.provider.anthropic :as anthropic]
            [im.ttalk.agent.provider.deepseek :as deepseek]
            [im.ttalk.agent.provider.http.client :as http]
            [im.ttalk.agent.provider.minimax :as minimax]
            [im.ttalk.agent.provider.openai :as openai]
            [im.ttalk.agent.provider.openai-responses :as responses]
            [im.ttalk.agent.provider.zhipu :as zhipu]
            [im.ttalk.agent.tool :as tool :refer [deftool]]))

(def ^:private ok-openai
  {:status 200 :success? true
   :body {:id "c1" :model "gpt-5"
          :choices [{:message {:role "assistant" :content "好"} :finish_reason "stop"}]}})

(def ^:private ok-anthropic
  {:status 200 :success? true
   :body {:id "m1" :model "claude-opus-4-8" :role "assistant" :type "message"
          :content [{:type "text" :text "好"}] :stop_reason "end_turn"
          :usage {:input_tokens 1 :output_tokens 1}}})

(def ^:private ok-responses
  {:status 200 :success? true :body {:id "r" :output [] :status "completed"}})

(defn- sent-body
  "调一次 provider，返回 http/post 收到的请求体。"
  [ok f]
  (let [seen (atom nil)]
    (with-redefs [http/post (fn [_url & {:as opts}] (reset! seen (:body opts)) ok)]
      (try (f) (catch Exception _ nil)))
    @seen))

(deftool lookup-order
  "查订单"
  [[order-id :string "订单号"]
   [limit :int "条数" :default nil :minimum 1 :maximum 50]
   [status :string "状态" :enum ["open" "closed"] :default nil]]
  {:strict true
   :input-examples [{:order-id "A1"} {:order-id "B2" :limit 5}]
   :wire-extra {:anthropic {:cache_control {:type "ephemeral"}}
                :openai {:x_vendor_flag true}}}
  order-id)

(def ^:private plain
  {:name "plain" :description "非 strict"
   :input_schema {:type "object" :properties {:q {:type "string"}}}})

(def ^:private inline
  ;; 内联工具：框架键（:timeout / :serial / :handler 之外的 :retry …）不该上 wire
  {:name "inline" :description "内联" :timeout 5000 :serial true :retry true
   :input_schema {:type "object" :properties {:n {:type "integer" :minimum 1}} :required ["n"]}})

(def ^:private msgs [(msg/user "hi")])

(defn- by-name [tools nm] (first (filter #(= nm (or (:name %) (get-in % [:function :name]))) tools)))

;;; ============================================================
;;; OpenAI Chat Completions
;;; ============================================================

(deftest openai-chat-strict
  (let [p (openai/create-provider {:api-key "k"})
        tools [(tool/get-schema #'lookup-order) plain (assoc plain :name "opt-out" :strict false)]
        body (sent-body ok-openai #(proto/call-llm p {:model "gpt-5"} msgs tools))
        lo (:function (by-name (:tools body) "lookup-order"))]
    (testing "声明 :strict 的工具：function.strict true + :openai-strict 变换（可选改可空、enum 加 null）"
      (is (true? (:strict lo)))
      (is (false? (get-in lo [:parameters :additionalProperties])))
      (is (= ["order-id" "limit" "status"] (get-in lo [:parameters :required])))
      (is (= ["integer" "null"] (get-in lo [:parameters :properties :limit :type])))
      (is (= ["open" "closed" nil] (get-in lo [:parameters :properties :status :enum]))))
    (testing ":wire-extra {:openai …} 并进 function；input_examples 不发 OpenAI"
      (is (true? (:x_vendor_flag lo)))
      (is (not (contains? lo :input_examples)))
      (is (not (contains? lo :input-examples))))
    (testing "没声明的工具不带 strict（缺省全关）；显式 :strict false 发 strict false"
      (is (not (contains? (:function (by-name (:tools body) "plain")) :strict)))
      (is (false? (:strict (:function (by-name (:tools body) "opt-out")))))))
  (testing "provider 选项 :strict-tools true ⇒ 所有工具都 strict"
    (let [p (openai/create-provider {:api-key "k" :strict-tools true})
          body (sent-body ok-openai #(proto/call-llm p {:model "gpt-5"} msgs [plain]))
          f (:function (first (:tools body)))]
      (is (true? (:strict f)))
      (is (= ["string" "null"] (get-in f [:parameters :properties :q :type])))))
  (testing "单次调用选项 :strict-tools 同样生效"
    (let [p (openai/create-provider {:api-key "k"})
          body (sent-body ok-openai #(proto/call-llm p {:model "gpt-5" :strict-tools true} msgs [plain]))]
      (is (true? (get-in (first (:tools body)) [:function :strict])))))
  (testing "转不成 strict（open object）⇒ 该工具原样、strict false（I-6）"
    (let [open {:name "open" :strict true
                :input_schema {:type "object" :properties {:m {:type "object" :additionalProperties true}}}}
          p (openai/create-provider {:api-key "k"})
          body (sent-body ok-openai #(proto/call-llm p {:model "gpt-5"} msgs [open]))
          f (:function (first (:tools body)))]
      (is (false? (:strict f)))
      (is (= (:input_schema open) (:parameters f))))))

;;; ============================================================
;;; OpenAI Responses
;;; ============================================================

(deftest openai-responses-strict
  (let [p (responses/create-provider {:api-key "k" :model "gpt-5"})
        body (sent-body ok-responses #(proto/call-llm p {} msgs [(tool/get-schema #'lookup-order) plain]))
        lo (by-name (:tools body) "lookup-order")]
    (testing "扁平工具上带 strict true 与变换后的 parameters；wire-extra 搬到扁平工具上"
      (is (= "function" (:type lo)))
      (is (true? (:strict lo)))
      (is (= ["integer" "null"] (get-in lo [:parameters :properties :limit :type])))
      (is (true? (:x_vendor_flag lo))))
    (testing "没声明的工具不带 strict"
      (is (not (contains? (by-name (:tools body) "plain") :strict))))))

;;; ============================================================
;;; Anthropic
;;; ============================================================

(deftest anthropic-strict
  (let [p (anthropic/create-provider {:api-key "k"})
        body (sent-body ok-anthropic #(proto/call-llm p {:model "claude-opus-4-8"} msgs
                                                       [(tool/get-schema #'lookup-order) plain inline]))
        lo (by-name (:tools body) "lookup-order")]
    (testing "strict true + :anthropic-strict 变换：required 不铺满、约束挪进 description"
      (is (true? (:strict lo)))
      (is (= ["order-id"] (get-in lo [:input_schema :required])))
      (is (false? (get-in lo [:input_schema :additionalProperties])))
      (is (= "integer" (get-in lo [:input_schema :properties :limit :type])))
      (is (not (contains? (get-in lo [:input_schema :properties :limit]) :minimum)))
      (is (= "条数\n约束：{\"minimum\": 1, \"maximum\": 50}"
             (get-in lo [:input_schema :properties :limit :description]))))
    (testing "input_examples 发给 Anthropic；:wire-extra {:anthropic …} 并进工具对象"
      (is (= [{:order-id "A1"} {:order-id "B2" :limit 5}] (:input_examples lo)))
      (is (= {:type "ephemeral"} (:cache_control lo))))
    (testing "框架键不上 wire（:strict 的声明键、:input-examples、:wire-extra、:timeout / :serial / :retry）"
      (doseq [t (:tools body)]
        (is (empty? (filter #{:input-examples :wire-extra :timeout :serial :retry :handler} (keys t))) (:name t))))
    (testing "没声明的工具不带 strict、schema 原样"
      (is (not (contains? (by-name (:tools body) "plain") :strict)))
      (is (= (:input_schema inline) (:input_schema (by-name (:tools body) "inline")))))
    (testing "工具只发一份（config 与调用两路同一份 strict 选项，去重不把 strict 版挤掉）"
      (is (= 3 (count (:tools body)))))))

(deftest anthropic-per-request-limit
  (testing "每请求 strict 工具 ≤ 20：按顺序第 21 个起非 strict"
    (let [p (anthropic/create-provider {:api-key "k" :strict-tools true})
          tools (for [i (range 21)] (assoc plain :name (str "t" i)))
          body (sent-body ok-anthropic #(proto/call-llm p {:model "claude-opus-4-8"} msgs tools))]
      (is (= (concat (repeat 20 true) [nil]) (map :strict (:tools body)))))))

;;; ============================================================
;;; 不认 strict 的 provider
;;; ============================================================

(deftest providers-without-strict
  (testing "智谱（OpenAI 兼容线）：声明 :strict 的工具也不带 strict，schema 原样"
    (let [p (zhipu/create-provider {:api-key "k"})
          body (sent-body ok-openai #(proto/call-llm p {:model "glm-5"} msgs [(tool/get-schema #'lookup-order)]))
          f (:function (first (:tools body)))]
      (is (not (contains? f :strict)))
      (is (= (:input_schema (tool/get-schema #'lookup-order)) (:parameters f)))))
  (testing "MiniMax（Anthropic 兼容线）：不带 strict、不发 input_examples（拿不准的缺省不带）"
    (let [p (minimax/create-provider {:api-key "k"})
          body (sent-body ok-anthropic #(proto/call-llm p {:model "MiniMax-M3"} msgs [(tool/get-schema #'lookup-order)]))
          t (first (:tools body))]
      (is (not (contains? t :strict)))
      (is (not (contains? t :input_examples)))
      (is (= (:input_schema (tool/get-schema #'lookup-order)) (:input_schema t)))))
  (testing "宿主确认网关认 strict：:strict-dialect 覆盖预设"
    (let [p (zhipu/create-provider {:api-key "k" :strict-dialect :openai-strict})
          body (sent-body ok-openai #(proto/call-llm p {:model "glm-5"} msgs [(tool/get-schema #'lookup-order)]))]
      (is (true? (get-in (first (:tools body)) [:function :strict]))))))

;;; ============================================================
;;; DeepSeek：strict 只在 /beta 端点生效
;;; ============================================================

(defn- sent-url+body
  "调一次 provider，返回 [http/post 收到的 URL 请求体]。"
  [ok f]
  (let [seen (atom nil)]
    (with-redefs [http/post (fn [url & {:as opts}] (reset! seen [url (:body opts)]) ok)]
      (try (f) (catch Exception _ nil)))
    @seen))

(deftest deepseek-strict-goes-to-beta
  (testing "有 strict 工具：改走 /beta/chat/completions，function.strict true + :openai-strict 变换"
    (let [p (deepseek/create-provider {:api-key "k"})
          [url body] (sent-url+body ok-openai #(proto/call-llm p {:model "deepseek-chat"} msgs
                                                               [(tool/get-schema #'lookup-order) plain]))
          lo (:function (by-name (:tools body) "lookup-order"))]
      (is (= "https://api.deepseek.com/beta/chat/completions" url))
      (is (true? (:strict lo)))
      (is (= ["integer" "null"] (get-in lo [:parameters :properties :limit :type])))))
  (testing "没有 strict 工具：照旧走 /chat/completions，不带 strict"
    (let [p (deepseek/create-provider {:api-key "k"})
          [url body] (sent-url+body ok-openai #(proto/call-llm p {:model "deepseek-chat"} msgs [plain]))]
      (is (= "https://api.deepseek.com/chat/completions" url))
      (is (not (true? (get-in (first (:tools body)) [:function :strict]))))))
  (testing ":strict-tools true：所有工具 strict ⇒ /beta"
    (let [p (deepseek/create-provider {:api-key "k" :strict-tools true})
          [url _] (sent-url+body ok-openai #(proto/call-llm p {:model "deepseek-chat"} msgs [plain]))]
      (is (= "https://api.deepseek.com/beta/chat/completions" url))))
  (testing "宿主显式 :strict-dialect nil：不带 strict、不改端点"
    (let [p (deepseek/create-provider {:api-key "k" :strict-dialect nil})
          [url body] (sent-url+body ok-openai #(proto/call-llm p {:model "deepseek-chat"} msgs
                                                               [(tool/get-schema #'lookup-order)]))]
      (is (= "https://api.deepseek.com/chat/completions" url))
      (is (not (true? (get-in (first (:tools body)) [:function :strict])))))))
