(ns im.ttalk.agent.tool-wire-test
  "TS-05～TS-08（designs/tool-schema-wire.md）：strict 计划与降级（I-6）、可选参数给 null 视同没给、
   Anthropic strict 删掉的约束运行时照样校验、wire 声明（:strict / :input-examples / :wire-extra）、工具名。"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.chat-client :as cc]
            [im.ttalk.agent.context :as ctx]
            [im.ttalk.agent.tool :as tool :refer [deftool]]
            [im.ttalk.agent.tool-dialect :as d]
            [im.ttalk.agent.tool-registry :as registry]))

(defn- client [tools]
  (cc/build-chat-client {:chat-model {:chat-fn (fn [_ _] {:text "x"})} :tools tools}))

(defn- call [c nm args]
  (cc/invoke-tool c nm args (ctx/create)))

(defn- root-message
  "宏展开期的异常会被编译器包一层：取最里层的消息。"
  [^Throwable t]
  (loop [t t] (if-let [c (.getCause t)] (recur c) (ex-message t))))

;;; ============================================================
;;; plan-strict：每工具是否 strict + 降级（I-6）
;;; ============================================================

(def ^:private simple
  {:name "s" :description "d"
   :input_schema {:type "object" :properties {:q {:type "string"}} :required ["q"]}})

(deftest plan-strict-decision
  (testing "缺省全关（行为不变）"
    (let [[e] (d/plan-strict [simple] {:dialect :openai-strict})]
      (is (false? (:strict? e)))
      (is (= (:input_schema simple) (:schema e)))
      (is (nil? (:opt-out? e)))))
  (testing "工具 :strict true ⇒ 按方言变换"
    (let [[e] (d/plan-strict [(assoc simple :strict true)] {:dialect :openai-strict})]
      (is (true? (:strict? e)))
      (is (false? (get-in e [:schema :additionalProperties])))))
  (testing "宿主 :strict-tools true 对所有工具开；工具上显式 :strict false 优先（并标 :opt-out?）"
    (let [[a b] (d/plan-strict [simple (assoc simple :name "t" :strict false)]
                               {:dialect :anthropic-strict :strict-tools true})]
      (is (true? (:strict? a)))
      (is (false? (:strict? b)))
      (is (true? (:opt-out? b)))))
  (testing "provider 不认 strict（dialect nil）⇒ 一律不 strict、不标 opt-out"
    (let [[e] (d/plan-strict [(assoc simple :strict true)] {:dialect nil :strict-tools true})]
      (is (false? (:strict? e)))
      (is (nil? (:opt-out? e)))
      (is (nil? (:warning e)))))
  (testing "带 :type 的 wire 工具原样标出"
    (is (:wire? (first (d/plan-strict [{:type "web_search_20250305" :name "web_search"}]
                                      {:dialect :anthropic-strict :strict-tools true}))))))

(deftest plan-strict-downgrade
  (testing "变换失败（open object）⇒ 该工具非 strict 原样发 + warning，别的工具不受影响"
    (let [open {:name "open" :strict true
                :parameters {:type "object" :properties {:m {:type "object" :additionalProperties {}}}}}
          [a b] (d/plan-strict [open (assoc simple :strict true)] {:dialect :openai-strict})]
      (is (false? (:strict? a)))
      (is (true? (:opt-out? a)))
      (is (= (:parameters open) (:schema a)) "原 schema，不改语义")
      (is (str/includes? (:warning a) "open"))
      (is (str/includes? (:warning a) "open object"))
      (is (true? (:strict? b)))))
  (testing "Anthropic 每请求 strict 工具 ≤ 20：第 21 个起降级"
    (let [tools (for [i (range 22)] (assoc simple :name (str "t" i)))
          plan (d/plan-strict tools {:dialect :anthropic-strict :strict-tools true})]
      (is (= (concat (repeat 20 true) [false false]) (map :strict? plan)))
      (is (str/includes? (:warning (last plan)) "20"))))
  (testing "Anthropic 可选参数合计 ≤ 24：按顺序累计，放不下的那个降级、后面放得下的照样 strict"
    (let [opt-tool (fn [nm n] {:name nm :parameters {:type "object"
                                                     :properties (into {} (for [i (range n)] [(keyword (str "p" i)) {:type "string"}]))}})
          plan (d/plan-strict [(opt-tool "a" 20) (opt-tool "b" 5) (opt-tool "c" 4)]
                              {:dialect :anthropic-strict :strict-tools true})]
      (is (= [true false true] (map :strict? plan)))
      (is (str/includes? (:warning (second plan)) "可选参数"))))
  (testing "Anthropic 联合类型合计 ≤ 16"
    (let [u {:name "u" :parameters {:type "object"
                                    :properties (into {} (for [i (range 17)] [(keyword (str "p" i)) {:type ["string" "integer"]}]))
                                    :required (mapv #(str "p" %) (range 17))}}
          [e] (d/plan-strict [u] {:dialect :anthropic-strict :strict-tools true})]
      (is (false? (:strict? e)))
      (is (str/includes? (:warning e) "联合类型"))))
  (testing "OpenAI 单个 schema 对象嵌套 > 10 层 ⇒ 降级"
    (let [deep (reduce (fn [inner _] {:type "object" :properties {:x inner} :required ["x"]})
                       {:type "string"} (range 11))
          [e] (d/plan-strict [{:name "deep" :strict true :parameters deep}] {:dialect :openai-strict})]
      (is (false? (:strict? e)))
      (is (str/includes? (:warning e) "嵌套"))))
  (testing "OpenAI 枚举值合计 > 1000 ⇒ 降级"
    (let [[e] (d/plan-strict [{:name "en" :strict true
                               :parameters {:type "object" :properties {:e {:type "string" :enum (mapv str (range 1001))}}
                                            :required ["e"]}}]
                             {:dialect :openai-strict})]
      (is (false? (:strict? e)))
      (is (str/includes? (:warning e) "枚举"))))
  (testing "Anthropic：:strict-tools 碰上带 allowed_callers 的工具 ⇒ 该工具降级"
    (let [[e] (d/plan-strict [(assoc simple :wire-extra {:anthropic {:allowed_callers ["code_execution_20250825"]}})]
                             {:dialect :anthropic-strict :strict-tools true})]
      (is (false? (:strict? e)))
      (is (str/includes? (:warning e) "allowed_callers")))))

(deftest schema-stats-counts
  (is (= {:depth 2 :properties 3 :enum-values 2 :chars (+ 1 1 1 1 1) :optional 2 :unions 1}
         (d/schema-stats {:type "object"
                          :properties {:a {:type "string" :enum ["x" "y"]}
                                       :b {:type "object" :properties {:c {:type ["string" "null"]}}}}
                          :required ["a"]}))))

;;; ============================================================
;;; 运行时：可选参数给 null ≙ 没给（任意层）；删掉的约束照样校验
;;; ============================================================

(deftool strict-search
  "搜"
  [[q :string "关键词"]
   [limit :int "条数" :default nil :minimum 1]
   [mode :string "模式" :enum ["fast" "slow"] :default "fast"]
   [opts :object "选项" :default nil
    :properties {:lang {:type "string" :enum ["zh" "en"]}
                 :depth {:type "integer"}}]]
  {:strict true}
  (pr-str {:q q :limit limit :mode mode :opts opts}))

(deftool plain-tool
  "没有 wire 声明"
  [[a :string "a"]]
  a)

(deftest optional-null-is-absent-at-runtime
  (testing "deftool：顶层与嵌套（含 enum）的可选参数给 null 照常执行，工具体看不到这些 null"
    (let [seen (atom nil)
          c (client [{:name "probe" :strict true
                      :parameters {:type "object"
                                   :properties {:q {:type "string"}
                                                :mode {:type "string" :enum ["a" "b"]}
                                                :o {:type "object"
                                                    :properties {:lang {:type "string" :enum ["zh"]}
                                                                 :n {:type "integer"}}
                                                    :required ["lang"]}
                                                :xs {:type "array"
                                                     :items {:type "object" :properties {:k {:type "string"}}}}}
                                   :required ["q"]}
                      :handler (fn [args _] (reset! seen args) "ok")}
                     #'strict-search])
          r (call c :strict-search {:q "x" :limit nil :mode nil :opts {:lang nil :depth nil}})]
      (is (nil? (:error r)) (pr-str r))
      (is (str/includes? (:value r) ":mode \"fast\"") "null 取默认值")
      (is (str/includes? (:value r) ":opts {}") "嵌套可选 null 去掉")
      (testing "内联 / MCP 工具：handler（以及它后面的 server）收不到可选属性上的 null"
        (let [r2 (call c :probe {:q "x" :mode nil :o {:lang "zh" :n nil} :xs [{:k nil}]})]
          (is (nil? (:error r2)) (pr-str r2))
          (is (= {:q "x" :o {:lang "zh"} :xs [{}]} @seen))))
      (testing "必需属性给 null 仍然报错（不是「没给」就放过）"
        (let [r3 (call c :probe {:q "x" :o {:lang nil}})]
          (is (= :semantic (get-in r3 [:error :class])))
          (is (str/includes? (:value r3) "o.lang")))))))

(deftest anthropic-strict-dropped-constraints-still-validated
  (testing ":anthropic-strict 把 minimum 挪进 description，运行时仍按原 schema 拒"
    (let [schema {:type "object" :properties {:n {:type "integer" :minimum 1}} :required ["n"]}
          wire (d/transform schema :anthropic-strict)
          c (client [{:name "count" :strict true :input_schema schema :handler (fn [_ _] "ok")}])]
      (is (not (contains? (get-in wire [:properties :n]) :minimum)))
      (is (= :semantic (get-in (call c :count {:n 0}) [:error :class])))
      (is (= "ok" (:value (call c :count {:n 2})))))
    (testing "deftool 同理（Malli 按声明校验）"
      (let [r (call (client [#'strict-search]) :strict-search {:q "x" :limit 0})]
        (is (str/includes? (str (:value r)) "limit"))
        (is (some? (:error r)))))))

(deftest var-tool-validation-error-carries-problems
  (testing "经 chat-client 调用 deftool 失败：:error 里带 :problems（TS-11）"
    (let [r (call (client [#'strict-search]) :strict-search {:q "x" :limit 0})]
      (is (= [{:path [:limit] :in-str "limit" :type :im.ttalk.agent.tool/constraint :value 0 :message "应 ≥ 1"}]
             (get-in r [:error :problems]))))))

;;; ============================================================
;;; wire 声明：:strict / :input-examples / :wire-extra
;;; ============================================================

(deftool with-examples
  "带例子"
  [[city :string "城市"]
   [days :int "天数" :default 1 :minimum 1]]
  {:strict true
   :input-examples [{:city "北京"} {:city "上海" :days "3"}]
   :wire-extra {:anthropic {:cache_control {:type "ephemeral"}} :openai {:x_flag true}}}
  (str city days))

(deftest wire-attrs-on-deftool-schema
  (let [s (tool/get-schema #'with-examples)]
    (is (true? (:strict s)))
    (is (= [{:city "北京"} {:city "上海" :days "3"}] (:input-examples s)))
    (is (= {:type "ephemeral"} (get-in s [:wire-extra :anthropic :cache_control]))))
  (testing "没声明就不出现（schema 形状与旧版一致）"
    (is (= #{:name :description :input_schema} (set (keys (tool/get-schema #'plain-tool))))))
  (testing "例子不合参数 schema ⇒ 加载期抛"
    (let [t (try (eval '(im.ttalk.agent.tool/deftool bad-example "x" [[n :int "n" :minimum 1]]
                          {:input-examples [{:n 0}]} n))
                 nil
                 (catch Throwable t t))]
      (is (some? t))
      (is (str/includes? (root-message t) "input-examples"))
      (is (str/includes? (root-message t) "n"))))
  (testing ":strict 不是布尔 / :wire-extra 形状不对 / strict + allowed_callers ⇒ 抛"
    (doseq [attrs [{:strict "yes"}
                   {:wire-extra {:gemini {}}}
                   {:strict true :wire-extra {:anthropic {:allowed_callers ["code_execution_20250825"]}}}]]
      (is (thrown? clojure.lang.ExceptionInfo (tool/check-wire-attrs! "t" attrs (constantly nil)))
          (pr-str attrs)))))

(deftest wire-attrs-on-inline-tools
  (testing "内联工具的例子按外来 schema 的桥校验，不合 ⇒ build-chat-client 抛"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"input-examples"
                          (client [{:name "inl" :handler (fn [_ _] "")
                                    :parameters {:type "object" :properties {:n {:type "integer"}} :required ["n"]}
                                    :input-examples [{:n "x"}]}])))
    (is (some? (client [{:name "inl" :handler (fn [_ _] "")
                         :parameters {:type "object" :properties {:n {:type "integer"}} :required ["n"]}
                         :input-examples [{:n 1}]}])))))

;;; ============================================================
;;; TS-08：工具名
;;; ============================================================

(deftest name-rules
  (testing "valid-name?：^[a-zA-Z0-9_-]{1,64}$"
    (is (tool/valid-name? "get_weather"))
    (is (tool/valid-name? :get-weather))
    (is (tool/valid-name? (apply str (repeat 64 "a"))))
    (is (not (tool/valid-name? (apply str (repeat 65 "a")))))
    (is (not (tool/valid-name? "")))
    (is (not (tool/valid-name? "a.b")))
    (is (not (tool/valid-name? "valid?")))
    (is (not (tool/valid-name? "名字"))))
  (testing "sanitize-name：非法字符换 _；超 64 截断 + 6 位哈希；空名 ⇒ tool；合法原样"
    (is (= "a_b_c" (tool/sanitize-name "a.b/c")))
    (is (= "get_weather" (tool/sanitize-name "get_weather")))
    (is (= "tool" (tool/sanitize-name "")))
    (let [long-name (apply str "srv." (repeat 80 "x"))
          s (tool/sanitize-name long-name)]
      (is (= 64 (count s)))
      (is (tool/valid-name? s))
      (is (re-matches #".*_[0-9a-f]{6}" s))
      (is (not= s (tool/sanitize-name (str long-name "y"))) "哈希按原名算：前 57 个字符相同也不撞")))
  (testing "deftool 非法名：宏展开期即抛，给建议名"
    (let [t (try (eval '(im.ttalk.agent.tool/deftool valid? "x" [] true)) nil (catch Throwable t t))]
      (is (some? t))
      (is (str/includes? (root-message t) "\"valid\"") (root-message t)))))

(deftest registration-name-checks
  (testing "手写内联工具非法名 ⇒ build-chat-client 抛（带建议名），不自动改名"
    (let [e (try (client [{:name "my.tool" :handler (fn [_ _] "")}]) nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= :invalid-tool-name (:reason (ex-data e))))
      (is (= "my_tool" (:suggested (ex-data e))))))
  (testing "外来工具（带 :original-name）清洗后撞名 ⇒ 后来者加哈希改名，调用仍走各自的 handler"
    (let [mk (fn [orig] {:name (tool/sanitize-name orig) :original-name orig
                         :parameters {:type "object" :properties {}}
                         :handler (fn [_ _] (str "called " orig))})
          c (client [(mk "a.b") (mk "a/b")])
          names (mapv :name (registry/tool-schemas c))]
      (is (= "a_b" (first names)))
      (is (not= "a_b" (second names)))
      (is (every? tool/valid-name? names))
      (is (= "called a.b" (:value (call c "a_b" {}))))
      (is (= "called a/b" (:value (call c (second names) {}))))
      (is (= "a/b" (:original-name (second (registry/tool-schemas c)))))
      (is (= (second names) (:wire-name (second (registry/tool-schemas c)))))))
  (testing "外来工具与自己的工具撞名 ⇒ 自己的保名、外来的让"
    (let [c (client [{:name "search" :original-name "srv.search"
                      :parameters {:type "object"} :handler (fn [_ _] "ext")}
                     {:name "search" :parameters {:type "object"} :handler (fn [_ _] "own")}])
          names (mapv :name (registry/tool-schemas c))]
      (is (= "own" (:value (call c "search" {}))))
      (is (= "ext" (:value (call c (first names) {}))))))
  (testing "自己的工具之间重名照旧抛"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"工具名重复"
                          (client [{:name "x" :handler (fn [_ _] "")} {:name "x" :handler (fn [_ _] "")}])))))
