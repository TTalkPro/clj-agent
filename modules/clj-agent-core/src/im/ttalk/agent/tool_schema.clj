(ns im.ttalk.agent.tool-schema
  "工具参数 schema 的运行时投影：参数声明 → Malli schema（见 docs/tool-schema-design.md §3）

   **为什么是这一层**：声明是唯一事实源，运行时校验只走 Malli 一个引擎（I-2）。
   wire 侧（发给模型的 JSON Schema）仍由 `tool/params->json-schema` 手写投影
   （保序、description 不退化）——两处投影共用同一份 `parsed-params`，故不会漂移。

   本 ns 提供三件事：

   1. `params->malli-schema`：把参数声明投影成 Malli schema（类型 + `:enum` /
      `:minimum` / `:pattern` / 长度·元素数 / 嵌套 `:properties` / `:items` /
      `:additional-properties`）；
   2. `coerce-args`：**边界强转**（§3.2）——模型给的 `\"3\"` 在进入工具体之前
      转成 `3`。只转顶层；nil 视同未给；未知键保留；字符串键的已知参数归一为 keyword；
   3. `explain->lines`：Malli explain → 一行一处的人话（路径 + 期望 + 实值）；
   4. `json-schema->malli`：**外来** JSON Schema（MCP / 内联工具）的 fail-open 编译桥——
      认识的关键字进 Malli，不认识的构造降级为 `:any`，编译失败返回 nil（不抛）。

   **键形一律 keyword**：外来 schema 的属性名编成 keyword 键，校验前参数经 `normalize-args`
   把各层 map 的字符串键也转成 keyword、`java.util.List` 转成 vector——MCP 的 `inputSchema`
   是字符串键（transport 不 keyword 化），而 provider 解析出的参数是 keyword 键（`parse-string … true`），
   两边任何一边不归一都会把必需参数全报成缺失（2026-12-13 观澜实测：MCP 工具一律「缺少必需参数」）。

   错误消息**随 schema 走**（Malli 的 `:error/message`）：生成器把中文消息挂在
   生成的 schema 上，作者自己写的 `:args-schema` 回落 Malli 英文原文——声明权归作者。"
  (:require [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]))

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

;;; ============================================================
;;; 约束 → Malli schema 片段
;;; ============================================================

;;; ============================================================
;;; 数值工具
;;; ============================================================

(defn- integral?
  "值是不是整数（不论类型）：long / BigInteger / BigInt / 整数值的浮点（3.0）。
   NaN / 无穷不算。JSON 解析器遇到超出 long 的整数会给 BigInteger，malli 的 `:int` 只认定长整数，
   直接用它会误拒（MCP 第三方 schema 违背 fail-open）。"
  [v]
  (cond
    (integer? v) true
    (and (number? v) (not (ratio? v)))
    (let [d (double v)]
      (and (not (Double/isNaN d)) (not (Double/isInfinite d)) (== d (Math/floor d))))
    :else false))

(defn- num-eq?
  "枚举比较：两边都是数字 ⇒ 按数值（`1` 与 `1.0` 相等）；否则 `=`。"
  [a b]
  (if (and (number? a) (number? b)) (== a b) (= a b)))

(defn- length-schema
  "长度约束（minLength / maxLength）→ `:fn` schema。

   不用 `[:string {:min n}]`：那会把「类型错」也报成「长度不足」。"
  [min-len max-len]
  (let [min-len (when (integral? min-len) min-len)
        max-len (when (integral? max-len) max-len)]
  (cond-> []
    (some? min-len) (conj [:fn {:error/message (str "长度应 ≥ " min-len)}
                            (fn [v] (or (not (string? v)) (>= (count v) min-len)))])
    (some? max-len) (conj [:fn {:error/message (str "长度应 ≤ " max-len)}
                            (fn [v] (or (not (string? v)) (<= (count v) max-len)))]))))

(defn- items-schema
  "元素数约束（minItems / maxItems）→ `:fn` schema。"
  [min-items max-items]
  (let [min-items (when (integral? min-items) min-items)
        max-items (when (integral? max-items) max-items)]
  (cond-> []
    (some? min-items) (conj [:fn {:error/message (str "元素数应 ≥ " min-items)}
                              (fn [v] (or (not (sequential? v)) (>= (count v) min-items)))])
    (some? max-items) (conj [:fn {:error/message (str "元素数应 ≤ " max-items)}
                              (fn [v] (or (not (sequential? v)) (<= (count v) max-items)))]))))

(defn- numeric-schema
  "数值边界 → 比较 schema。消息是中文，且**只作用于数值**（L-1 的教训：
   边界必须作用在解析后的值上，不能与类型检查混在一个 schema 里）。

   用 `:fn` 而不是 `[:>= n]`：顶层参数虽已强转，但**嵌套**属性不做深转（§7 R-4）——
   `[:>= 1]` 拿字符串比较会抛 ClassCastException，`:fn` 先判 `number?` 即安全降级
   （类型错由类型 schema 报，边界 schema 不添乱）。"
  [min-v max-v x-min-v x-max-v]
  ;; 约束值本身不是数字（畸形 / 方言不同）⇒ 忽略这一条，⛔ 拿它比较（fail-open）
  (let [num (fn [x] (when (number? x) x))
        min-v (num min-v) max-v (num max-v) x-min-v (num x-min-v) x-max-v (num x-max-v)]
  (cond-> []
    (some? min-v)   (conj [:fn {:error/message (str "应 ≥ " min-v)}
                            (fn [v] (or (not (number? v)) (>= v min-v)))])
    (some? max-v)   (conj [:fn {:error/message (str "应 ≤ " max-v)}
                            (fn [v] (or (not (number? v)) (<= v max-v)))])
    (some? x-min-v) (conj [:fn {:error/message (str "应 > " x-min-v)}
                            (fn [v] (or (not (number? v)) (> v x-min-v)))])
    (some? x-max-v) (conj [:fn {:error/message (str "应 < " x-max-v)}
                            (fn [v] (or (not (number? v)) (< v x-max-v)))]))))

(defn- enum-schema
  "枚举约束 → 值集合判定。数字按数值比（`enum [1 2]` 收 `1.0`：JSON 里 1 与 1.0 是同一个数，
   Clojure 的 `=` 却不等，用 `[:enum]` 会误拒）。"
  [values]
  (when (and (sequential? values) (seq values))
    (let [vs (vec values)]
      [:fn {:error/message "应为枚举值之一"}
       (fn [v] (boolean (some #(num-eq? % v) vs)))])))

(defn- pattern-schema
  "正则约束 → `:re` schema。非法正则**加载期**抛（fail fast）。"
  [pattern]
  (when (string? pattern)
    [:re {:error/message (str "应匹配 /" pattern "/")}
     (re-pattern pattern)]))

(defn- constraint-schemas
  "约束（JSON Schema 关键字）→ 一组 Malli schema（与类型 schema 用 `[:and]` 合成）。

   按 kind 挑可用的约束：`:pattern` / 长度只对字符串，数值边界只对数字，
   元素数只对数组——JSON Schema 的语义也是如此（对不上类型的约束不生效）。"
  [kind constraints]
  (let [g (fn [k] (frag-get constraints k))]
    (cond-> []
      (enum-schema (g :enum)) (conj (enum-schema (g :enum)))
      (= kind :string) (into (concat
                              (when-let [s (pattern-schema (g :pattern))] [s])
                              (length-schema (g :minLength) (g :maxLength))))
      (contains? #{:int :number} kind)
      (into (let [xmin (g :exclusiveMinimum) xmax (g :exclusiveMaximum)]
              ;; draft-4：exclusiveMinimum / exclusiveMaximum 是**布尔**，修饰同侧的 minimum / maximum；
              ;; draft-6 起才是数字。布尔 true ⇒ 那一侧改成开区间；false ⇒ 闭区间照旧
              ;; （原来把 true 当数字比，任何值都报「应 > true」——全拒）
              (numeric-schema (when-not (true? xmin) (g :minimum))
                              (when-not (true? xmax) (g :maximum))
                              (cond (number? xmin) xmin (true? xmin) (g :minimum))
                              (cond (number? xmax) xmax (true? xmax) (g :maximum)))))
      (= kind :array) (into (items-schema (g :minItems) (g :maxItems))))))

;;; ============================================================
;;; 片段 → Malli schema
;;; ============================================================

(declare fragment->malli)

(defn- key-str
  "属性名 → 字符串（keyword 取全名，含 `/`；required 里写的是这份）。"
  ^String [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

(defn- ->key
  "属性名 → keyword 键（与 `normalize-args` 同一种转法）。"
  [k]
  (if (keyword? k) k (keyword (str k))))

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

(defn- object-schema
  "对象片段 → `[:map …]` schema。

   `:additionalProperties false` → `{:closed true}`（多一个键即错）。
   `:required` 里的键是必需条目，其余是可选条目（`[:k {:optional true} schema]`）。"
  [fragment]
  (let [props (let [p (frag-get fragment :properties)] (if (map? p) p {}))
        required (let [r (frag-get fragment :required)]
                   (set (map key-str (if (sequential? r) r []))))
        closed? (= false (frag-get fragment :additionalProperties))
        entries (mapv (fn [[k v]]
                        ;; 键形**一律 keyword**（见 ns 头）：参数在校验前经 `normalize-args` 同样归一
                        (let [kk (->key k)]
                          (if (contains? required (key-str k))
                            [kk (fragment->malli v)]
                            ;; 可选属性给 null ≙ 没给（模型常给可选参数填 null；deftool 顶层的强转也是这么认的）
                            [kk {:optional true} [:maybe (fragment->malli v)]])))
                      props)]
    (into [:map (cond-> {:error/message "应为对象"}
                 closed? (assoc :closed true))]
          entries)))

(defn fragment->malli
  "JSON Schema 片段 → Malli schema（嵌套 `:properties` / `:items` 用）。

   只认声明里真有的关键字（type / enum / pattern / 数值与长度边界 / items /
   properties / required / additionalProperties）——外来 schema 的「不认识的
   构造降级为 `:any`」是 fail-open 桥（TS-04）的职责，不在这里偷偷做。"
  [fragment]
  (if-not (map? fragment)
    :any
    (let [kind (frag-kind fragment)
          base (case kind
                 :string  [:string {:error/message "应为字符串"}]
                 :int     [:fn {:error/message "应为整数"} integral?]
                 :number  [:fn {:error/message "应为数字"} number?]
                 :boolean [:boolean {:error/message "应为布尔值"}]
                 :array   [:sequential {:error/message "应为数组"}
                            (let [items (frag-get fragment :items)]
                              (if items (fragment->malli items) :any))]
                 :object  (object-schema fragment)
                 nil      :any)
          extra (constraint-schemas kind fragment)]
      (if (seq extra)
        (into [:and] (cons base extra))
        base))))

;;; ============================================================
;;; 参数声明 → Malli schema
;;; ============================================================

(defn params->malli-schema
  "参数声明（`tool/parse-param` 的输出）→ Malli schema（整个 args 的 map schema）。

   带 `:default` 的参数是**可选条目**（缺省值在校验前补上，见 `tool/with-defaults`）；
   其余是必需条目——缺参即 `缺少必需参数: <name>`。

   约束从 `:constraints` 读（JSON Schema 关键字，camelCase）。与 `params->json-schema`
   吃同一份 `parsed-params`——I-1 由构造保证。"
  [parsed-params]
  (into [:map {:error/message "参数应为对象"}]
        (map (fn [{:keys [name required constraints type]}]
               (let [k (keyword (clojure.core/name name))
                     ;; 类型 + 约束拼成一个片段，交给 fragment->malli——
                     ;; 与嵌套属性走**同一条**投影路径，避免两处各写一份类型映射
                     schema (fragment->malli (cond-> {:type type}
                                       (seq constraints) (merge constraints)))]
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
;;; 错误行里的值
;;; ============================================================

(def ^:private max-value-chars
  "错误行里回显的值最多多少字：模型可能把整篇文件内容塞进类型错的参数，原样 pr-str 会把几十 KB 灌回上下文。"
  200)

(defn- value-str
  "值 → 错误行里的 `pr-str`，过长截断。"
  ^String [v]
  (let [s (pr-str v)]
    (if (> (count s) max-value-chars)
      (str (subs s 0 max-value-chars) "…（共 " (count s) " 字）")
      s)))

;;; ============================================================
;;; 边界强转（§3.2）
;;; ============================================================

(defn- long-or-nil
  "整数值的数 → long；超出 64 位范围 ⇒ nil（`long` 对越界的 BigInteger / 1e20 抛 IllegalArgumentException，
   而强转跑在 `tool/invoke` 的 try 之外，原来会把 Java 原文「Value out of range for long」甩给调用方）。"
  [v]
  (try (long v) (catch IllegalArgumentException _ nil)))

(defn- coerce-int
  "整数值 → long。接受整数、整数值浮点、数字字符串（\"3\" / \"3.0\"）；
   拒绝 \"3.5\" / \"abc\" / 3.5 / 超出 64 位范围的整数（返回 nil = 不可强转）。"
  [v]
  (cond
    (integer? v) (long-or-nil v)
    (and (number? v) (integral? v)) (long-or-nil v)
    (string? v) (let [s (str/trim v)]
                  (try
                    (if (str/includes? s ".")
                      (let [d (Double/parseDouble s)]
                        (when (== d (Math/floor d)) (long d)))
                      (Long/parseLong s))
                    (catch Exception _ nil)))
    :else nil))

(defn- coerce-number
  "数值 → double。接受数字与数字字符串；拒绝 \"abc\"。"
  [v]
  (cond
    (number? v) (double v)
    (string? v) (try
                  (let [d (Double/parseDouble (str/trim v))]
                    (when (and (not (Double/isInfinite d)) (not (Double/isNaN d))) d))
                  (catch Exception _ nil))
    :else nil))

(defn- coerce-boolean
  "布尔值 → boolean。接受 true/false 与 \"true\"/\"false\"；拒绝 \"maybe\" / 1。"
  [v]
  (cond
    (boolean? v) v
    (string? v) (case (str/lower-case (str/trim v))
                  "true" true
                  "false" false
                  nil)
    :else nil))

(defn- coerce-value
  "按声明类型强转单个值 → [ok? coerced]。

   `:string` **不转数字**（声明是 string 就是 string；数字留给 schema 报「应为字符串」）。
   数组 / 对象不转（只转顶层，见 §3.2）。"
  [kind v]
  (case kind
    :int     (if-let [n (coerce-int v)] [true n] [false nil])
    :number  (if-let [n (coerce-number v)] [true n] [false nil])
    :boolean (if (some? (coerce-boolean v)) [true (coerce-boolean v)] [false nil])
    [true v]))

(defn- int-overflow?
  "强转失败的 `:int` 值是不是「是整数、只是超出 64 位」（报更准的错）。"
  [v]
  (boolean (or (and (number? v) (integral? v))
               (and (string? v) (re-matches #"\s*[+-]?\d+(\.0*)?\s*" v)))))

(defn- coerce-error
  "强转失败那一行。"
  [k kind v]
  (str (clojure.core/name k) ": "
       (if (and (= kind :int) (int-overflow? v)) "超出 64 位整数范围" (str "应为" (kind-label kind)))
       "（实为 " (value-str v) "）"))

(defn- param-key
  "参数键归一：keyword / 字符串 → keyword（未知键原样保留）。"
  [k]
  (if (keyword? k) (keyword (clojure.core/name k)) (keyword (str k))))

(defn coerce-args
  "参数声明 + 模型给的 args → 强转后的 args（**顶层**）。

   规则（§3.2）：
   - `:int` 收整数 / `\"3\"` / `\"3.0\"`，转 long；`:number` 收数字 / `\"3.5\"`，
     转 double；`:boolean` 收 `true` / `\"true\"`；`:string` 不转数字；
   - **nil 视同未给**（可选参数给 null → 取默认值 / 缺省）；
   - **未知键保留**（不报错，也不丢）；
   - 已知参数的字符串键归一为 keyword；
   - 只转顶层参数：嵌套对象 / 数组内部不做深转（§7 R-4）。

   返回 {:args 强转后的 map :errors 错误行向量 :failed 强转失败的参数名集合}"
  [parsed-params args]
  (let [args (or args {})
        known (into {} (map (fn [p] [(param-key (:name p)) p]) parsed-params))
        known? (fn [k] (contains? known (param-key k)))
        ;; 未知键：原样保留（键形也不动）
        unknown (into {} (remove (fn [[k _]] (known? k)) args))
        errors (volatile! [])
        failed (volatile! #{})
        coerced
        (reduce (fn [acc [k p]]
                  (let [kind (get decl-type->kind (:type p))
                        v (cond
                            (contains? args k) (get args k)
                            (contains? args (clojure.core/name k)) (get args (clojure.core/name k))
                            :else ::missing)]
                    (cond
                      (= v ::missing) acc
                      (nil? v) acc                       ;; nil 视同未给
                      :else
                      (let [[ok? cv] (coerce-value kind v)]
                        (if ok?
                          (assoc acc k cv)
                          (do
                            (vswap! failed conj k)
                            (vswap! errors conj (coerce-error k kind v))
                            acc))))))
                {}
                known)
        args-out (merge unknown coerced)]
    {:args args-out :errors @errors :failed @failed}))

;;; ============================================================
;;; 错误消息格式化
;;; ============================================================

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

(defn explain->lines
  "Malli explain 结果 → 每处一行：`path: 消息（实为 值）`。

   - 缺参固定 `缺少必需参数: path`（Malli 的 missing-key 错误）；
   - 多余键固定 `多余参数: path`（closed map 的 extra-key 错误）；
   - 其余逐条用 `me/error-message` 取人话——**错误消息随 schema 走**
     （生成器挂的中文消息原样透出，作者 schema 回落 Malli 英文）；
   - 同一路径同一句只留一条（`[:and …]` 会对同一个值报多条）。"
  [explain]
  (->> (:errors explain)
       (map (fn [{:keys [type in value] :as e}]
              (let [path  (value-path->str in)
                    where (if (str/blank? path) "参数" path)]
                (case type
                  :malli.core/missing-key (str "缺少必需参数: " path)
                  :malli.core/extra-key   (str "多余参数: " path)
                  (str where ": " (me/error-message e)
                       (when (some? value) (str "（实为 " (value-str value) "）")))))))
       (distinct)
       (vec)))

;;; ============================================================
;;; 外来 JSON Schema：fail-open 编译桥（TS-04）
;;; ============================================================

(defn json-schema->malli
  "外来 JSON Schema（MCP / 内联工具，字符串键或 keyword 键都认）→ Malli schema。

   **fail-open（I-4）**：宁可漏校验，不可误拒合法调用。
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
