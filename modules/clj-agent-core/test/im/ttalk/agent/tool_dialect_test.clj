(ns im.ttalk.agent.tool-dialect-test
  "wire 方言层（TS-03）：`:default` / `:openai-strict` / `:gemini` + 加固清单"
  (:require [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.tool-dialect :as d]))

(defmacro ^:private are-thrown
  "`(d/transform schema :anthropic-strict)` 抛 ex-info，消息匹配 re。"
  [re schema]
  `(is (~'thrown-with-msg? clojure.lang.ExceptionInfo ~re (d/transform ~schema :anthropic-strict))))

(def schema
  {:type "object"
   :properties
   {:city {:type "string"}
    :opts {:type "object"
           :properties
           {:tags {:type "array"
                   :items {:type "object"
                           :properties {:name {:type "string"}}}}}}}
   :required ["city"]})

(deftest default-profile-is-identity
  (is (identical? schema (d/transform schema :default)))
  (is (= schema (d/transform schema))))

(def expected-strict
  ;; TS-05：原来可选的属性（opts / tags / name）改可空——required 铺满，但类型并上 "null"
  {:type "object"
   :properties
   {:city {:type "string"}
    :opts {:type ["object" "null"]
           :properties
           {:tags {:type ["array" "null"]
                   :items {:type "object"
                           :properties {:name {:type ["string" "null"]}}
                           :additionalProperties false
                           :required ["name"]}}}
           :additionalProperties false
           :required ["tags"]}}
   :required ["city" "opts"]
   :additionalProperties false})

(deftest openai-strict-profile
  (testing "additionalProperties:false 铺满 + required = 全部键（保属性声明序）"
    (is (= expected-strict (d/transform schema :openai-strict))))
  (testing "字符串键（MCP 形状）照样能转，键形保持字符串"
    (is (= {"type" "object"
            "properties" {"a" {"type" ["string" "null"]}}
            "additionalProperties" false
            "required" ["a"]}
           (d/transform {"type" "object" "properties" {"a" {"type" "string"}}}
                        :openai-strict))))
  (testing "oneOf → anyOf"
    (is (= {:type "object"
            :properties {:x {:anyOf [{:type "string"} {:type "integer"} {:type "null"}]}}
            :required ["x"]
            :additionalProperties false}
           (d/transform {:type "object"
                         :properties {:x {:oneOf [{:type "string"} {:type "integer"}]}}}
                        :openai-strict))))
  (testing "allOf 就地合并（required 取并集）"
    (is (= {:type "object"
            :properties {:a {:type "string"} :b {:type "integer"}}
            :required ["a" "b"]
            :additionalProperties false}
           (d/transform {:type "object"
                         :allOf [{:properties {:a {:type "string"}} :required ["a"]}
                                 {:properties {:b {:type "integer"}} :required ["b"]}]}
                        :openai-strict))))
  (testing "$ref unravel（本地 $defs）"
    (is (= {:type "object"
            :properties {:a {:type "string"}}
            :required ["a"]
            :additionalProperties false}
           (d/transform {:type "object"
                         :properties {:a {:$ref "#/$defs/x"}}
                         :required ["a"]
                         :$defs {:x {:type "string"}}}
                        :openai-strict))))
  (testing "作者 schema 里的 description 不退化"
    (is (= "城市" (get-in (d/transform (assoc-in schema [:properties :city :description]
                                                "城市")
                                   :openai-strict)
                          [:properties :city :description])))))

(deftest openai-strict-hardening
  (testing "open object（additionalProperties 显式非 false）→ 报错，不静默改语义"
    (doseq [open [{:type "object" :properties {:a {:type "string"}}
                   :additionalProperties {}}
                  {:type "object" :properties {:a {:type "string"}}
                   :additionalProperties true}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"open object"
                            (d/transform open :openai-strict)))))
    (testing "`{}` 必须按 open 处理——falsy 判断会静默留下非 strict schema"
      (is (thrown? clojure.lang.ExceptionInfo
                   (d/transform {:type "object"
                                 :properties {:a {:type "string"}}
                                 :additionalProperties {}}
                                :openai-strict)))))
  (testing "递归 $ref → 报错"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"递归 \$ref"
                          (d/transform {:type "object"
                                        :properties {:a {:$ref "#/$defs/x"}}
                                        :$defs {:x {:type "object"
                                                    :properties {:child {:$ref "#/$defs/x"}}}}}
                                       :openai-strict))))
  (testing "外部 $ref → 报错（不猜、不联网解析）"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"外部 \$ref"
                          (d/transform {:type "object"
                                        :properties {:a {:$ref "other.json#/x"}}}
                                       :openai-strict))))
  (testing "根不是对象 / 根是 anyOf → 报错"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"根必须是对象"
                          (d/transform {:anyOf [{:type "object"}]} :openai-strict)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"根必须是对象"
                          (d/transform {:type ["object" "null"]
                                        :properties {:a {:type "string"}}}
                                       :openai-strict))))
  (testing "超节点预算 / 超深度 → 报错（防第三方 DoS）"
    (with-redefs [d/max-nodes 5]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"节点数超过预算"
                            (d/transform schema :openai-strict))))
    (with-redefs [d/max-depth 2]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"嵌套深度超过上限"
                            (d/transform schema :openai-strict)))))
  (testing "未知 profile → 报错"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"未知 wire 方言"
                          (d/transform schema :nope))))

(deftest gemini-profile
  (testing "type 大写；[x \"null\"] → nullable: true"
    (is (= {:type "OBJECT"
            :properties {:a {:type "STRING" :nullable true}
                         :b {:type "INTEGER"}}
            :required ["a"]}
           (d/transform {:type "object"
                         :properties {:a {:type ["string" "null"]}
                                      :b {:type "integer"}}
                         :required ["a"]}
                        :gemini))))
  (testing "嵌套对象 / 数组条目照样大写"
    (is (= {:type "OBJECT"
            :properties {:items {:type "ARRAY"
                                 :items {:type "OBJECT"
                                         :properties {:n {:type "NUMBER"}}}}}}
           (d/transform {:type "object"
                         :properties {:items {:type "array"
                                              :items {:type "object"
                                                      :properties {:n {:type "number"}}}}}}
                        :gemini))))
  (testing "gemini 不铺 additionalProperties:false（不做 strict 语义）"
    (is (nil? (get-in (d/transform schema :gemini)
                      [:properties :opts :additionalProperties])))))

;;; ============================================================
;;; TS-05：:openai-strict 补全（可选改可空 + 不支持的关键字进 description）
;;; ============================================================

(defn- props-of [s] (get-in s [:properties]))

(deftest openai-strict-optional-becomes-nullable
  (let [out (d/transform {:type "object"
                          :properties {:q {:type "string"}
                                       :limit {:type "integer"}
                                       :mode {:type "string" :enum ["fast" "slow"]}
                                       :kind {:const "x"}
                                       :typed-const {:type "string" :const "y"}
                                       :either {:anyOf [{:type "string"} {:type "integer"}]}
                                       :already {:anyOf [{:type "string"} {:type "null"}]}
                                       :union {:type ["string" "integer"]}
                                       :anything {:description "任意"}}
                          :required ["q"]}
                         :openai-strict)
        p (props-of out)]
    (testing "required 铺满全部属性（9 个键的 map 字面量是 hash map，这里只比集合）"
      (is (= #{"q" "limit" "mode" "kind" "typed-const" "either" "already" "union" "anything"} (set (:required out))))
      (is (= "q" (first (:required out))) "原来的 required 在前"))
    (testing "必需属性不动"
      (is (= {:type "string"} (:q p))))
    (testing "type 并上 null"
      (is (= ["integer" "null"] (get-in p [:limit :type])))
      (is (= ["string" "integer" "null"] (get-in p [:union :type]))))
    (testing "enum 加 null（JSON null）"
      (is (= ["string" "null"] (get-in p [:mode :type])))
      (is (= ["fast" "slow" nil] (get-in p [:mode :enum]))))
    (testing "const → anyOf [{const} {type null}]（带 type 的 const 把 type 一起放进分支）"
      (is (= {:anyOf [{:const "x"} {:type "null"}]} (:kind p)))
      (is (= {:anyOf [{:const "y" :type "string"} {:type "null"}]} (:typed-const p))))
    (testing "只有 anyOf 的加 {type null} 分支；已有 null 分支的不重复加"
      (is (= [{:type "string"} {:type "integer"} {:type "null"}] (get-in p [:either :anyOf])))
      (is (= [{:type "string"} {:type "null"}] (get-in p [:already :anyOf]))))
    (testing "没有 type 的原样"
      (is (= {:description "任意"} (:anything p))))))

(deftest openai-strict-unsupported-keywords-into-description
  (let [out (d/transform {:type "object"
                          :properties {:a {:type "string" :format "regex" :description "原说明"}
                                       :b {:type "string" :format "date-time"}
                                       :c {:type "object"
                                           :properties {:x {:type "string"}}
                                           :required ["x"]
                                           :patternProperties {"^z" {:type "string"}}
                                           :dependentRequired {:x ["y"]}}
                                       :d {:type "integer" :not {:const 3}}
                                       :e {:type "string" :if {:minLength 3} :then {:pattern "^a"} :else {:const ""}}}
                          :required ["a" "b" "c" "d" "e"]
                          :unevaluatedProperties false}
                         :openai-strict)
        p (props-of out)]
    (testing "允许表外的 format 删掉，原 description 后加一行「约束：{…}」"
      (is (not (contains? (:a p) :format)))
      (is (= "原说明\n约束：{\"format\": \"regex\"}" (get-in p [:a :description]))))
    (testing "允许表内的 format 留着"
      (is (= "date-time" (get-in p [:b :format])))
      (is (nil? (get-in p [:b :description]))))
    (testing "patternProperties / dependentRequired 删掉、进 description（无原 description 则只有这一行）"
      (is (not (contains? (:c p) :patternProperties)))
      (is (not (contains? (:c p) :dependentRequired)))
      (is (= "约束：{\"patternProperties\": {\"^z\": {\"type\": \"string\"}}, \"dependentRequired\": {\"x\": [\"y\"]}}"
             (get-in p [:c :description]))))
    (testing "not / if / then / else / unevaluated* 进 description"
      (is (= "约束：{\"not\": {\"const\": 3}}" (get-in p [:d :description])))
      (is (= "约束：{\"if\": {\"minLength\": 3}, \"then\": {\"pattern\": \"^a\"}, \"else\": {\"const\": \"\"}}"
             (get-in p [:e :description])))
      (is (= "约束：{\"unevaluatedProperties\": false}" (:description out))))))

(deftest strict-walk-is-schema-aware
  (testing "名叫 type / properties / $ref / enum 的参数不被当成关键字（旧实现对 `type` 参数抛 ClassCastException）"
    (let [in {:type "object"
              :properties {:type {:type "string" :enum ["a" "b"]}
                           :properties {:type "object" :properties {:k {:type "string"}}}
                           :$ref {:type "string"}}
              :required ["type" "properties" "$ref"]}]
      (doseq [profile [:openai-strict :anthropic-strict :gemini]]
        (is (map? (d/transform in profile)) (str profile)))
      (is (= {:type "string" :enum ["a" "b"]}
             (get-in (d/transform in :openai-strict) [:properties :type])))
      (is (= "STRING" (get-in (d/transform in :gemini) [:properties :type :type])))))
  (testing "enum 的取值、default 不当 schema 遍历"
    (is (= [{:type "object"} nil]
           (get-in (d/transform {:type "object"
                                 :properties {:x {:type "object" :enum [{:type "object"}]}}}
                                :openai-strict)
                   [:properties :x :enum])))))

;;; ============================================================
;;; TS-06：:anthropic-strict
;;; ============================================================

(deftest anthropic-strict-profile
  (let [out (d/transform {:type "object"
                          :properties {:n {:type "integer" :minimum 1 :maximum 9 :description "个数"}
                                       :s {:type "string" :minLength 2 :maxLength 20}
                                       :tags {:type "array" :items {:type "string"} :minItems 1 :maxItems 5}
                                       :url {:type "string" :format "uri"}
                                       :re {:type "string" :format "regex"}
                                       :ok {:type "string" :pattern "^[a-z]+$"}
                                       :look {:type "string" :pattern "^(?=a)\\w+"}
                                       :back {:type "string" :pattern "(a)\\1"}
                                       :word {:type "string" :pattern "\\bx"}
                                       :big {:type "string" :pattern "^a{1,200}$"}
                                       :small {:type "string" :pattern "^a{1,100}$"}
                                       :opt {:type "object" :properties {:k {:type "string"}}}}
                          :required ["n"]}
                         :anthropic-strict)
        p (props-of out)]
    (testing "required 不铺满、可选不改可空；每个对象 additionalProperties:false"
      (is (= ["n"] (:required out)))
      (is (= "string" (get-in p [:s :type])))
      (is (false? (:additionalProperties out)))
      (is (false? (get-in p [:opt :additionalProperties])))
      (is (nil? (get-in p [:opt :required]))))
    (testing "数值边界 / 长度删掉，写进 description（原 description 后一行，键按原名）"
      (is (= {:type "integer" :description "个数\n约束：{\"minimum\": 1, \"maximum\": 9}"} (:n p)))
      (is (= {:type "string" :description "约束：{\"minLength\": 2, \"maxLength\": 20}"} (:s p))))
    (testing "minItems / maxItems 只认 0 / 1：1 留着、5 挪走"
      (is (= 1 (get-in p [:tags :minItems])))
      (is (not (contains? (:tags p) :maxItems)))
      (is (= "约束：{\"maxItems\": 5}" (get-in p [:tags :description]))))
    (testing "format：uri 在 Anthropic 允许表里留着，regex 挪走"
      (is (= "uri" (get-in p [:url :format])))
      (is (= "约束：{\"format\": \"regex\"}" (get-in p [:re :description]))))
    (testing "pattern：普通的留着；环视 / 反向引用 / \\b / {n,m} m>100 挪走"
      (is (= "^[a-z]+$" (get-in p [:ok :pattern])))
      (is (= "^a{1,100}$" (get-in p [:small :pattern])))
      (doseq [k [:look :back :word :big]]
        (is (not (contains? (k p) :pattern)) (str k))
        (is (clojure.string/starts-with? (get-in p [k :description]) "约束：{\"pattern\"") (str k))))))

(deftest anthropic-strict-structure
  (testing "oneOf → anyOf；allOf 合并；本文档内 $ref 展开、$defs 删掉"
    (is (= {:type "object"
            :properties {:x {:anyOf [{:type "string"} {:type "integer"}]}
                         :y {:type "object"
                             :properties {:a {:type "string"} :b {:type "integer"}}
                             :required ["a" "b"]
                             :additionalProperties false}
                         :z {:type "string"}}
            :additionalProperties false}
           (d/transform {:type "object"
                         :properties {:x {:oneOf [{:type "string"} {:type "integer"}]}
                                      :y {:allOf [{:type "object" :properties {:a {:type "string"}} :required ["a"]}
                                                  {:properties {:b {:type "integer"}} :required ["b"]}]}
                                      :z {:$ref "#/$defs/s"}}
                         :$defs {:s {:type "string"}}}
                        :anthropic-strict))))
  (testing "失败路径：报错而不是猜"
    (are-thrown #"递归 \$ref"
                {:type "object" :properties {:a {:$ref "#/$defs/x"}}
                 :$defs {:x {:type "object" :properties {:child {:$ref "#/$defs/x"}}}}})
    (are-thrown #"外部 \$ref"
                {:type "object" :properties {:a {:$ref "https://x/y.json"}}})
    (are-thrown #"同层的 anyOf"
                {:type "object" :properties {:a {:type "string" :anyOf [{:minLength 1}]}}})
    (are-thrown #"同层的 anyOf"
                {:type "object" :properties {:a {:properties {:k {:type "string"}} :anyOf [{:required ["k"]}]}}})
    (are-thrown #"只能是标量"
                {:type "object" :properties {:a {:enum [{:k 1} "x"]}}})
    (are-thrown #"只能是标量"
                {:type "object" :properties {:a {:const [1 2]}}})
    (are-thrown #"open object"
                {:type "object" :properties {:a {:type "object" :additionalProperties {:type "string"}}}})
    (are-thrown #"类型冲突"
                {:type "object" :properties {:a {:allOf [{:type "string"} {:type "integer"}]}}})
    (are-thrown #"根必须是对象"
                {:type "string"})))
