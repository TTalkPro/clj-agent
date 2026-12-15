(ns im.ttalk.agent.tool-schema-test
  "params→Malli 生成器 + 边界强转 + 统一 formatter（TS-01）"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [im.ttalk.agent.tool :as tool]
            [im.ttalk.agent.tool-schema :as ts]
            [malli.core :as m]
            [malli.json-schema :as mjs]))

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
    (doseq [v [(.pow (biginteger 2) 70) "99999999999999999999" "1e20"]]
      (let [{:keys [errors failed]} (ts/coerce-args p {:n v})]
        (is (= #{:n} failed))
        (is (re-find #"n: 超出 64 位整数范围" (first errors)) (pr-str v))))
    ;; 浮点 1e20：超过 2^53 的浮点一律不收（解码时可能已丢精度），报的是这一条
    (is (re-find #"n: 超出可精确表示的整数范围" (first (:errors (ts/coerce-args p {:n 1e20})))))
    (is (= {:args {:n 3} :errors [] :failed #{}} (ts/coerce-args p {:n 3.0})))))

(deftest long-values-are-truncated-in-errors
  (let [p (parse '[n :int "n"])
        {:keys [errors]} (ts/coerce-args p {:n (apply str (repeat 1000 "x"))})]
    (is (< (count (first errors)) 300))
    (is (re-find #"…（共 1002 字）" (first errors)))))

;;; ============================================================
;;; 数字强转：精确十进制、不截断、2^53、上限（外部反馈 2026-12-14，与 beamai 同表）
;;; ============================================================

(defn- coerce-1 [decl v]
  (let [{:keys [args errors]} (ts/coerce-args (parse decl) {:n v})]
    (if (seq errors) [:err (first errors)] [:ok (:n args)])))

(deftest int-coercion-exact-decimal
  (let [n (partial coerce-1 '[n :int "n"])]
    (testing "整数值的各种写法精确收下"
      (doseq [[v want] [["3" 3] [" +7 " 7] ["-3.000" -3] ["1e3" 1000] ["1.0E3" 1000]
                        ["2.5e1" 25] ["300e-2" 3] [1000.0 1000] ["9007199254740993.0" 9007199254740993]
                        ["9223372036854775807" Long/MAX_VALUE]]]
        (is (= [:ok want] (n v)) (pr-str v))))
    (testing "有小数部分一律拒绝，不截断"
      (doseq [v ["2.5" 2.5 "2.5e0" "1e-1"]]
        (is (re-find #"^n: 应为整数" (second (n v))) (pr-str v))))
    (testing "超过 2^53 的 JSON 浮点拒绝；2^53 本身收"
      (is (re-find #"^n: 超出可精确表示的整数范围" (second (n 9007199254740994.0))))
      (is (= [:ok 9007199254740992] (n 9007199254740992.0))))
    (testing "写法不认（含 Java parseDouble 认的 1d / 0x1p3）"
      (doseq [v ["3." ".5" "0x10" "1_000" "NaN" "Infinity" "1e" "e3" "--3" "" "1d" "0x1p3"]]
        (is (re-find #"^n: 应为整数" (second (n v))) (pr-str v))))
    (testing "上限：指数 / 长度——立刻拒绝，不去算巨大的数"
      (let [t0 (System/nanoTime)]
        (is (re-find #"^n: 指数超出范围" (second (n "1e999999999"))))
        (is (re-find #"^n: 指数超出范围" (second (n "1e401"))))
        (is (re-find #"^n: 指数超出范围" (second (n (str "1e" (apply str (repeat 50 "9")))))))
        (is (re-find #"^n: 超出 64 位整数范围" (second (n "1e400"))))
        (is (re-find #"^n: 数字过长" (second (n (apply str (repeat 401 "9"))))))
        (is (< (/ (- (System/nanoTime) t0) 1e6) 1000))))))

(deftest number-coercion-exponent
  (let [x (partial coerce-1 '[n :number "x"])]
    (is (= [:ok 1000.0] (x "1e3")))
    (is (= [:ok 150.0] (x "1.5e2")))
    (is (= [:ok 0.1] (x "0.1")))
    (is (= [:ok 3.0] (x "3")))
    (is (re-find #"^n: 超出浮点数范围" (second (x "1e400"))))
    (doseq [v ["Infinity" "NaN" "1d" "0x1p3"]]
      (is (re-find #"^n: 应为数字" (second (x v))) (pr-str v)))))

;;; ============================================================
;;; TS-09：强转挂在 schema 上（:decode/tool），嵌套也强转；外来 schema 只校验
;;; ============================================================

(deftest nested-values-are-coerced
  (let [p (parse '[ids :array "ids" :items {:type "integer"}]
                 '[o :object "o" :properties {:on {:type "boolean"} :w {:type "number"}}])
        s (ts/params->malli-schema p)]
    (testing "items integer 里的 \"3\"、嵌套对象里的 \"true\" / \"2.5\" 被转（R-4 消失）"
      (is (= {:ids [3 7] :o {:on true :w 2.5}}
             (m/decode s {:ids ["3" 7.0] :o {:on "true" :w "2.5"}} ts/tool-transformer)))
      (is (= {:args {:ids [3] :o {:on false}} :errors [] :failed #{}}
             (ts/coerce-args p {:ids ["3"] :o {:on " FALSE "}}))))
    (testing "嵌套强转失败：报嵌套路径，顶层参数名进 :failed"
      (is (= {:args {:o {:on true}} :errors ["ids[1]: 应为整数（实为 \"x\"）"] :failed #{:ids}}
             (ts/coerce-args p {:ids ["1" "x"] :o {:on true}})))))
  (testing "外来 JSON Schema 不挂 decoder：只校验不强转（I-4）"
    (let [s (ts/json-schema->malli {"type" "object" "properties" {"n" {"type" "integer"}}})]
      (is (= {:n "3"} (m/decode s {:n "3"} ts/tool-transformer)))
      (is (= ["n: 应为整数（实为 \"3\"）"] (ts/explain->lines (m/explain s {:n "3"})))))))

(deftest author-schema-decode-tool-runs-after-generated
  (testing "作者 :args-schema 自带 :decode/tool：[:and 生成 作者] 合成后先走生成的强转、再走作者的"
    (let [md (tool/tool-meta :t "t" '[[n :int "n"]]
                             [:map [:n [:int {:decode/tool (fn [v] (if (int? v) (* 10 v) v))}]]])]
      (is (= {:n 30} (:args (#'tool/malli-args-check md {:n "3"})))))))

;;; ============================================================
;;; TS-10：约束是 Malli 内建带属性的 schema；malli.json-schema 往返
;;; ============================================================

(defn- flatten-js
  "malli.json-schema 的导出 → 与 wire 投影可比的形状：`allOf` 合并（type 取第一个）、`required` 取名字集合。"
  [js]
  (let [js (if-let [parts (:allOf js)]
             (apply merge-with (fn [a _] a) (map flatten-js parts))
             js)]
    (cond-> js
      (:required js) (update :required #(set (map name %)))
      (:items js) (update :items flatten-js)
      (:properties js) (update :properties #(update-vals % flatten-js)))))

(deftest malli-json-schema-round-trip
  (let [p (parse '[mode :string "模式" :enum ["fast" "slow"]]
                 '[count :int "数量" :minimum 1 :maximum 10]
                 '[ratio :number "比率" :exclusive-minimum 0 :maximum 1.5]
                 '[code :string "代码" :pattern "^[A-Z]{3}$" :min-length 3 :max-length 3]
                 '[labels :array "标签" :min-items 1 :max-items 3 :items {:type "string" :minLength 2}]
                 '[level :int "级别" :enum [1 2 3]]
                 '[opts :object "选项" :properties {:depth {:type "integer" :maximum 9}}
                   :required ["depth"] :additional-properties false])
        wire (:properties (tool/params->json-schema p))
        exported (:properties (mjs/transform (ts/params->malli-schema p)))]
    (testing "生成 schema 可导出：每个参数的 JSON Schema 关键字与声明一致（:fn 只剩数值枚举，带 :json-schema/enum）"
      (doseq [[k decl] wire]
        (is (= (flatten-js (dissoc decl :description)) (flatten-js (get exported k))) (name k))))
    (testing "约束是 Malli 内建 schema，可内省（:fn 只剩数值等价枚举）"
      (let [entry (into {} (map (fn [[k _ es]] [k es])) (m/children (m/schema (ts/params->malli-schema p))))]
        (is (= :int (m/type (entry :count))))
        (is (= {:min 1 :max 10} (select-keys (m/properties (entry :count)) [:min :max])))
        (is (= [:string :enum] (mapv m/type (m/children (entry :mode)))))
        (is (= [:string :re] (mapv m/type (m/children (entry :code)))))
        (is (= {:min 3 :max 3} (select-keys (m/properties (first (m/children (entry :code)))) [:min :max])))
        (is (= [:double :>] (mapv m/type (m/children (entry :ratio)))))
        (is (= :sequential (m/type (entry :labels))))
        (is (= [:int :fn] (mapv m/type (m/children (entry :level)))))))))

(deftest type-error-suppresses-constraints-on-same-path
  (testing "类型都不对时不再报同一路径上的约束（原 :fn 守卫的语义；字符串的 pattern / enum 也一样）"
    (let [s (ts/json-schema->malli {"type" "object"
                                    "properties" {"n" {"type" "number" "exclusiveMinimum" 0 "maximum" 5}
                                                  "s" {"type" "string" "pattern" "^a" "enum" ["ab"]}}})]
      (is (= ["n: 应为数字（实为 \"x\"）"] (ts/explain->lines (m/explain s {:n "x"}))))
      (is (= ["s: 应为字符串（实为 1）"] (ts/explain->lines (m/explain s {:s 1}))))
      (is (= ["n: 应 ≤ 5（实为 9）"] (ts/explain->lines (m/explain s {:n 9})))))))

;;; ============================================================
;;; TS-11：错误先是数据（:problems）
;;; ============================================================

(defn- check
  "走 deftool 的调用前路径（归一 → 强转 → 补默认值 → 校验）。"
  ([params args] (check params args nil))
  ([params args author]
   (#'tool/malli-args-check (tool/tool-meta :t "t" params author) args)))

(deftest problems-shape-and-lines
  (let [s (ts/params->malli-schema
            (parse '[city :string "城市"]
                   '[opts :object "选项"
                     :properties {:tags {:type "array" :items {:type "string"}}}
                     :additional-properties false]))
        e (m/explain s {:opts {:tags ["a" 1] :x 2}})
        ps (ts/explain->problems e)]
    (is (= #{{:path [:city] :in-str "city" :type ::tool/missing-key :value nil :message "缺少必需参数"}
             {:path [:opts :tags 1] :in-str "opts.tags[1]" :type ::tool/type :value 1 :message "应为字符串"}
             {:path [:opts :x] :in-str "opts.x" :type ::tool/extra-key :value 2 :message "多余参数"}}
           (set ps)))
    (testing ":errors 由 :problems 派生，一一对应（形状与文案不变）"
      (is (= (ts/explain->lines e) (mapv ts/problem->line ps)))
      (is (= #{"缺少必需参数: city" "opts.tags[1]: 应为字符串（实为 1）" "多余参数: opts.x"}
             (set (ts/explain->lines e)))))))

(deftest problem-types-cover-every-reason
  (let [t (fn [params args & [author]] (mapv :type (:problems (check params args author))))]
    (is (= [::tool/missing-key] (t '[[n :int "n"]] {})))
    (is (= [::tool/extra-key] (t '[[o :object "o" :properties {:a {:type "string"}} :additional-properties false]]
                                 {:o {:a "x" :b 1}})))
    (is (= [::tool/type] (t '[[s :string "s"]] {:s 1})))
    (is (= [::tool/type] (t '[[n :int "n"]] {:n "abc"})))
    (is (= [::tool/too-long] (t '[[n :int "n"]] {:n (apply str (repeat 401 "9"))})))
    (is (= [::tool/exp-range] (t '[[n :int "n"]] {:n "1e401"})))
    (is (= [::tool/unsafe-float] (t '[[n :int "n"]] {:n 1e17})))
    (is (= [::tool/overflow] (t '[[n :int "n"]] {:n "99999999999999999999"})))
    (is (= [::tool/out-of-range] (t '[[x :number "x"]] {:x "1e400"})))
    (is (= [::tool/constraint] (t '[[n :int "n" :minimum 1]] {:n 0})))
    (is (= [::tool/author] (t '[[n :int "n"]] {:n 1} [:map [:n [:> 5]]])))
    (is (every? ts/problem-types [::tool/missing-key ::tool/extra-key ::tool/type ::tool/too-long ::tool/exp-range
                                  ::tool/unsafe-float ::tool/overflow ::tool/out-of-range ::tool/constraint
                                  ::tool/author]))))

(deftest problem-values-are-truncated-like-lines
  (let [{:keys [problems errors]} (check '[[s :string "s"]] {:s (vec (range 1000))})
        [p] problems]
    (is (:truncated? p))
    (is (str/ends-with? (:value p) "字）"))
    (is (= errors (mapv ts/problem->line problems)))
    (is (< (count (first errors)) 300))))

;;; ============================================================
;;; TS-12：Clojure 数值塔
;;; ============================================================

(deftest clojure-numeric-tower
  (let [n (partial coerce-1 '[n :int "n"])
        x (partial coerce-1 '[n :number "x"])]
    (testing ":int：BigInt 在 long 内转 long、超出报 64 位"
      (is (= [:ok 3] (n 3N)))
      (is (instance? Long (second (n 3N))))
      (is (re-find #"^n: 超出 64 位整数范围" (second (n (bigint 1e30))))))
    (testing ":int：Ratio 只收整数值"
      (is (= [:ok 2] (n 4/2)))
      (is (= [:ok 2] (n (clojure.lang.Ratio. (biginteger 4) (biginteger 2)))) "未约分的 Ratio 也认")
      (is (re-find #"^n: 应为整数" (second (n 1/2)))))
    (testing ":int：BigDecimal 精确判断"
      (is (= [:ok 3] (n 3.0M)))
      (is (re-find #"^n: 应为整数" (second (n 2.5M))))
      (is (re-find #"^n: 超出 64 位整数范围" (second (n (bigdec "1E+999999999"))))) "不去算巨大的数")
    (testing ":number：数值塔一律转 double，溢出报浮点范围"
      (is (= [:ok 3.0] (x 3N)))
      (is (= [:ok 0.5] (x 1/2)))
      (is (= [:ok 2.5] (x 2.5M)))
      (is (re-find #"^n: 超出浮点数范围" (second (x (bigint (.pow (biginteger 10) 400)))))))))
