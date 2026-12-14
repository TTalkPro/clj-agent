(ns im.ttalk.agent.tool-dialect
  "wire 方言层：把同一份 JSON Schema 投影成 provider 方言（**纯函数，JSON → JSON**）。

   设计（`docs/tool-schema-design.md` §4，`designs/tool-schema-wire.md` §1～§3）：
   - **I-3**：方言变换是纯函数，不参与校验——校验永远走 Malli（`im.ttalk.agent.tool-schema`），
     **永远按原 schema**：方言删掉的约束（挪进 description 的那些）运行时照样校验；
   - wire schema 仍由参数声明手写投影（保序、description 不退化），**不用** Malli 生成
     （V-5：`:and` → `allOf` 嵌套、description 退化）；
   - **加固**（照 OpenAI `strict_schema.py`）：节点预算 100000 / 深度上限 100，
     专门防第三方（MCP）schema 的 `$ref` 扇出与深嵌套——这是外部输入的基本卫生（L-3）。
   - 遍历**认 schema 结构**：只进子 schema 的位置（`properties` 的值、`items`、`anyOf` 的元素……），
     不把属性表、`enum` 值当 schema——名叫 `type` / `properties` 的参数不会被误认成关键字。

   四个 profile：
   - `:default`——类 Claude 宽方言（现状），原样返回；
   - `:openai-strict`——`additionalProperties:false` 铺满、`required` = 全部键，
     **原来可选的属性改可空**（`type` 并 `\"null\"`、`enum` 加 `null`、`const` → `anyOf [{const} {type null}]`、
     只有 `anyOf` 的加 `{type null}` 分支）；`oneOf → anyOf`、`allOf` 就地合并、`$ref` unravel（递归即报错）；
     OpenAI 不支持的关键字（`not`、`if/then/else`、`dependent*`、`patternProperties`、`unevaluated*`、
     允许表外的 `format`）删掉、写进该节点 description（`约束：{…}`）；**open object 报错**；
   - `:anthropic-strict`——`additionalProperties:false` 铺满（open object 报错），**required 不动、可选不改可空**；
     Anthropic 不支持的约束（数值边界、长度、`minItems`/`maxItems` 非 0/1、`not`、`if/then/else`、`dependent*`、
     `patternProperties`、允许表外的 `format`、带反向引用 / 环视 / `\\b` / 大范围 `{n,m}` 的 `pattern`）挪进 description；
     `oneOf → anyOf`、`allOf` 合并、`$ref` 展开；递归 / 外部 `$ref`、与 `type`/`properties` 同层的 `anyOf`、
     复合值的 `enum`/`const` ⇒ 报错；
   - `:gemini`——`type` 大写、`[x \"null\"]` → `nullable: true`。

   用法：

   (require '[im.ttalk.agent.tool-dialect :as dialect])
   (dialect/transform {:type \"object\" :properties {:city {:type \"string\"}}}
                      :openai-strict)
   ;; => {:type \"object\"
   ;;     :properties {:city {:type [\"string\" \"null\"]}}
   ;;     :additionalProperties false
   ;;     :required [\"city\"]}

   超预算 / 超深度 / 递归 `$ref` / open object / 根不是对象 → 抛 ex-info（带 `:reason`），
   **方言本身不静默降级**——wire 契约被悄悄改写比报错更糟（R-5）。要「转不了就按非 strict 发」，
   用 `plan-strict`（provider 的 wire 层调它，见 I-6）。"
  (:require [clojure.string :as str]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 预算与读取（keyword / string 键都认）
;;; ============================================================

(def max-nodes
  "节点预算：防 `$ref` 扇出指数膨胀（DoS）。照抄 OpenAI `_MAX_SCHEMA_NODES`。"
  100000)

(def max-depth
  "深度上限：照抄 OpenAI `_MAX_SCHEMA_DEPTH`。"
  100)

(defn- lookup
  "按名字读键：keyword 优先，其次同名 string 键（MCP 的 schema 是字符串键）。"
  [m k]
  (when (map? m)
    (if-let [e (find m (keyword k))]
      (val e)
      (get m k))))

(defn- has?
  "按名字判断键在不在（两种键形都认；值为 nil 也算在）。"
  [m k]
  (and (map? m) (or (contains? m (keyword k)) (contains? m k))))

(defn- dissoc*
  "按名字删键（两种键形一起删）。"
  [m & ks]
  (reduce (fn [acc k]
            (cond-> acc
              (contains? acc (keyword k)) (dissoc (keyword k))
              (contains? acc k) (dissoc k)))
          m
          ks))

(defn- keyword-style?
  "这个 map 的键形：有 keyword 键就按 keyword 写，否则按 string 写（空 map 按 keyword）。"
  [m]
  (or (empty? m) (boolean (some keyword? (keys m)))))

(defn- key*
  "按 map 的键形造键。"
  [m k]
  (if (keyword-style? m) (keyword k) k))

(defn- key-name
  "属性名 → required 里的字符串（required 必须是字符串，与 params->json-schema 一致）。"
  [k]
  (if (keyword? k) (name k) (str k)))

(defn- type-name
  "`type` 的一个取值 → 字符串（string / keyword 都认；别的形状 ⇒ nil）。"
  [t]
  (cond (string? t) t (keyword? t) (name t) :else nil))

(defn- type-names
  "`type` → 字符串集合（单个 / 数组都认）。"
  [m]
  (let [t (lookup m "type")]
    (cond
      (sequential? t) (into #{} (keep type-name) t)
      (some? (type-name t)) #{(type-name t)}
      :else nil)))

(defn- type-value
  "读 `type`；`[x \"null\"]` 取非 null 那个。"
  [m]
  (let [t (lookup m "type")]
    (cond
      (sequential? t) (first (remove #(= "null" %) (keep type-name t)))
      :else (type-name t))))

(defn- fail!
  [reason msg data]
  (throw (ex-info msg (assoc data :reason reason))))

;; ex-info 工厂声明在文件底部（集中展示错误形态），这里先 declare 以便遍历函数引用
(declare fail:recursive-ref fail:missing-ref fail:malformed fail:open-object
         fail:root-not-object fail:unknown-profile fail:allof-conflict
         fail:anyof-sibling fail:compound-enum)

;;; ============================================================
;;; 极简 JSON 写出（description 里的 `约束：{…}` 用；core 不带 JSON 库）
;;; ============================================================

(defn- json-string
  ^String [^String s]
  (let [sb (StringBuilder. "\"")]
    (doseq [c s]
      (case c
        \" (.append sb "\\\"")
        \\ (.append sb "\\\\")
        \newline (.append sb "\\n")
        \return (.append sb "\\r")
        \tab (.append sb "\\t")
        (if (< (int c) 0x20)
          (.append sb (format "\\u%04x" (int c)))
          (.append sb c))))
    (.append sb "\"")
    (str sb)))

(defn- ->json
  "值 → JSON 文本（`{\"k\": v, …}` 带空格，与设计稿的示例同款）。"
  ^String [x]
  (cond
    (nil? x) "null"
    (boolean? x) (str x)
    (string? x) (json-string x)
    (keyword? x) (json-string (name x))
    (ratio? x) (str (double x))
    (number? x) (str x)
    (map? x) (str "{" (str/join ", " (map (fn [[k v]] (str (json-string (key-name k)) ": " (->json v))) x)) "}")
    (or (sequential? x) (set? x)) (str "[" (str/join ", " (map ->json x)) "]")
    :else (json-string (str x))))

(defn constraint-line
  "挪进 description 的约束行：`约束：{\"minimum\": 1, \"maxLength\": 20}`（键按原名、按节点里的顺序）。"
  [entries]
  (str "约束：" (->json (into (array-map) entries))))

;;; ============================================================
;;; schema 结构：哪些位置放的是子 schema
;;; ============================================================

(def ^:private schema-map-keys
  "值是「名字 → schema」表的关键字。"
  #{"properties" "patternProperties" "$defs" "definitions" "dependentSchemas"})

(def ^:private schema-vec-keys
  "值是 schema 数组的关键字。"
  #{"anyOf" "oneOf" "allOf" "prefixItems"})

(def ^:private schema-one-keys
  "值是单个 schema 的关键字（布尔 schema 原样留着）。"
  #{"additionalProperties" "additionalItems" "not" "if" "then" "else" "contains"
    "propertyNames" "unevaluatedProperties" "unevaluatedItems"})

(defn- map-children
  "对节点里每个子 schema 调 `(f child)`；`skip` 里的关键字不进。其余键原样（保 map 类型与键序）。"
  [m f skip]
  (reduce-kv
    (fn [acc k v]
      (let [kn (key-name k)]
        (cond
          (contains? skip kn) acc
          (and (contains? schema-map-keys kn) (map? v))
          (assoc acc k (reduce-kv (fn [pm pk pv] (assoc pm pk (f pv))) v v))
          (and (contains? schema-vec-keys kn) (sequential? v))
          (assoc acc k (mapv f v))
          (and (= kn "items") (sequential? v))
          (assoc acc k (mapv f v))
          (and (or (= kn "items") (contains? schema-one-keys kn)) (map? v))
          (assoc acc k (f v))
          :else acc)))
    m
    m))

(defn- children
  "节点的全部子 schema（统计用）。"
  [m]
  (when (map? m)
    (into []
          (mapcat (fn [[k v]]
                    (let [kn (key-name k)]
                      (cond
                        (and (contains? schema-map-keys kn) (map? v)) (vals v)
                        (and (or (contains? schema-vec-keys kn) (= kn "items")) (sequential? v)) v
                        (and (or (= kn "items") (contains? schema-one-keys kn)) (map? v)) [v]
                        :else nil))))
          m)))

;;; ============================================================
;;; allOf 合并 / $ref unravel
;;; ============================================================

(defn- required-key? [k]
  (or (= k :required) (= k "required")))

(defn- merge-required
  [a b]
  (vec (distinct (concat a b))))

(defn- deep-merge
  "schema 深合并：`properties` 递归合并，`required` 取并集（保序），其余右值覆盖。"
  [a b]
  (reduce-kv (fn [acc k v]
               (let [av (get acc k)]
                 (cond
                   (and (map? av) (map? v)) (assoc acc k (deep-merge av v))
                   (and (required-key? k) (sequential? av) (sequential? v))
                   (assoc acc k (merge-required av v))
                   :else (assoc acc k v))))
             a
             b))

(defn- widen-types
  "类型集合按 JSON Schema 的包含关系放宽：integer ⊂ number。"
  [ts]
  (cond-> ts (contains? ts "integer") (conj "number")))

(defn- merge-all-of
  "allOf 的两项合并；两边都声明了类型且毫无交集 ⇒ 报错（合出来的 schema 不可满足，不猜）。"
  [a b]
  (let [ta (type-names a) tb (type-names b)]
    (when (and (seq ta) (seq tb)
               (empty? (filter (widen-types ta) (widen-types tb))))
      (fail:allof-conflict ta tb))
    (deep-merge a b)))

(defn- pointer-get
  "极简 JSON Pointer：只支持 `#/a/b/0` 形态（`$defs` / `definitions` 足够）。"
  [root ref]
  (when-not (str/starts-with? ref "#/")
    (fail! :unsupported-ref (str "strict 不支持外部 $ref：" ref) {:ref ref}))
  (let [parts (-> (subs ref 2)
                  (str/split #"/")
                  (->> (map #(-> % (str/replace "~1" "/") (str/replace "~0" "~")))))]
    (reduce (fn [acc part]
              (let [p (try (Long/parseLong part) (catch Exception _ nil))]
                (if (and (some? p) (sequential? acc))
                  (nth acc p nil)
                  (lookup acc part))))
            root
            parts)))

(defn- strict-profile? [profile]
  (contains? #{:openai-strict :anthropic-strict} profile))

(defn- resolve-node
  "消掉节点**顶层**的 `$ref`（各 profile）与 `allOf` / `oneOf`（strict profile）。返回 `[node seen-refs]`。

   `seen-refs` 是从根到这里沿路展开过的 ref——同一个 ref 再出现就是递归，报错。"
  [m ctx seen]
  (loop [m m seen seen]
    (let [ref (lookup m "$ref")
          strict? (strict-profile? (:profile ctx))]
      (cond
        (some? ref)
        (do (when-not (string? ref) (fail:malformed "$ref 必须是字符串"))
            (when (contains? seen ref) (fail:recursive-ref ref))
            (let [target (pointer-get (:root ctx) ref)]
              (when-not (map? target) (fail:missing-ref ref))
              ;; 兄弟键覆盖目标里的同名键
              (recur (deep-merge target (dissoc* m "$ref")) (conj seen ref))))

        (and strict? (has? m "allOf"))
        (let [all-of (lookup m "allOf")]
          (when-not (sequential? all-of) (fail:malformed "allOf 必须是数组"))
          (recur (reduce merge-all-of
                         (dissoc* m "allOf")
                         (map #(if (map? %) (first (resolve-node % ctx seen)) %) all-of))
                 seen))

        (and strict? (has? m "oneOf"))
        (let [one-of (lookup m "oneOf")]
          (when (has? m "anyOf") (fail:malformed "oneOf 与 anyOf 同层，无法改写"))
          (recur (-> (dissoc* m "oneOf") (assoc (key* m "anyOf") one-of)) seen))

        :else [m seen]))))

;;; ============================================================
;;; 不支持的关键字 → description
;;; ============================================================

(def openai-formats
  "OpenAI strict 认的 `format`。"
  #{"date-time" "time" "date" "duration" "email" "hostname" "ipv4" "ipv6" "uuid"})

(def anthropic-formats
  "Anthropic strict 认的 `format`（比 OpenAI 多 `uri`）。"
  #{"date-time" "time" "date" "duration" "email" "hostname" "uri" "ipv4" "ipv6" "uuid"})

(def ^:private openai-unsupported
  #{"not" "if" "then" "else" "dependentRequired" "dependentSchemas" "patternProperties"
    "unevaluatedProperties" "unevaluatedItems"})

(def ^:private anthropic-unsupported
  (into openai-unsupported
        #{"minimum" "maximum" "exclusiveMinimum" "exclusiveMaximum" "multipleOf" "minLength" "maxLength"}))

(defn- big-quantifier?
  "正则里有没有上界 > 100 的 `{n}` / `{n,m}` / `{n,}`（转义的 `\\{` 不算）。"
  [^String p]
  (boolean
    (some (fn [[_ a b]]
            ;; 数字长到 long 装不下（parse-long ⇒ nil）当然也算大
            (let [a (parse-long a)
                  b (when (seq b) (or (parse-long b) Long/MAX_VALUE))]
              (or (nil? a) (> a 100) (and b (> b 100)))))
          (re-seq #"(?<!\\)\{(\d+)(?:,(\d*))?\}" p))))

(defn anthropic-pattern-supported?
  "Anthropic strict 的 `pattern` 不支持：反向引用（`\\1`、`\\k<…>`）、环视（`(?=` `(?!` `(?<=` `(?<!`）、
   单词边界 `\\b` `\\B`、上界 > 100 的量词。"
  [p]
  (and (string? p)
       (not (re-find #"\\[1-9]|\\k<|\(\?<?[=!]|\\[bB]" p))
       (not (big-quantifier? p))))

(defn- unsupported?
  "这个键（及其值）在该 profile 下要不要挪进 description。"
  [profile kn v]
  (case profile
    :openai-strict
    (or (contains? openai-unsupported kn)
        (and (= kn "format") (not (contains? openai-formats v))))
    :anthropic-strict
    (or (contains? anthropic-unsupported kn)
        (and (contains? #{"minItems" "maxItems"} kn) (not (contains? #{0 1} v)))
        (and (= kn "format") (not (contains? anthropic-formats v)))
        (and (= kn "pattern") (not (anthropic-pattern-supported? v))))
    false))

(defn- strip-unsupported
  "删掉该 profile 不支持的关键字，返回 `[node 删掉的 [[原名 值] …]]`（按节点里的键序）。"
  [m profile]
  (if-not (strict-profile? profile)
    [m nil]
    (let [moved (into [] (filter (fn [[k v]] (unsupported? profile (key-name k) v))) m)]
      (if (empty? moved)
        [m nil]
        [(apply dissoc m (map first moved)) (mapv (fn [[k v]] [(key-name k) v]) moved)]))))

(defn- append-constraints
  "description 后加一行 `约束：{…}`；无原 description 则只有这一行。"
  [m moved]
  (let [line (constraint-line moved)
        d (lookup m "description")
        ;; 原来有 description 就原地改（保键序），没有才按节点键形新加
        k (cond (contains? m :description) :description
                (contains? m "description") "description"
                :else (key* m "description"))]
    (assoc m k (if (and (string? d) (not (str/blank? d))) (str d "\n" line) line))))

;;; ============================================================
;;; profile 的节点后处理
;;; ============================================================

(defn- object-node?
  [m]
  (and (map? m)
       (or (= "object" (type-value m)) (map? (lookup m "properties")))))

(defn- check-open!
  "`additionalProperties` 显式为 true / schema（含 `{}`，意为「允许任意」）⇒ 铺 false 会静默改语义——报错（R-5）。
   必须用 `not (false? …)` 判断，falsy 判断会静默留下非 strict schema。"
  [m]
  (let [additional (lookup m "additionalProperties")]
    (when (and (some? additional) (not (false? additional)))
      (fail:open-object m))))

(defn- null-branch? [b]
  (and (map? b) (= #{"null"} (type-names b))))

(defn- add-null-type [t]
  (cond
    (sequential? t) (if (some #(= "null" (type-name %)) t) (vec t) (conj (vec t) "null"))
    (= "null" (type-name t)) t
    :else [t "null"]))

(defn- nullable
  "可选属性 → 可空（OpenAI strict：可选字段留在 required 里、类型并上 null，enum 也要有 null）。"
  [p]
  (if-not (map? p)
    p
    (let [t (lookup p "type")
          enum (lookup p "enum")
          any-of (lookup p "anyOf")]
      (cond
        (has? p "const")
        (let [c (lookup p "const")]
          (if (nil? c)
            p
            (-> (dissoc* p "const" "type")
                (assoc (key* p "anyOf")
                       [(cond-> {(key* p "const") c}
                          (some? t) (assoc (key* p "type") t))
                        {(key* p "type") "null"}]))))

        (some? t)
        (cond-> (assoc p (key* p "type") (add-null-type t))
          (and (sequential? enum) (not (some nil? enum))) (assoc (key* p "enum") (conj (vec enum) nil)))

        (sequential? any-of)
        (if (some null-branch? any-of)
          p
          (assoc p (key* p "anyOf") (conj (vec any-of) {(key* p "type") "null"})))

        :else p))))

(defn- openai-object
  "`additionalProperties:false` + `required` = 全部属性键；原来不在 required 的属性改可空。"
  [m]
  (if-not (object-node? m)
    m
    (do
      (check-open! m)
      (let [props (let [p (lookup m "properties")] (if (map? p) p {}))
            existing (let [r (lookup m "required")] (if (sequential? r) r []))
            req (into #{} (map key-name) existing)
            props' (reduce-kv (fn [acc k v]
                                (if (contains? req (key-name k)) acc (assoc acc k (nullable v))))
                              props
                              props)]
        (cond-> (-> m
                    (assoc (key* m "additionalProperties") false)
                    (assoc (key* m "required")
                           (vec (distinct (concat (map key-name existing) (map key-name (keys props)))))))
          (seq props) (assoc (key* m "properties") props'))))))

(defn- scalar? [v]
  (or (nil? v) (string? v) (number? v) (boolean? v) (keyword? v)))

(defn- anthropic-node
  "Anthropic strict 的逐节点检查 + 对象节点 `additionalProperties:false`（required 不动）。"
  [m]
  (when (and (has? m "anyOf") (or (has? m "type") (has? m "properties")))
    (fail:anyof-sibling m))
  (when-let [e (lookup m "enum")]
    (when-not (and (sequential? e) (every? scalar? e))
      (fail:compound-enum m)))
  (when (and (has? m "const") (not (scalar? (lookup m "const"))))
    (fail:compound-enum m))
  (if (object-node? m)
    (do (check-open! m)
        (assoc m (key* m "additionalProperties") false))
    m))

(defn- gemini-node
  "Gemini functionDeclarations：`type` 大写；`[x \"null\"]` → `nullable: true`。"
  [m]
  (let [t (lookup m "type")]
    (cond
      (and (sequential? t) (some #(= "null" (type-name %)) t))
      (let [non-null (vec (remove #(= "null" (type-name %)) t))]
        (cond-> (dissoc* m "type")
          (= 1 (count non-null)) (assoc (key* m "type") (str/upper-case (type-name (first non-null))))
          true (assoc (key* m "nullable") true)))

      (some? (type-name t))
      (assoc m (key* m "type") (str/upper-case (type-name t)))

      :else m)))

;;; ============================================================
;;; 遍历
;;; ============================================================

(defn- bump!
  [ctx depth]
  (let [nodes (:nodes ctx)]
    (vswap! nodes inc)
    (when (> @nodes max-nodes)
      (fail! :node-budget (str "schema 节点数超过预算 " max-nodes) {:nodes @nodes}))
    (when (> depth max-depth)
      (fail! :depth-limit (str "schema 嵌套深度超过上限 " max-depth) {:depth depth}))))

(defn- xform
  [node ctx depth seen]
  (if-not (map? node)
    node
    (do
      (bump! ctx depth)
      (let [profile (:profile ctx)
            [m seen] (resolve-node node ctx seen)
            ;; 先删再进子节点：挪进 description 的子 schema（not / if …）原样写出，不再展开
            [m moved] (strip-unsupported m profile)
            ;; strict 的 $defs 在根上整体删掉（$ref 已全部内联），不必遍历
            skip (if (strict-profile? profile) #{"$defs" "definitions"} #{})
            m (map-children m #(xform % ctx (inc depth) seen) skip)
            m (case profile
                :openai-strict (openai-object m)
                :anthropic-strict (anthropic-node m)
                :gemini (gemini-node m))]
        (cond-> m (seq moved) (append-constraints moved))))))

(defn- check-root!
  "strict 根节点必须是对象（不得是 anyOf / 可空对象）。"
  [m]
  (when-not (map? m)
    (fail:root-not-object m))
  (when (or (has? m "anyOf") (has? m "oneOf"))
    (fail:root-not-object m))
  (when (contains? (or (type-names m) #{}) "null")
    (fail:root-not-object m))
  (when-not (object-node? m)
    (fail:root-not-object m)))

;;; ============================================================
;;; 入口
;;; ============================================================

(def profiles
  "已知的 wire 方言。"
  #{:default :openai-strict :anthropic-strict :gemini})

(defn transform
  "JSON Schema → 指定 wire 方言（纯函数，JSON → JSON）。

   profile:
   - `:default`——原样返回（类 Claude 宽方言，现状）；
   - `:openai-strict`——OpenAI strict 化（可选改可空、不支持的关键字进 description）+ 加固；
   - `:anthropic-strict`——Anthropic strict 化（约束进 description、required 不动）+ 加固；
   - `:gemini`——type 大写 + nullable。

   加固只在需要遍历的 profile 上跑（`:default` 不动 schema，也不花钱遍历）。"
  ([schema]
   (transform schema :default))
  ([schema profile]
   (case profile
     :default schema
     (:openai-strict :anthropic-strict :gemini)
     (let [ctx {:root schema :profile profile :nodes (volatile! 0)}]
       (if (strict-profile? profile)
         (do (when-not (map? schema) (fail:root-not-object schema))
             (let [out (xform schema ctx 0 #{})]
               (check-root! out)
               ;; $ref 已全部内联，根上的 $defs/definitions 不再需要（strict 不认它）
               (dissoc* out "$defs" "definitions")))
         (xform schema ctx 0 #{})))
     (fail:unknown-profile profile))))

;;; ============================================================
;;; provider 的 wire 层：每工具是否 strict + 上限预检（I-6）
;;; ============================================================

(def strict-limits
  "各家 strict 的上限（provider 文档，2026-12）。
   - OpenAI：**单个 schema** 嵌套 ≤ 10 层对象、属性 ≤ 5000、枚举值 ≤ 1000、属性名 + 枚举 + const 字符 ≤ 120000；
   - Anthropic：**每请求** strict 工具 ≤ 20、全部 strict schema 可选参数合计 ≤ 24、联合类型（anyOf / type 数组）合计 ≤ 16。"
  {:openai-strict {:max-depth 10 :max-properties 5000 :max-enum-values 1000 :max-chars 120000}
   :anthropic-strict {:max-tools 20 :max-optional 24 :max-unions 16}})

(defn schema-stats
  "已变换的 schema 的计数：`{:depth 对象嵌套层数 :properties 属性数 :enum-values 枚举值数
   :chars 属性名+枚举+const 字符数 :optional 可选属性数 :unions 联合类型数}`。"
  [schema]
  (let [acc (volatile! {:depth 0 :properties 0 :enum-values 0 :chars 0 :optional 0 :unions 0})
        add! (fn [k n] (vswap! acc update k + n))
        slen (fn [v] (if (nil? v) 0 (count (if (string? v) ^String v (str v)))))]
    (letfn [(visit [m obj-depth]
              (when (map? m)
                (let [obj? (object-node? m)
                      d (if obj? (inc obj-depth) obj-depth)]
                  (when obj?
                    (vswap! acc update :depth max d)
                    (let [props (lookup m "properties")
                          props (if (map? props) props {})
                          req (into #{} (map key-name) (let [r (lookup m "required")] (if (sequential? r) r [])))]
                      (add! :properties (count props))
                      (add! :chars (reduce + 0 (map (comp count key-name) (keys props))))
                      (add! :optional (count (remove #(contains? req (key-name %)) (keys props))))))
                  (when-let [e (lookup m "enum")]
                    (when (sequential? e)
                      (add! :enum-values (count e))
                      (add! :chars (reduce + 0 (map slen e)))))
                  (when (has? m "const") (add! :chars (slen (lookup m "const"))))
                  (when (or (sequential? (lookup m "anyOf"))
                            (> (count (or (type-names m) #{})) 1))
                    (add! :unions 1))
                  (doseq [c (children m)] (visit c d)))))]
      (visit schema 0))
    @acc))

(defn- openai-over-limit
  "超了 OpenAI 单 schema 上限 ⇒ 原因字符串；没超 ⇒ nil。"
  [stats]
  (let [{:keys [max-depth max-properties max-enum-values max-chars]} (:openai-strict strict-limits)]
    (cond
      (> (:depth stats) max-depth) (str "对象嵌套 " (:depth stats) " 层，超过 OpenAI strict 上限 " max-depth)
      (> (:properties stats) max-properties) (str "属性 " (:properties stats) " 个，超过上限 " max-properties)
      (> (:enum-values stats) max-enum-values) (str "枚举值 " (:enum-values stats) " 个，超过上限 " max-enum-values)
      (> (:chars stats) max-chars) (str "属性名 + 枚举 + const 共 " (:chars stats) " 字符，超过上限 " max-chars)
      :else nil)))

(defn- tool-name-str [t]
  (let [n (:name t)] (if (keyword? n) (name n) (str n))))

(defn tool-input-schema
  "工具的参数 schema（`:input_schema` / `:parameters`，都没有 ⇒ 空对象）。"
  [t]
  (or (:input_schema t) (:parameters t) {:type "object" :properties {}}))

(defn wants-strict?
  "这个工具要不要 strict：工具上显式的 `:strict`（true / false）优先，否则看宿主的 `:strict-tools`。"
  [t strict-tools]
  (let [s (:strict t)]
    (if (some? s) (true? s) (boolean strict-tools))))

(defn plan-strict
  "provider 的 wire 层用：逐个工具决定按不按 strict 发、发哪份 schema。

   参数：
   - tools：工具 map 列表（框架形状 `{:name :description :input_schema|:parameters :strict …}`；
     带 `:type` 的 wire 工具原样标出、不碰）；
   - opts：`{:dialect :openai-strict | :anthropic-strict | nil  ;; provider 认的 strict 方言，nil = 不认 strict
             :strict-tools bool}`                                ;; 宿主级缺省（工具上显式 :strict 优先）

   返回与 tools 等长的向量，每项 `{:tool t :wire? bool :strict? bool :opt-out? bool :schema s :warning 字符串|nil}`：
   - 不要 strict / provider 不认 ⇒ `:strict? false`、`:schema` 是原 schema；
   - `:opt-out?`：provider 认 strict，而这个工具**显式** `:strict false` 或被降级——OpenAI 的 wire 层据此发
     `strict: false`（Responses 不写 strict 时会自己尝试 strict 化，降级就得明说）；
   - 变换失败、超上限、与 `allowed_callers` 冲突 ⇒ **该工具按非 strict 原样发** + `:warning`（I-6：只能降级、不能静默改语义）。
     Anthropic 的每请求上限按工具顺序累计，放不下的那些降级。"
  [tools {:keys [dialect strict-tools]}]
  (let [limits (get strict-limits dialect)]
    (loop [ts (seq tools) out [] totals {:tools 0 :optional 0 :unions 0}]
      (if-not ts
        out
        (let [t (first ts)]
          (if (and (map? t) (contains? t :type))
            (recur (next ts) (conj out {:tool t :wire? true}) totals)
            (let [original (tool-input-schema t)
                  plain {:tool t :wire? false :strict? false :schema original}
                  nm (tool-name-str t)
                  downgrade (fn [why] (assoc plain :opt-out? true
                                                   :warning (str "工具 " nm " 按非 strict 发送：" why)))]
              (if-not (and (strict-profile? dialect) (wants-strict? t strict-tools))
                (recur (next ts)
                       (conj out (cond-> plain
                                   (and (strict-profile? dialect) (false? (:strict t))) (assoc :opt-out? true)))
                       totals)
                (let [[schema err] (try [(transform original dialect) nil]
                                        (catch clojure.lang.ExceptionInfo e [nil (ex-message e)]))
                      stats (when schema (schema-stats schema))
                      callers? (and (= dialect :anthropic-strict)
                                    (some? (get-in t [:wire-extra :anthropic :allowed_callers])))
                      next-totals (when stats
                                    {:tools (inc (:tools totals))
                                     :optional (+ (:optional totals) (:optional stats))
                                     :unions (+ (:unions totals) (:unions stats))})
                      why (cond
                            err (str "schema 转不成 " (name dialect) "（" err "）")
                            callers? "strict 工具不能带 allowed_callers（程序化调用）"
                            (= dialect :openai-strict) (some-> (openai-over-limit stats) (str "（单个 schema）"))
                            (= dialect :anthropic-strict)
                            (cond
                              (> (:tools next-totals) (:max-tools limits))
                              (str "本次请求的 strict 工具超过 " (:max-tools limits) " 个")
                              (> (:optional next-totals) (:max-optional limits))
                              (str "本次请求 strict 工具的可选参数合计超过 " (:max-optional limits) " 个")
                              (> (:unions next-totals) (:max-unions limits))
                              (str "本次请求 strict 工具的联合类型合计超过 " (:max-unions limits) " 个")))]
                  (if why
                    (recur (next ts) (conj out (downgrade why)) totals)
                    (recur (next ts)
                           (conj out (assoc plain :strict? true :schema schema))
                           (if (= dialect :anthropic-strict) next-totals totals))))))))))))

;;; ex-info 工厂（集中在文件底部，便于一眼看全错误形态）
;;; ============================================================

(defn- fail:recursive-ref [ref]
  (fail! :recursive-ref (str "递归 $ref 无法 unravel：" ref) {:ref ref}))

(defn- fail:missing-ref [ref]
  (fail! :missing-ref (str "$ref 指向不存在的定义：" ref) {:ref ref}))

(defn- fail:malformed [msg]
  (fail! :malformed msg {}))

(defn- fail:open-object [m]
  (fail! :open-object
         (str "open object（additionalProperties 非 false）不能静默转成 strict schema；"
              "请显式声明 additionalProperties:false 或收窄属性")
         {:schema m}))

(defn- fail:root-not-object [m]
  (fail! :root-not-object "strict schema 的根必须是对象（不得是 anyOf / 可空对象）" {:schema m}))

(defn- fail:unknown-profile [profile]
  (fail! :unknown-profile (str "未知 wire 方言 profile：" profile) {:profile profile}))

(defn- fail:allof-conflict [ta tb]
  (fail! :allof-conflict (str "allOf 各项的类型冲突（" (str/join "/" (sort ta)) " 与 "
                              (str/join "/" (sort tb)) "），合并不出可满足的 schema")
         {:types [ta tb]}))

(defn- fail:anyof-sibling [m]
  (fail! :anyof-sibling "Anthropic strict 不支持与 type / properties 同层的 anyOf（不猜怎么拆）" {:schema m}))

(defn- fail:compound-enum [m]
  (fail! :compound-enum "Anthropic strict 的 enum / const 只能是标量（字符串 / 数字 / 布尔 / null）" {:schema m}))
