(ns im.ttalk.agent.tool-dialect-test
  "wire 方言层（TS-03）：`:default` / `:openai-strict` / `:gemini` + 加固清单"
  (:require [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.tool-dialect :as d]))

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
  {:type "object"
   :properties
   {:city {:type "string"}
    :opts {:type "object"
           :properties
           {:tags {:type "array"
                   :items {:type "object"
                           :properties {:name {:type "string"}}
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
            "properties" {"a" {"type" "string"}}
            "additionalProperties" false
            "required" ["a"]}
           (d/transform {"type" "object" "properties" {"a" {"type" "string"}}}
                        :openai-strict))))
  (testing "oneOf → anyOf"
    (is (= {:type "object"
            :properties {:x {:anyOf [{:type "string"} {:type "integer"}]}}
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
