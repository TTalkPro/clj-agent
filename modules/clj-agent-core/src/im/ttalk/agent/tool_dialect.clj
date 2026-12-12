(ns im.ttalk.agent.tool-dialect
  "wire 方言层：把同一份 JSON Schema 投影成 provider 方言（**纯函数，JSON → JSON**）。

   设计（`docs/tool-schema-design.md` §4）：
   - **I-3**：方言变换是纯函数，不参与校验——校验永远走 Malli（`im.ttalk.agent.tool-schema`）；
   - wire schema 仍由参数声明手写投影（保序、description 不退化），**不用** Malli 生成
     （V-5：`:and` → `allOf` 嵌套、description 退化）；
   - **加固**（照 OpenAI `strict_schema.py`）：节点预算 100000 / 深度上限 100，
     专门防第三方（MCP）schema 的 `$ref` 扇出与深嵌套——这是外部输入的基本卫生（L-3）。

   三个 profile：
   - `:default`——类 Claude 宽方言（现状），原样返回；
   - `:openai-strict`——`additionalProperties:false` 铺满、`required` = 全部键、
     `oneOf → anyOf`、单项/多项 `allOf` 就地合并、`$ref` unravel（递归即报错）、
     **open object 报错**（显式 `additionalProperties` 非 false 时不静默改语义）；
   - `:gemini`——`type` 大写、`[x \"null\"]` → `nullable: true`。

   用法：

   (require '[im.ttalk.agent.tool-dialect :as dialect])
   (dialect/transform {:type \"object\" :properties {:city {:type \"string\"}}}
                      :openai-strict)
   ;; => {:type \"object\"
   ;;     :properties {:city {:type \"string\"}}
   ;;     :additionalProperties false
   ;;     :required [\"city\"]}

   超预算 / 超深度 / 递归 `$ref` / open object / 根不是对象 → 抛 ex-info（带 `:reason`），
   **不静默降级**——wire 契约被悄悄改写比报错更糟（R-5）。"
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
  "这个 map 的键形：有 keyword 键就按 keyword 写，否则按 string 写。"
  [m]
  (boolean (some keyword? (keys m))))

(defn- key*
  "按 map 的键形造键。"
  [m k]
  (if (keyword-style? m) (keyword k) k))

(defn- key-name
  "属性名 → required 里的字符串（required 必须是字符串，与 params->json-schema 一致）。"
  [k]
  (if (keyword? k) (name k) (str k)))

(defn- type-value
 "读 `type`（string / keyword 都认）；`[x \"null\"]` 取非 null 那个。"
  [m]
  (let [t (lookup m "type")]
    (cond
      (vector? t) (first (remove #(= "null" (name %)) t))
      (some? t) (name t)
      :else nil)))

(defn- fail!
  [reason msg data]
  (throw (ex-info msg (assoc data :reason reason))))

;; ex-info 工厂声明在文件底部（集中展示错误形态），这里先 declare 以便遍历函数引用
(declare fail:recursive-ref fail:missing-ref fail:malformed fail:open-object
         fail:root-not-object fail:unknown-profile)

;;; ============================================================
;;; allOf 合并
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
                   (and (required-key? k) (vector? av) (vector? v))
                   (assoc acc k (merge-required av v))
                   :else (assoc acc k v))))
             a
             b))

;;; ============================================================
;;; $ref unravel
;;; ============================================================

(declare walk)

(defn- pointer-get
  "极简 JSON Pointer：只支持 `#/a/b/0` 形态（`$defs` / `definitions` 足够）。"
  [root ref]
  (when-not (str/starts-with? ref "#/")
    (fail! :unsupported-ref (str "strict 不支持外部 $ref：" ref) {:ref ref}))
  (let [parts (-> (subs ref 2)
                  (str/replace "~1" "/")
                  (str/replace "~0" "~")
                  (str/split #"/"))]
    (reduce (fn [acc part]
              (let [p (try (Long/parseLong part) (catch Exception _ nil))]
                (if (and (some? p) (vector? acc))
                  (nth acc p nil)
                  (lookup acc part))))
            root
            parts)))

;;; ============================================================
;;; 遍历（预算 / 深度 / $ref / 结构变换）
;;; ============================================================

(defn- bump!
  [nodes depth]
  (vswap! nodes inc)
  (when (> @nodes max-nodes)
    (fail! :node-budget (str "schema 节点数超过预算 " max-nodes) {:nodes @nodes}))
  (when (> depth max-depth)
    (fail! :depth-limit (str "schema 嵌套深度超过上限 " max-depth) {:depth depth})))

(defn- walk-map
  [m root profile nodes depth seen-refs]
  (bump! nodes depth)
  (let [;; $ref unravel：解析目标后与兄弟键合并（兄弟键覆盖），递归引用即报错
        ref (lookup m "$ref")
        _ (when (and ref (contains? seen-refs ref))
            (fail:recursive-ref ref))
        seen-refs (if ref (conj seen-refs ref) seen-refs)
        m (if ref
            (let [target (pointer-get root ref)]
              (when (nil? target)
                (fail:missing-ref ref))
              (deep-merge target (dissoc* m "$ref")))
            m)
        ;; oneOf → anyOf（strict 才做）
        m (if (and (= profile :openai-strict) (lookup m "oneOf"))
            (let [one-of (lookup m "oneOf")]
              (-> (dissoc* m "oneOf")
                  (assoc (key* m "anyOf") one-of)))
            m)
        ;; allOf 就地合并（strict 才做；gemini 原样保留）
        m (if (and (= profile :openai-strict) (lookup m "allOf"))
            (let [all-of (lookup m "allOf")]
              (when-not (vector? all-of)
                (fail:malformed "allOf 必须是数组"))
              (reduce deep-merge (dissoc* m "allOf") all-of))
            m)]
    (into {}
          (map (fn [[k v]]
                 (let [child-depth (if (or (= (name k) "properties")
                                           (= (name k) "items")
                                           (= (name k) "anyOf")
                                           (= (name k) "oneOf")
                                           (= (name k) "allOf"))
                                     (inc depth)
                                     depth)]
                   [k (walk v root profile nodes child-depth seen-refs)])))
          m)))

(defn- walk-vector
  [v root profile nodes depth seen-refs]
  (bump! nodes depth)
  (mapv #(walk % root profile nodes depth seen-refs) v))

(defn- walk
  [x root profile nodes depth seen-refs]
  (cond
    (map? x) (walk-map x root profile nodes depth seen-refs)
    (vector? x) (walk-vector x root profile nodes depth seen-refs)
    :else x))

;;; ============================================================
;;; profile 后处理
;;; ============================================================

(defn- object-node?
  [m]
  (or (= "object" (type-value m)) (some? (lookup m "properties"))))

(defn- strict-objects!
  "`additionalProperties:false` 铺满 + `required` = 全部属性键。

   **open object 报错**：`additionalProperties` 显式为 true / schema（含 `{}`，
   意为「允许任意」）时，铺 false 会静默改语义——报错（R-5）。
   注意必须用 `not (false? …)` 判断，falsy 判断会静默留下非 strict schema。"
  [m]
  (if (map? m)
    (let [m (into {} (map (fn [[k v]] [k (strict-objects! v)]) m))]
      (if-not (object-node? m)
        m
        (let [additional (lookup m "additionalProperties")]
          (when (and (some? additional) (not (false? additional)))
            (fail:open-object m))
          (let [props (or (lookup m "properties") {})
                required (mapv key-name (keys props))
                existing (lookup m "required")]
            (-> m
                (assoc (key* m "additionalProperties") false)
                (assoc (key* m "required")
                       (vec (distinct (concat (map key-name existing) required)))))))))
    m))

(defn- check-root!
  "strict 根节点必须是对象（不得是 anyOf / 可空对象）。"
  [m]
  (when-not (map? m)
    (fail:root-not-object m))
  (when (or (lookup m "anyOf") (lookup m "oneOf"))
    (fail:root-not-object m))
  (when (some #(= "null" (name %)) (when (vector? (lookup m "type")) (lookup m "type")))
    (fail:root-not-object m))
  (when-not (object-node? m)
    (fail:root-not-object m)))

(defn- upcase-gemini!
  "Gemini functionDeclarations：`type` 大写；`[x \"null\"]` → `nullable: true`。"
  [m]
  (if-not (map? m)
    m
    (let [m (into {} (map (fn [[k v]] [k (upcase-gemini! v)]) m))
          t (lookup m "type")]
      (cond
        (and (vector? t) (some #(= "null" (name %)) t))
        (let [non-null (vec (remove #(= "null" (name %)) t))]
          (cond-> (dissoc* m "type")
            (= 1 (count non-null)) (assoc (key* m "type") (str/upper-case (name (first non-null))))
            true (assoc (key* m "nullable") true)))

        (some? t)
        (assoc m (key* m "type") (str/upper-case (name t)))

        :else m))))

;;; ============================================================
;;; 入口
;;; ============================================================

(defn transform
  "JSON Schema → 指定 wire 方言（纯函数，JSON → JSON）。

   profile:
   - `:default`——原样返回（类 Claude 宽方言，现状）；
   - `:openai-strict`——strict 化 + 加固（预算 / 深度 / `$ref` / open object）；
   - `:gemini`——type 大写 + nullable。

   加固只在需要遍历的 profile 上跑（`:default` 不动 schema，也不花钱遍历）。"
  ([schema]
   (transform schema :default))
  ([schema profile]
   (case profile
     :default schema
     (:openai-strict :gemini)
     (let [nodes (volatile! 0)
           out (walk schema schema profile nodes 0 #{})]
       (case profile
         ;; $ref 已全部内联，根上的 $defs/definitions 不再需要（strict 不认它）
         :openai-strict (do (check-root! out)
                            (dissoc* (strict-objects! out) "$defs" "definitions"))
         :gemini (upcase-gemini! out)))
     (fail:unknown-profile profile))))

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
