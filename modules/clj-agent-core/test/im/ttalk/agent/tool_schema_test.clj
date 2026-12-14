(ns im.ttalk.agent.tool-schema-test
  "params→Malli 生成器 + 边界强转 + 统一 formatter（TS-01）"
  (:require [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.tool :as tool]
            [im.ttalk.agent.tool-schema :as ts]
            [malli.core :as m]))

(defn- parse
  "参数声明 → parse-param 输出（tool-schema 只吃这份数据）。"
  [& params]
  (mapv #'tool/parse-param params))

;;; ============================================================
;;; 边界强转表（§3.2）
;;; ============================================================

(deftest coerce-int
  (let [p (parse '[n :int "n"])]
    (testing "整数 / 整数值浮点 / 数字字符串 → long"
      (is (= {:args {:n 3} :errors [] :failed #{}}
             (ts/coerce-args p {:n 3})))
      (is (= 3 (get-in (ts/coerce-args p {:n 3.0}) [:args :n])))
      (is (= 3 (get-in (ts/coerce-args p {:n "3"}) [:args :n])))
      (is (= 3 (get-in (ts/coerce-args p {:n " 3.0 "}) [:args :n])))
      (is (instance? Long (get-in (ts/coerce-args p {:n "3"}) [:args :n]))))
    (testing "拒 \"3.5\" / \"abc\" / 3.5——报声明类型与实值，不进 schema"
      (doseq [v ["3.5" "abc" 3.5]]
        (let [{:keys [args errors failed]} (ts/coerce-args p {:n v})]
          (is (= {} args))
          (is (= #{:n} failed))
          (is (= 1 (count errors)))
          (is (re-find #"^n: 应为整数（实为 " (first errors))))))))

(deftest coerce-number
  (let [p (parse '[x :number "x"])]
    (is (= 3.5 (get-in (ts/coerce-args p {:x "3.5"}) [:args :x])))
    (is (= 3.0 (get-in (ts/coerce-args p {:x 3}) [:args :x])))
    (is (empty? (:args (ts/coerce-args p {:x "abc"}))))
    (is (re-find #"x: 应为数字（实为 \"abc\"）"
                 (first (:errors (ts/coerce-args p {:x "abc"})))))))

(deftest coerce-boolean
  (let [p (parse '[b :boolean "b"])]
    (is (true? (get-in (ts/coerce-args p {:b "true"}) [:args :b])))
    (is (false? (get-in (ts/coerce-args p {:b "false"}) [:args :b])))
    (is (false? (get-in (ts/coerce-args p {:b false}) [:args :b])))
    (is (= #{:b} (:failed (ts/coerce-args p {:b "maybe"}))))
    (is (= #{:b} (:failed (ts/coerce-args p {:b 1}))))))

(deftest coerce-string-does-not-convert
  (let [p (parse '[s :string "s"])]
    (testing "声明是 string 就保持原值：数字不转字符串（类型错交给 schema 报）"
      (is (= {:s 3} (:args (ts/coerce-args p {:s 3}))))
      (is (= {:s "3"} (:args (ts/coerce-args p {:s "3"}))))))

  (testing "nil 视同未给；未知键原样保留（键形也不动）；字符串键的已知参数归一为 keyword"
    (let [{:keys [args]} (ts/coerce-args (parse '[n :int "n" :default 1])
                                         {"n" "7" "extra" 1 :other 2})]
      (is (= {:n 7 "extra" 1 :other 2} args)))
    (is (= {} (:args (ts/coerce-args (parse '[n :int "n"]) {:n nil}))))))

;;; ============================================================
;;; 生成器 + 校验
;;; ============================================================

(deftest generated-schema-validates-declarations
  (let [s (ts/params->malli-schema
            (parse '[city :string "城市"]
                   '[days :int "天数" :default 1 :minimum 1 :maximum 30]
                   '[kind :string "类型" :enum ["a" "b"]]
                   '[tags :array "标签" :items {:type "string"} :min-items 1]
                   '[ev :object "事件"
                     :properties {:title {:type "string"}}
                     :required ["title"]
                     :additional-properties false]))]
    (testing "带 :default 的参数是可选条目"
      (is (m/validate s {:city "pek" :kind "a" :tags ["x"] :ev {:title "t"}})))
    (testing "声明里的约束全部生效（enum / minimum / minItems / 嵌套 required / closed）"
      (let [lines (ts/explain->lines
                    (m/explain s {:city 1 :kind "z" :tags [] :days 0 :ev {:x 1}}))]
        (is (= ["city: 应为字符串（实为 1）"
                "days: 应 ≥ 1（实为 0）"
                "kind: 应为枚举值之一（实为 \"z\"）"
                "tags: 元素数应 ≥ 1（实为 []）"
                "缺少必需参数: ev.title"
                "多余参数: ev.x"]
               lines))))))

(deftest missing-and-extra-keys
  (let [s (ts/params->malli-schema (parse '[city :string "城市"]))]
    (is (= ["缺少必需参数: city"] (ts/explain->lines (m/explain s {}))))
    (testing "顶层是 open map：未知键不报错"
      (is (m/validate s {:city "pek" :extra 1})))))

(deftest author-schema-errors-fall-back-to-malli
  (let [author [:map [:city [:re #"^[A-Za-z]+$"]]]
        s (ts/compose-schema (ts/params->malli-schema (parse '[city :string "城市"])) author)]
    (testing "作者 schema 的错误回落 Malli 英文原文（声明权归作者）"
      (is (= ["city: should match regex（实为 \"123\"）"]
             (ts/explain->lines (m/explain s {:city "123"})))))
    (testing "作者 schema 不能放宽声明里的约束"
      (let [s' (ts/compose-schema
                 (ts/params->malli-schema (parse '[n :int "n" :minimum 1]))
                 [:map [:n :any]])]
        (is (= ["n: 应 ≥ 1（实为 0）"] (ts/explain->lines (m/explain s' {:n 0}))))))))

(deftest compose-schema-identity
  (is (= :int (ts/compose-schema :int nil)))
  (is (= [:and :int [:> 0]] (ts/compose-schema :int [:> 0]))))

;;; ============================================================
;;; TS-04：外来 JSON Schema 的 fail-open 编译桥
;;; ============================================================

(deftest json-schema-bridge
  (testing "MCP 形状（字符串键）能编译；键形一律 keyword，参数经 normalize-args 归一后校验"
    (let [s (ts/json-schema->malli
              {"type" "object"
               "properties" {"a" {"type" "integer" "minimum" 1}}
               "required" ["a"]})]
      (is (some? s))
      (is (m/validate s {:a 1}) "provider 解析出的 keyword 键")
      (is (m/validate s (ts/normalize-args {"a" 1})) "字符串键归一后同样能过")
      (is (= ["a: 应 ≥ 1（实为 0）"]
             (ts/explain->lines (m/explain s {:a 0}))))
      (is (= ["缺少必需参数: a"]
             (ts/explain->lines (m/explain s {}))))))
  (testing "不认识的构造降级为 :any（不误拒）"
    (let [s (ts/json-schema->malli
              {"type" "object"
               "properties" {"a" {"$ref" "#/$defs/x"}
                             "b" {"anyOf" [{"type" "string"} {"type" "integer"}]}}
               "required" ["a" "b"]})]
      (is (m/validate s {:a "anything" :b 42}))
      (is (m/validate s {:a nil :b nil}))
      (testing "required 仍生效（缺键照报）"
        (is (= ["缺少必需参数: a" "缺少必需参数: b"]
               (ts/explain->lines (m/explain s {})))))))
  (testing "编译失败 / 根不是 object → nil（该工具不校验，不抛）"
    (is (nil? (ts/json-schema->malli
                {"type" "object" "properties" {"a" {"type" "string" "pattern" "("}}})))
    (is (nil? (ts/json-schema->malli {"type" "string"})))
    (is (nil? (ts/json-schema->malli "not a schema")))
    (is (nil? (ts/json-schema->malli nil))))
  (testing "自己的内联工具（keyword 键）也走同一座桥"
    (let [s (ts/json-schema->malli
              {:type "object" :properties {:n {:type "integer" :minimum 1}}})]
      (is (m/validate s {:n 1}))
      (is (= ["n: 应 ≥ 1（实为 0）"] (ts/explain->lines (m/explain s {:n 0})))))))

;;; ============================================================
;;; 2026-12-13 深度分析修的几处（误拒合法调用 / 强转抛异常）
;;; ============================================================

(deftest normalize-args-shapes
  (is (= {:a {:b [{:c 1}]}} (ts/normalize-args {"a" {"b" (java.util.ArrayList. [{"c" 1}])}})))
  (is (= {:a [1 2]} (ts/normalize-args {:a '(1 2)})))
  (is (= {:x/y 1} (ts/normalize-args {"x/y" 1})) "带 / 的属性名与 schema 同一种转法"))

(deftest bridge-key-with-slash
  (let [s (ts/json-schema->malli {"type" "object" "properties" {"x/y" {"type" "string"}} "required" ["x/y"]})]
    (is (m/validate s (ts/normalize-args {"x/y" "v"})))
    (is (= ["缺少必需参数: x/y"] (ts/explain->lines (m/explain s {}))))))

(deftest malformed-constraints-are-ignored
  (testing "约束值本身畸形 ⇒ 忽略那一条（fail-open），⛔ 拿它比较"
    (let [s (ts/json-schema->malli {"type" "object"
                                    "properties" {"n" {"type" "number" "minimum" "5"}
                                                  "s" {"type" "string" "pattern" 5 "maxLength" "x"}
                                                  "e" {"enum" "notalist"}}})]
      (is (some? s))
      (is (m/validate s {:n 1 :s "anything" :e "x"})))))

(deftest draft4-exclusive-bounds
  (let [s (ts/json-schema->malli {"type" "object"
                                  "properties" {"n" {"type" "integer" "minimum" 1 "maximum" 9
                                                     "exclusiveMinimum" false "exclusiveMaximum" true}}})]
    (is (m/validate s {:n 1}) "exclusiveMinimum false ⇒ 闭区间")
    (is (not (m/validate s {:n 9})) "exclusiveMaximum true ⇒ 9 不在里面")
    (is (m/validate s {:n 8}))))

(deftest coerce-int-overflow-does-not-throw
  (let [p (parse '[n :int "n"])]
    (doseq [v [1e20 (.pow (biginteger 2) 70) "99999999999999999999"]]
      (let [{:keys [errors failed]} (ts/coerce-args p {:n v})]
        (is (= #{:n} failed))
        (is (re-find #"n: 超出 64 位整数范围" (first errors)) (pr-str v))))
    (is (= {:args {:n 3} :errors [] :failed #{}} (ts/coerce-args p {:n 3.0})))))

(deftest long-values-are-truncated-in-errors
  (let [p (parse '[n :int "n"])
        {:keys [errors]} (ts/coerce-args p {:n (apply str (repeat 1000 "x"))})]
    (is (< (count (first errors)) 300))
    (is (re-find #"…（共 1002 字）" (first errors)))))
