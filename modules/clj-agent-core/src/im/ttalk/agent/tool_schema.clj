(ns im.ttalk.agent.tool-schema
  "工具参数 schema 的运行时投影：参数声明 → Malli schema（见 docs/tool-schema-design.md §3、
   designs/tool-schema-idiomatic.md）

   **为什么是这一层**：声明是唯一事实源，运行时校验只走 Malli 一个引擎（I-2）。
   wire 侧（发给模型的 JSON Schema）仍由 `tool/params->json-schema` 手写投影
   （保序、description 不退化）——两处投影共用同一份 `parsed-params`，故不会漂移。

   本 ns 提供：

   1. `params->malli-schema`：把参数声明投影成 Malli schema。约束用 Malli 内建带属性的 schema
      （`[:int {:min :max}]`、`[:string {:min :max}]`、`[:sequential {:min :max} …]`、`[:re]`、`[:enum]`、
      `[:>]` / `[:<]`），`:fn` 只留 Malli 表达不了的（数值等价枚举 `1` = `1.0`）——schema 可内省、
      `malli.json-schema/transform` 可导出（TS-10）；
   2. **强转跟着 schema 走（I-7，TS-09）**：生成的类型节点挂 `:decode/tool`，由命名 transformer
      `tool-transformer` 执行（`m/decoder`，加载期编译一次）。顶层与**嵌套**都强转；解析不了就原样返回
      （Malli 惯例），交给 schema 报类型错——失败原因（超长 / 指数越界 / 2^53 / 64 位 / 浮点溢出）由节点上的
      `:error/fn` 按值算出，文案与 1.0 逐字相同。按类型的强转是多方法 `decode-tool-value`，宿主可为自定义
      声明类型注册（TS-13）；
   3. **错误先是数据（I-8，TS-11）**：`explain->problems` 把 Malli explain 变成
      `[{:path :in-str :type :value :message}]`，`:type` 是 `:im.ttalk.agent.tool/…` 命名空间关键字；
      `explain->lines`（字符串行）由它派生，形状与文案不变；
   4. `json-schema->malli`：**外来** JSON Schema（MCP / 内联工具）的 fail-open 编译桥——
      认识的关键字进 Malli，不认识的构造降级为 `:any`，编译失败返回 nil（不抛）。**只校验不强转**（I-4）。

   **键形一律 keyword**：外来 schema 的属性名编成 keyword 键，校验前参数经 `normalize-args`
   把各层 map 的字符串键也转成 keyword、`java.util.List` 转成 vector——MCP 的 `inputSchema`
   是字符串键（transport 不 keyword 化），而 provider 解析出的参数是 keyword 键（`parse-string … true`），
   两边任何一边不归一都会把必需参数全报成缺失（2026-12-13 观澜实测：MCP 工具一律「缺少必需参数」）。

   错误消息**随 schema 走**（Malli 的 `:error/message` / `:error/fn`）：生成器把中文消息挂在
   生成的 schema 上，作者自己写的 `:args-schema` 回落 Malli 英文原文——声明权归作者。"
  (:require [clojure.math :as math]
            [clojure.string :as str]
            [im.ttalk.agent.tool :as-alias tool]
            [malli.core :as m]
            [malli.error :as me]
            [malli.transform :as mt]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 类型映射
;;; ============================================================

(def ^:private decl-type->kind
  "deftool 声明类型 → 校验族（kind）。未列出的类型按 :any 处理（不猜）。"
  {:string :string :str :string
   :int :int :integer :int :long :int
   :number :number :float :number :double :number :num :number
   :bool :boolean :boolean :boolean
   :array :array :list :array :vec :array
   :object :object :map :object})

(def ^:private json-type->kind
  "JSON Schema 的 `type` 字符串 → 校验族。"
  {"string" :string
   "integer" :int
   "number" :number
   "boolean" :boolean
   "array" :array
   "object" :object})

(def ^:private kind->label
  "校验族 → 中文标签（错误消息用）。"
  {:string "字符串" :int "整数" :number "数字" :boolean "布尔值"
   :array "数组" :object "对象"})

(defn- kind-label [kind]
  (get kind->label kind "值"))

;;; ============================================================
;;; JSON Schema 片段读取（keyword / string 键都认）
;;; ============================================================

(defn- frag-get
  "读 JSON Schema 片段的一个键：keyword 键优先，其次同名字符串键。

   外来 schema（MCP）是字符串键，自己声明的嵌套片段是 keyword 键——两种都得认。"
  [frag k]
  (when (map? frag)
    (let [v (get frag k)]
      (if (some? v)
        v
        (let [s (get frag (name k))]
          (when (some? s) s))))))

(defn- frag-kind
  "片段的类型 → 校验族。`type` 可以是字符串（JSON Schema 习惯）或 keyword。"
  [frag]
  (let [t (frag-get frag :type)]
    (cond
      (string? t) (get json-type->kind t)
      (keyword? t) (get decl-type->kind t)
      :else nil)))

(defn- custom-kind
  "内置族之外的声明类型（`:uuid`、`\"uuid\"` …）→ keyword，给 `decode-tool-value` 分派用（TS-13）。"
  [frag]
  (let [t (frag-get frag :type)]
    (cond
      (keyword? t) t
      (string? t) (keyword t)
      :else nil)))

;;; ============================================================
;;; 数值：正则闸 + 精确十进制 + Clojure 数值塔（规则表见 feedbacks/2026-12-14-coercion-integer-forms.md）
;;; ============================================================

(def ^:private number-re
  "数字串的写法（先去首尾空白）：`3`、`+7`、`3.0`、`1e3`、`2.5E-1`。`3.`、`.5`、`0x10`、`1_000`、`NaN`、
   `Infinity` 一律不认——也挡掉 `parse-double`（`Double/parseDouble`）认的 Java 特有写法（`1d`、`0x1p3`）。"
  #"[+-]?\d+(\.\d+)?(?:[eE]([+-]?\d+))?")

(def ^:private max-number-chars
  "数字串去空白后的最大长度：不为上百位的串建大数。"
  400)

(def ^:private max-exponent
  "十进制指数的绝对值上限：`1e999999999` 立刻拒，不去算 10^999999999。"
  400)

(def ^:private max-safe-int
  "JSON 浮点能精确表示的整数上限 2^53。"
  9007199254740992)

;; 下面几个 `*-of` 函数返回「转好的值」或「失败原因」（`:im.ttalk.agent.tool/…` 关键字，见 problem-types）——
;; 合法的值永远不是关键字，两者不会混。decoder 拿到原因就把**原值**留给 schema 报错（Malli 惯例）；
;; `:error/fn` 报错时用同一个函数按值重算原因，文案因此与强转判定永远一致。

(defn- decimal-of
  "数字串 → BigDecimal（精确，不经浮点）或原因（`::tool/type` / `::tool/too-long` / `::tool/exp-range`）。"
  [^String s]
  (let [t (str/trim s)]
    (if (> (count t) max-number-chars)
      ::tool/too-long
      (if-let [[_ _ e] (re-matches number-re t)]
        (if (and e (or (> (count (str/replace e #"^[+-]" "")) 4)
                       (> (abs (parse-long e)) max-exponent)))
          ::tool/exp-range
          (bigdec t))
        ::tool/type))))

(defn- in-long-range? [n]
  (<= Long/MIN_VALUE n Long/MAX_VALUE))

(defn- bigdec->long
  "BigDecimal → long 或原因：有小数部分 ⇒ `::tool/type`（不截断）；超出 64 位 ⇒ `::tool/overflow`
   （先比位数，`1E+999999999M` 这种不去算巨大的数）。"
  [^BigDecimal bd]
  (let [bd (.stripTrailingZeros bd)]
    (cond
      (pos? (.scale bd)) ::tool/type
      (> (- (.precision bd) (.scale bd)) 19) ::tool/overflow
      :else (let [n (bigint bd)]
              (if (in-long-range? n) (long n) ::tool/overflow)))))

(defn- int-of
  "整数族：值 → long 或原因。

   - 定长整数（long / int / short / byte）原样；BigInt（`3N`）/ BigInteger 在 long 内 ⇒ long，超出 ⇒ `::tool/overflow`；
   - Ratio 只收整数值；BigDecimal（`3.0M`）精确判断，有小数（`2.5M`）⇒ `::tool/type`；
   - 浮点：整数值且 |x| ≤ 2^53 才收（更大的浮点在 JSON 解码时就已丢精度）⇒ `::tool/unsafe-float`；
   - 数字串：过正则闸后按精确十进制算——`\"3.0\"` / `\"1e3\"` / `\"9007199254740993.0\"` 精确收下。"
  [v]
  (cond
    (int? v) (long v)
    (integer? v) (if (in-long-range? v) (long v) ::tool/overflow)
    (ratio? v) (let [n (numerator v) d (denominator v)]
                 ;; Clojure 的 Ratio 总是约分过的（`4/2` 读出来就是 2），这里只防手工构造的未约分 Ratio
                 (if (zero? (rem n d)) (int-of (quot n d)) ::tool/type))
    (decimal? v) (bigdec->long v)
    (number? v) (let [d (double v)]
                  (cond
                    (or (NaN? d) (infinite? d) (not (== d (math/floor d)))) ::tool/type
                    (> (abs d) (double max-safe-int)) ::tool/unsafe-float
                    :else (long d)))
    (string? v) (let [r (decimal-of v)]
                  (if (keyword? r) r (bigdec->long r)))
    :else ::tool/type))

(defn- double-of
  "数字族：值 → double 或原因。Double 原样；其它数（含 BigInt / Ratio / BigDecimal）转 double，溢出 ⇒
   `::tool/out-of-range`；数字串先过正则闸，再 `parse-double`（一次正确舍入）。"
  [v]
  (cond
    (double? v) v
    (number? v) (let [d (double v)] (if (infinite? d) ::tool/out-of-range d))
    (string? v) (let [r (decimal-of v)]
                  (if (keyword? r)
                    r
                    (let [d (parse-double (str/trim v))]
                      (if (or (infinite? d) (NaN? d)) ::tool/out-of-range d))))
    :else ::tool/type))

(defn- boolean-of
  "布尔族：true/false 原样；`\"true\"` / `\"false\"`（不分大小写、去空白）；其余 ⇒ `::tool/type`（`\"maybe\"`、`1`）。"
  [v]
  (cond
    (boolean? v) v
    (string? v) (case (str/lower-case (str/trim v))
                  "true" true
                  "false" false
                  ::tool/type)
    :else ::tool/type))

(defn- integral?
  "外来 schema 的 integer：值是不是整数（不论类型）——long / BigInteger / BigInt / 整数值的浮点（3.0）。
   NaN / 无穷不算。JSON 解析器遇到超出 long 的整数会给 BigInteger，malli 的 `:int` 只认定长整数，
   直接用它会误拒（MCP 第三方 schema 违背 fail-open）。"
  [v]
  (cond
    (integer? v) true
    (and (number? v) (not (ratio? v)))
    (let [d (double v)]
      (and (not (NaN? d)) (not (infinite? d)) (== d (math/floor d))))
    :else false))

;;; ============================================================
;;; 强转：按类型可扩展（TS-13）+ 命名 transformer（TS-09）
;;; ============================================================

(defmulti decode-tool-value
  "按声明类型把模型给的值转成干净值（`:decode/tool` 的实现，见 `tool-transformer`）。

   分派值是校验族：内置 `:int` / `:number` / `:boolean`；内置族之外的声明类型（`[id :uuid \"…\"]`、
   嵌套片段 `{:type \"uuid\"}`）按类型本身的 keyword 分派——宿主可为它们注册：

       (defmethod tool-schema/decode-tool-value :uuid [_ v]
         (or (when (string? v) (parse-uuid v)) v))

   约定（Malli 惯例）：**转不了就原样返回**，交给 schema 报类型错；不要抛。
   `:string` / `:array` / `:object` 不挂 decoder（声明是 string 就是 string；容器由 `:map` / `:sequential`
   自然递归到元素）。外来 JSON Schema（`json-schema->malli`）不挂 decoder，只校验。
   自定义类型在运行时 schema 里是 `:any`（不猜校验），注册 decoder 只管转换；wire 侧类型照旧（未知类型发 `\"string\"`）。"
  (fn [kind _value] kind))

(defmethod decode-tool-value :default [_ v] v)

(defn- value-or-raw [r v]
  (if (keyword? r) v r))

(defmethod decode-tool-value :int [_ v] (value-or-raw (int-of v) v))
(defmethod decode-tool-value :number [_ v] (value-or-raw (double-of v) v))
(defmethod decode-tool-value :boolean [_ v] (value-or-raw (boolean-of v) v))

(def tool-transformer
  "命名 transformer `:tool`：只执行 schema 节点上的 `:decode/tool`（生成器挂在类型节点上）。
   作者 `:args-schema` 也可以自带 `:decode/tool`，与生成 schema `[:and …]` 合成后按序生效（先生成、后作者）。"
  (mt/transformer {:name :tool}))

(def ^:private coercing-kinds
  "会强转的内置族：这些节点上的类型错 = 强转失败（deftool 路径只报它们，见 `explain->problems`）。"
  #{:int :number :boolean})

;;; ============================================================
;;; 节点：类型 + 约束 → Malli schema（TS-10）
;;; ============================================================

(defn- kind-ok?
  "值合不合节点的类型（不看约束）。强转节点（`coerce?`）在 decode 之后校验，只认干净值；
   外来 schema 的节点不强转，按 JSON 语义放宽（integer 收 BigInteger / 3.0，number 收任何数）。"
  [kind coerce? v]
  (case kind
    :string (string? v)
    :boolean (boolean? v)
    :int (if coerce? (int? v) (integral? v))
    :number (if coerce? (double? v) (number? v))
    :array (sequential? v)
    :object (map? v)
    true))

(defn- type-reason
  "类型错的原因：强转族按值重算（与 decoder 同一个函数），其余一律 `::tool/type`。"
  [kind coerce? v]
  (let [r (when (and coerce? (coercing-kinds kind))
            (case kind :int (int-of v) :number (double-of v) :boolean (boolean-of v)))]
    (if (keyword? r) r ::tool/type)))

(defn- reason-message
  "失败原因 → 说明（与 1.0 逐字相同）。"
  [reason kind]
  (case reason
    ::tool/overflow "超出 64 位整数范围"
    ::tool/unsafe-float "超出可精确表示的整数范围（±2^53），请直接给整数"
    ::tool/too-long (str "数字过长（最多 " max-number-chars " 个字符）")
    ::tool/exp-range (str "指数超出范围（|e| ≤ " max-exponent "）")
    ::tool/out-of-range "超出浮点数范围"
    (str "应为" (kind-label kind))))

(defn- bound-message
  "类型对、但违反了类型节点自带的 `:min` / `:max`（数值边界 / 长度 / 元素数）。"
  [kind {:keys [min max]} v]
  (let [[label size] (case kind
                       :string ["长度应 " (count v)]
                       :array ["元素数应 " (count v)]
                       ["应 " v])]
    (if (and (some? min) (< size min))
      (str label "≥ " min)
      (str label "≤ " max))))

(defn- node-message
  "类型节点的 `:error/fn`：类型错 ⇒ 原因（强转族按值重算）；类型对 ⇒ 违反的边界。"
  [{:keys [schema value]} _]
  (let [{kind ::kind coerce? ::coerce :as p} (m/properties schema)]
    (if (kind-ok? kind coerce? value)
      (bound-message kind p value)
      (reason-message (type-reason kind coerce? value) kind))))

(defn- type-props
  "类型节点的属性：族、是否强转、报错函数；强转族与自定义类型挂 `:decode/tool`。"
  [kind coerce?]
  (cond-> {::kind kind :error/fn node-message}
    coerce? (assoc ::coerce true)
    (and coerce? (not (#{:string :array :object} kind)))
    (assoc :decode/tool (fn [v] (decode-tool-value kind v)))))

(defn- bounds
  "`:min` / `:max` 属性（只收合法的数；畸形约束值 ⇒ 忽略那一条，fail-open）。"
  [pred lo hi]
  (cond-> {}
    (pred lo) (assoc :min lo)
    (pred hi) (assoc :max hi)))

(defn- constraint
  "约束节点（Malli 内建 schema）：带中文 `:error/message`，并标 `::constraint`（problem 的 `:type`）。"
  [type msg & children]
  (into [type {::constraint true :error/message msg}] children))

(defn- num-eq?
  "枚举比较：两边都是数字 ⇒ 按数值（`1` 与 `1.0` 相等）；否则 `=`。"
  [a b]
  (if (and (number? a) (number? b)) (== a b) (= a b)))

(defn- enum-schema
  "枚举约束。全是字符串 / 布尔 / keyword ⇒ `[:enum …]`；含数字（或 null 等）⇒ `:fn` 按数值比
   （JSON 里 1 与 1.0 是同一个数，Clojure 的 `=` 却不等，`[:enum]` 会误拒）——带 `:json-schema/enum`，导出不丢。"
  [values]
  (when (and (sequential? values) (seq values))
    (let [vs (vec values)]
      (if (every? #(or (string? %) (boolean? %) (keyword? %)) vs)
        (apply constraint :enum "应为枚举值之一" vs)
        [:fn {::constraint true :error/message "应为枚举值之一" :json-schema/enum vs}
         (fn [v] (boolean (some #(num-eq? % v) vs)))]))))

(defn- pattern-schema
  "正则约束 → `[:re \"…\"]`。非法正则在编译 schema 时抛（deftool 加载期 fail fast；桥里被收敛成「不校验」）。"
  [pattern]
  (when (string? pattern)
    (constraint :re (str "应匹配 /" pattern "/") pattern)))

(defn- numeric-bounds
  "数值边界 → `[min max x-min x-max]`（约束值不是数字 ⇒ 忽略那一条）。

   draft-4：exclusiveMinimum / exclusiveMaximum 是**布尔**，修饰同侧的 minimum / maximum；
   draft-6 起才是数字。布尔 true ⇒ 那一侧改成开区间；false ⇒ 闭区间照旧（原来把 true 当数字比，全拒）。"
  [g]
  (let [num (fn [x] (when (number? x) x))
        xmin (g :exclusiveMinimum) xmax (g :exclusiveMaximum)]
    [(num (when-not (true? xmin) (g :minimum)))
     (num (when-not (true? xmax) (g :maximum)))
     (num (cond (number? xmin) xmin (true? xmin) (g :minimum)))
     (num (cond (number? xmax) xmax (true? xmax) (g :maximum)))]))

(declare fragment->malli)

(defn- key-str
  "属性名 → 字符串（keyword 取全名，含 `/`；required 里写的是这份）。"
  ^String [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

(defn- ->key
  "属性名 → keyword 键（与 `normalize-args` 同一种转法）。"
  [k]
  (if (keyword? k) k (keyword (str k))))

(defn- object-schema
  "对象片段 → `[:map …]` schema。

   `:additionalProperties false` → `{:closed true}`（多一个键即错）。
   `:required` 里的键是必需条目，其余是可选条目（`[:k {:optional true} [:maybe schema]]`：可选属性给 null ≙ 没给）。"
  [fragment opts]
  (let [props (let [p (frag-get fragment :properties)] (if (map? p) p {}))
        required (let [r (frag-get fragment :required)]
                   (set (map key-str (if (sequential? r) r []))))
        closed? (= false (frag-get fragment :additionalProperties))
        entries (mapv (fn [[k v]]
                        ;; 键形**一律 keyword**（见 ns 头）：参数在校验前经 `normalize-args` 同样归一
                        (let [kk (->key k)]
                          (if (contains? required (key-str k))
                            [kk (fragment->malli v opts)]
                            [kk {:optional true} [:maybe (fragment->malli v opts)]])))
                      props)]
    (into [:map (cond-> (type-props :object (:coerce? opts))
                  closed? (assoc :closed true))]
          entries)))

(defn fragment->malli
  "JSON Schema 片段 → Malli schema（嵌套 `:properties` / `:items` 用）。

   只认声明里真有的关键字（type / enum / pattern / 数值与长度边界 / items /
   properties / required / additionalProperties）——外来 schema 的「不认识的
   构造降级为 `:any`」是 fail-open 桥（TS-04）的职责，不在这里偷偷做。

   `opts`：`{:coerce? true}` ⇒ 生成 deftool 的运行时 schema（类型节点挂 `:decode/tool`，校验干净值：
   `[:int]` / `[:double]`）；缺省（1 参）⇒ 外来 schema 的口径（不强转，integer 收 BigInteger / `3.0`，
   number 收任何数，数值边界用 `[:>=]` / `[:<=]`）。"
  ([fragment] (fragment->malli fragment nil))
  ([fragment {:keys [coerce?] :as opts}]
   (if-not (map? fragment)
     :any
     (let [kind (frag-kind fragment)
           g (fn [k] (frag-get fragment k))
           [lo hi xlo xhi] (when (#{:int :number} kind) (numeric-bounds g))
           base (case kind
                  :string  [:string (merge (type-props :string coerce?)
                                           (bounds integral? (g :minLength) (g :maxLength)))]
                  :int     (if coerce?
                             [:int (merge (type-props :int true) (bounds some? lo hi))]
                             [:fn (assoc (type-props :int false) :json-schema/type "integer") integral?])
                  :number  (if coerce?
                             [:double (merge (type-props :number true) (bounds some? lo hi))]
                             [number? (type-props :number false)])
                  :boolean [:boolean (type-props :boolean coerce?)]
                  :array   [:sequential (merge (type-props :array coerce?)
                                               (bounds integral? (g :minItems) (g :maxItems)))
                            (let [items (g :items)]
                              (if items (fragment->malli items opts) :any))]
                  :object  (object-schema fragment opts)
                  ;; 未知类型：不猜校验；强转模式下给宿主注册的 decoder 一个挂点（TS-13）
                  (if-let [ck (and coerce? (custom-kind fragment))]
                    [:any {::kind ck :decode/tool (fn [v] (decode-tool-value ck v))}]
                    :any))
           extra (cond-> []
                   (enum-schema (g :enum)) (conj (enum-schema (g :enum)))
                   (= kind :string) (into (keep identity [(pattern-schema (g :pattern))]))
                   (and (some? lo) (not coerce?)) (conj (constraint :>= (str "应 ≥ " lo) lo))
                   (and (some? hi) (not coerce?)) (conj (constraint :<= (str "应 ≤ " hi) hi))
                   (some? xlo) (conj (constraint :> (str "应 > " xlo) xlo))
                   (some? xhi) (conj (constraint :< (str "应 < " xhi) xhi)))]
       (if (seq extra)
         (into [:and base] extra)
         base)))))

;;; ============================================================
;;; 参数声明 → Malli schema
;;; ============================================================

(defn params->malli-schema
  "参数声明（`tool/parse-param` 的输出）→ Malli schema（整个 args 的 map schema）。

   带 `:default` 的参数是**可选条目**（缺省值在校验前补上，见 `check-args`）；
   其余是必需条目——缺参即 `缺少必需参数: <name>`。

   约束从 `:constraints` 读（JSON Schema 关键字，camelCase）。与 `params->json-schema`
   吃同一份 `parsed-params`——I-1 由构造保证。类型节点挂 `:decode/tool`（I-7），
   用 `tool-transformer` 解码后再校验。"
  [parsed-params]
  (into [:map {:error/message "参数应为对象" ::kind :object}]
        (map (fn [{:keys [name required constraints type]}]
               (let [k (keyword (clojure.core/name name))
                     ;; 类型 + 约束拼成一个片段，交给 fragment->malli——
                     ;; 与嵌套属性走**同一条**投影路径，避免两处各写一份类型映射
                     schema (fragment->malli (cond-> {:type type}
                                               (seq constraints) (merge constraints))
                                             {:coerce? true})]
                 (if required
                   [k schema]
                   [k {:optional true} schema])))
             parsed-params)))

(defn compose-schema
  "生成的运行时 schema 与作者 `:args-schema` 合成（§3.4）：`[:and 生成 作者]`。

   交集语义：作者 schema 不能放宽声明里的约束（与 0.x 的 AND 行为一致）。
   无作者 schema 时原样返回生成 schema。"
  [generated author]
  (if (nil? author)
    generated
    [:and generated author]))

;;; ============================================================
;;; 参数归一（强转之前）
;;; ============================================================

(defn normalize-args
  "参数 → 校验用的形状：各层 map 的字符串键转成 keyword（与 schema 一致），
   `java.util.List`（Java 互操作 / 别的 JSON 库）转成 vector，`java.util.Map` 转成 Clojure map。
   值本身不动。provider 解析出的参数本来就是这个形状，这里是给 MCP / 内联 / 别处直接调用的入口兜底。"
  [x]
  (cond
    (map? x) (persistent! (reduce-kv (fn [m k v] (assoc! m (->key k) (normalize-args v))) (transient {}) x))
    (instance? java.util.Map x) (normalize-args (into {} x))
    (vector? x) (mapv normalize-args x)
    (or (sequential? x) (instance? java.util.List x)) (mapv normalize-args x)
    :else x))

(defn strip-optional-nils
  "按 JSON Schema 去掉**可选**属性上的 `nil`（任意层：嵌套对象、数组条目里的对象）。

   模型给可选参数 `null` ≙ 没给（designs/tool-schema-wire.md §2）：strict 方言把可选属性改成了可空，
   模型会老实地给 `null`——工具体 / MCP server 不该看到这些 `null`（server 自己按原 schema 校验，`null` 会被拒）。
   必需属性上的 `nil`、schema 没声明的键都原样留着（前者交给校验报错，后者是「未知键保留」）。
   键形不改（string / keyword 键都认）。schema 不是对象 ⇒ 原样返回。"
  [schema x]
  (cond
    (and (map? x) (map? schema) (map? (frag-get schema :properties)))
    (let [props (frag-get schema :properties)
          req (let [r (frag-get schema :required)] (set (map key-str (if (sequential? r) r []))))
          prop (fn [k] (if-let [e (find props k)]
                         (val e)
                         (get props (if (keyword? k) (key-str k) (keyword (str k))))))]
      (reduce-kv (fn [acc k v]
                   (let [ps (prop k)]
                     (cond
                       (nil? ps) acc
                       (nil? v) (if (contains? req (key-str k)) acc (dissoc acc k))
                       :else (let [v' (strip-optional-nils ps v)]
                               (if (identical? v v') acc (assoc acc k v'))))))
                 x
                 x))

    (and (vector? x) (map? schema) (map? (frag-get schema :items)))
    (let [items (frag-get schema :items)]
      (mapv #(strip-optional-nils items %) x))

    :else x))

(defn- param-key
  "参数键归一：keyword / 字符串 → keyword（未知键原样保留）。"
  [k]
  (if (keyword? k) (keyword (clojure.core/name k)) (keyword (str k))))

(defn- prepare-args
  "顶层归一（强转之前）：已声明参数的字符串键 → keyword、值经 `normalize-args`（嵌套字符串键 / List）；
   **nil 视同未给**（丢掉，之后补默认值 / 报缺参）；未知键原样保留（键形也不动）。
   同一参数既有 keyword 键又有字符串键 ⇒ keyword 键优先。"
  [parsed-params args]
  (let [known (into #{} (map #(param-key (:name %))) parsed-params)]
    (reduce (fn [acc [k v]]
              (let [pk (param-key k)]
                (cond
                  (not (contains? known pk)) (assoc acc k v)
                  (and (not (keyword? k)) (contains? args pk)) acc
                  (nil? v) acc
                  :else (assoc acc pk (normalize-args v)))))
            {}
            (or args {}))))

;;; ============================================================
;;; 错误先是数据：problems（TS-11）
;;; ============================================================

(def problem-types
  "problem 的 `:type`（命名空间关键字）：
   - `::tool/missing-key` 缺必需参数；`::tool/extra-key` closed 对象多了键；
   - `::tool/type` 类型不符（强转族里是「转不了」）；强转族的细分原因：`::tool/too-long`（数字串超长）、
     `::tool/exp-range`（指数越界）、`::tool/unsafe-float`（浮点超过 2^53）、`::tool/overflow`（超出 64 位）、
     `::tool/out-of-range`（超出浮点范围）；
   - `::tool/constraint` 声明里的约束（Malli 内建：边界 / 长度 / 元素数 / 正则 / 枚举）；
   - `::tool/author` 作者 `:args-schema` 报的（消息回落 Malli 英文原文）。"
  #{::tool/missing-key ::tool/extra-key ::tool/type ::tool/too-long ::tool/exp-range
    ::tool/unsafe-float ::tool/overflow ::tool/out-of-range ::tool/constraint ::tool/author})

(def ^:private type-problem?
  #{::tool/type ::tool/too-long ::tool/exp-range ::tool/unsafe-float ::tool/overflow ::tool/out-of-range})

(def ^:private max-value-chars
  "错误行里回显的值最多多少字：模型可能把整篇文件内容塞进类型错的参数，原样 pr-str 会把几十 KB 灌回上下文。"
  200)

(defn- value-path->str
  "Malli explain 的 `:in`（值路径，如 `[:opts :tags 0]`）→ `opts.tags[0]`。

   用 `:in` 而不是 `:path`：后者是 schema 路径，`[:and …]` 的分支序号会混进来
   （`[:city 1]`），模型看了莫名其妙。"
  [in]
  (reduce (fn [acc p]
            (let [seg (if (keyword? p) (key-str p) (str p))]   ;; 带 `/` 的属性名取全名（name 只剩后半段）
              (cond
                (integer? p) (str acc "[" p "]")
                (str/blank? acc) seg
                :else (str acc "." seg))))
          ""
          in))

(defn- with-value
  "problem 的 `:value`：原值；`pr-str` 超过 200 字 ⇒ 换成截断后的文本并标 `:truncated? true`
   （与错误行里回显的那段逐字相同）。"
  [problem v]
  (let [s (pr-str v)]
    (if (> (count s) max-value-chars)
      (assoc problem
             :value (str (subs s 0 max-value-chars) "…（共 " (count s) " 字）")
             :truncated? true)
      (assoc problem :value v))))

(defn- error->problem
  "一条 Malli explain 错误 → problem（内部还带 `::coercion?`：强转族节点上的类型错）。"
  [{:keys [type in value schema] :as e}]
  (let [p (m/properties schema)
        kind (::kind p)
        coerce? (boolean (::coerce p))
        ptype (cond
                (= type ::m/missing-key) ::tool/missing-key
                (= type ::m/extra-key) ::tool/extra-key
                kind (if (kind-ok? kind coerce? value)
                       ::tool/constraint
                       (type-reason kind coerce? value))
                (::constraint p) ::tool/constraint
                :else ::tool/author)]
    (with-value {:path (vec in)
                 :in-str (value-path->str in)
                 :type ptype
                 :message (case ptype
                            ::tool/missing-key "缺少必需参数"
                            ::tool/extra-key "多余参数"
                            (me/error-message e))
                 ::coercion? (boolean (and coerce? (coercing-kinds kind) (type-problem? ptype)))}
                value)))

(defn problem->line
  "problem → 一行人话：`path: 消息（实为 值）`；缺参固定 `缺少必需参数: path`、多余键固定 `多余参数: path`；
   路径为空（整个参数）写「参数」。值为 nil 不带「（实为 …）」。"
  ^String [{:keys [type in-str message value truncated?]}]
  (case type
    ::tool/missing-key (str "缺少必需参数: " in-str)
    ::tool/extra-key (str "多余参数: " in-str)
    (str (if (str/blank? in-str) "参数" in-str) ": " message
         (when (some? value)
           (str "（实为 " (if truncated? value (pr-str value)) "）")))))

(defn- distinct-by-line [problems]
  (let [seen (volatile! #{})]
    (filterv (fn [p] (let [l (problem->line p)]
                       (when-not (contains? @seen l)
                         (vswap! seen conj l)
                         true)))
             problems)))

(defn- problems*
  "explain → problem 列表（带内部 `::coercion?`）：
   - 同一路径已有类型错 ⇒ 去掉同一路径上的约束错（类型都不对，比边界没有意义——L-1）；
   - 同一行只留一条（`[:and …]` 会对同一个值报多条）。"
  [explain]
  (let [ps (mapv error->problem (:errors explain))
        typed (into #{} (comp (filter (comp type-problem? :type)) (map :path)) ps)]
    (->> ps
         (remove #(and (= ::tool/constraint (:type %)) (contains? typed (:path %))))
         (distinct-by-line))))

(defn- public-problem [p]
  (dissoc p ::coercion?))

(defn explain->problems
  "Malli explain 结果 → problem 向量（**错误先是数据**，I-8）：

       [{:path [:opts :tags 0]          ;; 值路径（Malli 的 :in）
         :in-str \"opts.tags[0]\"         ;; 渲染好的路径
         :type :im.ttalk.agent.tool/type ;; 见 problem-types
         :value 1                        ;; 原值（pr-str 超 200 字 ⇒ 截断文本 + :truncated? true）
         :message \"应为字符串\"}]          ;; 随 schema 走的消息（作者 schema 回落 Malli 英文）

   `opts`：`{:coercion-first? true}` ⇒ 有强转失败（强转族节点上的类型错，任一层）时只报它们——
   「应为整数（实为 \"3.5\"）」这种边界错误更精确，不与其它错误混报（deftool 调用路径用）。"
  ([explain] (explain->problems explain nil))
  ([explain {:keys [coercion-first?]}]
   (let [ps (problems* explain)
         ps (if (and coercion-first? (some ::coercion? ps)) (filterv ::coercion? ps) ps)]
     (mapv public-problem ps))))

(defn explain->lines
  "Malli explain 结果 → 每处一行：`path: 消息（实为 值）`——由 `explain->problems` 派生，一一对应。

   - 缺参固定 `缺少必需参数: path`（Malli 的 missing-key 错误）；
   - 多余键固定 `多余参数: path`（closed map 的 extra-key 错误）；
   - 其余逐条用 `me/error-message` 取人话——**错误消息随 schema 走**
     （生成器挂的中文消息原样透出，作者 schema 回落 Malli 英文）；
   - 同一路径同一句只留一条（`[:and …]` 会对同一个值报多条）。"
  [explain]
  (mapv problem->line (explain->problems explain)))

;;; ============================================================
;;; 调用前的整条路径：归一 → 强转（decode）→ 补默认值 → 校验（I-7）
;;; ============================================================

(defn check-args
  "deftool 工具调用前的整条路径（`tool/validate-args` / `tool/invoke` 用；各件都在**加载期**编译好）：

   1. 顶层归一（已声明参数的字符串键 → keyword、嵌套字符串键 / List 归一、nil 视同未给、未知键保留）；
   2. 嵌套层去掉可选属性上的 nil（`strip-optional-nils`，`input-schema` 是 wire 侧的 JSON Schema）；
   3. `decoder`（`m/decoder` + `tool-transformer`）强转——顶层与嵌套；
   4. 补默认值（同样过 decoder：`:number` 的默认值 `2` 也是 2.0），`validator` 校验；
   5. 不合 ⇒ `explainer` → problems（有强转失败时只报它们）→ 字符串行。

   返回 `{:valid bool :errors [行] :problems [problem] :args 强转后的参数（不含默认值）}`。"
  [{:keys [params input-schema decoder validator explainer defaults]} args]
  (let [decode (or decoder identity)
        args (->> (prepare-args params args)
                  (strip-optional-nils input-schema)
                  (decode))
        ;; `:default nil` 是「可选、但无默认值」的惯用写法——nil 默认值不参与 merge
        defaults (into {} (remove (comp nil? val)) defaults)
        effective (merge (decode defaults) args)]
    (if (validator effective)
      {:valid true :errors [] :problems [] :args args}
      (let [ps (explain->problems (explainer effective) {:coercion-first? true})]
        {:valid false :errors (mapv problem->line ps) :problems ps :args args}))))

(defn coerce-args
  "参数声明 + 模型给的 args → 强转后的 args（走与 deftool 同一条 schema 路径，顶层与嵌套都强转）。

   规则（§3.2，规则表见 feedbacks/2026-12-14-coercion-integer-forms.md）：
   - `:int` 收整数 / `\"3\"` / `\"3.0\"` / `\"1e3\"`，转 long；`:number` 收数字 / `\"3.5\"`，
     转 double；`:boolean` 收 `true` / `\"true\"`；`:string` 不转数字；
   - **nil 视同未给**（可选参数给 null → 取默认值 / 缺省）；
   - **未知键保留**（不报错，也不丢）；
   - 已知参数的字符串键归一为 keyword。

   只报强转失败（约束、缺参等留给校验）。返回 {:args 强转后的 map（去掉强转失败的参数） :errors 错误行向量
   :failed 强转失败的顶层参数名集合}。每次调用都编译 schema——调用路径用的是加载期编译好的 `check-args`。"
  [parsed-params args]
  (let [schema (params->malli-schema parsed-params)
        decoded ((m/decoder schema tool-transformer) (prepare-args parsed-params args))
        ps (->> (problems* (m/explain schema decoded)) (filterv ::coercion?))
        failed (into #{} (map (comp first :path)) ps)]
    {:args (apply dissoc decoded failed)
     :errors (mapv (comp problem->line public-problem) ps)
     :failed failed}))

;;; ============================================================
;;; 外来 JSON Schema：fail-open 编译桥（TS-04）
;;; ============================================================

(defn json-schema->malli
  "外来 JSON Schema（MCP / 内联工具，字符串键或 keyword 键都认）→ Malli schema。

   **fail-open（I-4）**：宁可漏校验，不可误拒合法调用。**只校验不强转**（不挂 `:decode/tool`）。
   - 认识的关键字（type / enum / const? / pattern / 数值与长度边界 / items /
     properties / required / additionalProperties）编译进 Malli；
   - 不认识的构造（`$ref` / `anyOf` / `oneOf` / `allOf` / `format` /
     `patternProperties` …）**只忽略、不猜**——若节点除它们外别无内容，降级为 `:any`；
   - 根不是 object、或编译抛任何异常 → 返回 nil（**该工具不校验**，不炸装配期）。

   为什么不做「更完整」的转换：JSON Schema 的方言是无底洞，近似猜测必然产生
   假阳性（拒掉合法调用）——对第三方 schema，假阳性远比假阴性严重。"
  [schema]
  (try
    (when (and (map? schema)
               ;; 只桥根为 object 的 schema：工具参数恒为对象，其余形状不猜
               (or (= "object" (frag-get schema :type))
                   (= :object (frag-get schema :type))
                   (some? (frag-get schema :properties))))
      (let [s (fragment->malli schema)]
        ;; 强制编译：非法 schema（坏正则等）在此抛，被外层 catch 收敛为 nil
        (m/validator s)
        s))
    (catch Throwable _
      nil)))
