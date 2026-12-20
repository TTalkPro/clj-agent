(ns im.ttalk.agent.tool
  "工具函数定义宏

   deftool 宏同时生成：
   1. 普通 Clojure 函数（可直接调用）
   2. 完整的 tool schema 元数据（用于 LLM Function Calling）

   参数声明使用向量格式: [名称 类型 描述]
   支持可选参数: [名称 类型 描述 :default 默认值]
   支持参数约束: [名称 类型 描述 :enum [..] :pattern \"..\" :minimum 1 :maximum 9
                 :min-length n :max-length n :items {:type \"string\"} :min-items n :max-items n
                 :properties {…} :required [..] :additional-properties false]
                 （进 input_schema，模型看得到；调用前由同一份声明生成的 Malli schema 校验）
   对象参数的属性表可写成 [[名称 schema] …] 键值对 vector——**保序**，字段多于 8 个时用这个写法
   （map 字面量多于 8 键会被 Clojure reader 变成 hash map，键序不再跟源码文本一致）。
   数组条目的对象（`:items {:type \"object\" :properties …}`）与更深的嵌套对象都吃同一套写法。

   **schema 在命名空间加载期构造**（不是常量）：AOT 编译会把常量 map 重建（>8 键即
   PersistentHashMap），参数声明顺序会丢；加载期构造则 eval 与 AOT 完全一致。
   支持敏感标记: {:sensitive true}
   支持只读 context: {:context true}
   支持串行标记: {:serial true}（副作用工具，批内并行时整批退化为按序执行）
   支持直接返回: {:return-direct true}（结果即最终答案，不再回灌 LLM）——**只在这一批都成功时**：
     抛异常 / 参数校验不过 / 被 gate 拒绝的调用不算交卷，照常回灌让模型重来（1.1.3）。
     业务上的「打回」（工具正常返回一句「请重做」）库看不出来 ⇒ 给谓词：
     {:return-direct (fn [result] …)}——result 是交给模型的那个结果，真值才收尾，否则照常回灌。
     另一条路：不标 :return-direct，成功时返回 `(end-turn r)`（见该函数）。
   支持 Malli 参数校验: {:args-schema [:map [:city :string] …]}（见下）
   支持 strict（provider 感知）: {:strict true}——provider 的 wire 层按自己的方言变换并带 `strict: true`
     （OpenAI ⇒ `:openai-strict`、Anthropic ⇒ `:anthropic-strict`，不认 strict 的 provider 不带）；
     宿主也可在 provider / 调用选项上给 `:strict-tools true` 对所有工具开，工具上显式 `:strict false` 优先。
     变换失败 / 超上限 ⇒ 该工具按非 strict 发 + warning（不静默改语义）。见 designs/tool-schema-wire.md
   支持参数示例: {:input-examples [{:city \"北京\"} …]}——**加载期**按运行时校验器逐个校验，
     不合即抛；只发给 Anthropic（`input_examples`）
   支持 wire 附加字段: {:wire-extra {:anthropic {:cache_control {…}} :openai {…}}}——原样并进对应 provider 的工具对象

   **工具名**必须合 `^[a-zA-Z0-9_-]{1,64}$`（OpenAI 与 Anthropic 的交集）：deftool 的符号名含 `?` `!` `*` `.` 等
   **宏展开期即抛**（给出建议名），不自动改名——改名会让 prompt 里写死的工具名失配。外来工具名用 `sanitize-name` 清洗。

   **Malli args-schema（可选）**：声明后，经 `tool/invoke`（即 chat-client 的调用路径）
   调用工具时，先在**函数体执行之前**做**边界强转 + Malli 校验**；不合法直接把
   「哪一处、期望什么、实为什么」回给模型，函数体根本不会被调用。
   - schema 在**命名空间加载期**编译成 decoder / validator / explainer（AOT 一致，调用期零编译开销）；
   - 与参数声明生成的运行时 schema 用 `[:and …]` 合成（同一条 explain 流）：声明里的
     `:enum` / `:minimum` / 嵌套 `:properties` 等约束自动生效，作者 schema 只需补声明
     表达不了的约束（谓词、跨字段）；
   - 校验的是「补上 `:default` 之后的参数」，所以带默认值的参数在 schema 里照常写必填；
   - **边界强转**（1.0）：模型给的 `\"3\"` 在校验前转成 `3`，工具体拿到的是**声明类型的
     干净值**（`:int` → long、`:number` → double、`:boolean` → boolean）。强转挂在生成的 Malli schema 上
     （`:decode/tool`，见 `im.ttalk.agent.tool-schema`），顶层与嵌套（`:properties` / `:items`）都转；
     nil 视同未给；未知键原样保留。作者 `:args-schema` 可自带 `:decode/tool`，在生成的强转之后生效；
     自定义声明类型（如 `:uuid`）可注册 `tool-schema/decode-tool-value`。
   - 失败结果除 `:errors`（字符串行）外还有 `:problems`（数据，见 `tool-schema/explain->problems`）。
   - 工具体里不要再对已声明 `:int` / `:number` 的参数做 `parse-long` 之类的防御性解析——
     拿到的已经是数值（1.0 破坏性变更，见 docs/tool-schema-design.md §6.4）。

   状态读写（Tool 阶段 MapReduce 契约，见 docs/agent-loop-concurrency-design.md §9）：
   - 读：{:context true} 工具收到只读的轮初 context 快照（ctx 变量自动绑定）
   - 写：任意工具（无论是否声明 :context）返回 {:result r :writes {k v}}
     声明写意图；批次屏障处按 tool-call 原始序经槽级 reducer 折叠进 context。
     同批工具互相看不到对方的写（快照隔离）；失败/超时/拒绝的调用 writes 不生效。

   使用示例:

   ;; 基本用法
   (deftool get-weather
     \"获取指定城市的天气信息\"
     [[city :string \"城市名称\"]]
     (fetch-weather city))

   ;; 带可选参数
   (deftool calculate
     \"执行数学计算\"
     [[expression :string \"数学表达式\"]
      [precision :int \"小数精度\" :default 2]]
     (compute expression precision))

   ;; 标记敏感工具
   (deftool delete-file
     \"删除文件\"
     [[path :string \"文件路径\"]]
     {:sensitive true}
     (io/delete-file path))

   ;; Malli 运行时校验（比参数声明的 JSON Schema 更强：谓词、跨字段约束、精确报错）
   (deftool book-flight
     \"订机票\"
     [[city :string \"城市\"]
      [days :int \"提前天数\" :default 1]]
     {:args-schema [:map
                    [:city [:and :string [:re \"^[A-Za-z]+$\"]]]
                    [:days [:and :int [:> 0] [:<= 30]]]]}
     (str city \" \" days))

   ;; 带 tags 的工具
   (deftool get-weather
     \"获取天气\"
     [[city :string \"城市名称\"]]
     {:tags [:weather :external-api :read-only]}
     (fetch-weather city))

   ;; 读 context（只读快照）+ 写状态（:writes 声明写意图）
   (deftool save-note
     \"保存笔记\"
     [[content :string \"内容\"]]
     {:context true}
     ;; ctx 是自动绑定的只读 context 变量
     (let [user (context/get-var ctx :user-id)]
       {:result (str \"已保存（\" user \"）\")
        :writes {:notes content}}))   ;; 槽 :notes 的 reducer 决定如何合并

   ;; 无参数函数
   (deftool get-time
     \"获取当前时间\"
     []
     (str (java.time.LocalDateTime/now)))"
  (:require [clojure.string]
            [im.ttalk.agent.model.error :as err]
            [im.ttalk.agent.tool-schema :as ts]
            [malli.core :as m]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 类型映射：Clojure 关键字 → JSON Schema 类型
;;; ============================================================

(def ^:private type-mapping
  "Clojure 类型关键字到 JSON Schema 类型字符串的映射表"
  {:string  "string"
   :str     "string"
   :int     "integer"
   :integer "integer"
   :long    "integer"
   :float   "number"
   :double  "number"
   :number  "number"
   :num     "number"
   :bool    "boolean"
   :boolean "boolean"
   :array   "array"
   :list    "array"
   :vec     "array"
   :object  "object"
   :map     "object"})

(defn- clj-type->json-type
  "将 Clojure 类型关键字转换为 JSON Schema 类型字符串

   未知类型默认映射为 \"string\""
  [t]
  (get type-mapping t "string"))

;;; ============================================================
;;; 工具名（TS-08）：OpenAI `^[a-zA-Z0-9_-]{1,64}$` 与 Anthropic `{1,128}` 的交集
;;; ============================================================

(def max-name-length
  "工具名最长 64（OpenAI 的上限；Anthropic 是 128，取交集）。"
  64)

(def ^:private name-re #"^[a-zA-Z0-9_-]{1,64}$")

(defn- name-str
  "工具名 → 字符串（keyword / symbol 取全名，含 `/`——`name` 会丢掉前半段）。"
  ^String [n]
  (cond
    (string? n) n
    (or (keyword? n) (symbol? n)) (subs (str (if (keyword? n) n (keyword n))) 1)
    :else (str n)))

(defn valid-name?
  "工具名合不合 wire 规则 `^[a-zA-Z0-9_-]{1,64}$`（两家 provider 的交集）。string / keyword / symbol 都认。"
  [n]
  (boolean (and (or (string? n) (keyword? n) (symbol? n))
                (re-matches name-re (name-str n)))))

(defn name-hash
  "名字的 6 位十六进制哈希（SHA-256 前 3 字节）——清洗时保唯一用，跨进程稳定。"
  ^String [s]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes (str s) "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and (long %) 0xff)) (take 3 bs)))))

(defn- with-hash
  "base 截到能放下 `_` + 6 位哈希的长度再接上哈希。"
  [^String base salt]
  (str (subs base 0 (min (count base) (- max-name-length 7))) "_" (name-hash salt)))

(defn sanitize-name
  "外来工具名（MCP / A2A / delegate）→ 合法 wire 名：非法字符换 `_`；超 64 截断并加 `_` + 6 位哈希（按原名算，保唯一）；
   空名 ⇒ `\"tool\"`。合法的名字原样返回。

   撞名（同一注册表里两个外来工具清洗后同名）由 `build-chat-client` 再加哈希，见 `tool-registry`。"
  [n]
  (let [original (name-str n)]
    (if (valid-name? original)
      original
      (let [s (if (empty? original) "tool" (clojure.string/replace original #"[^a-zA-Z0-9_-]" "_"))]
        (if (> (count s) max-name-length)
          (with-hash s original)
          s)))))

(defn collision-name
  "清洗后撞名时的改名：`base` 截短后接 `_` + 哈希（按原名 + 第几次尝试算）。"
  [base original attempt]
  (with-hash (name-str base) (str (name-str original) "#" attempt)))

(defn suggest-name
  "给自己声明的非法工具名一个建议名（报错消息用）：连续的非法字符并成一个 `_`、去掉首尾 `_`、截到 64。"
  [n]
  (let [s (-> (name-str n)
              (clojure.string/replace #"[^a-zA-Z0-9_-]+" "_")
              (clojure.string/replace #"^_+|_+$" ""))
        s (if (empty? s) "tool" s)]
    (subs s 0 (min (count s) max-name-length))))

(defn check-name!
  "自己声明的工具名（deftool / 手写内联工具）不合法 ⇒ 抛 ex-info（带建议名）。label 是出错时点名的对象。"
  [label n]
  (when-not (valid-name? n)
    (let [suggested (suggest-name n)]
      (throw (ex-info (str label " 的名字 " (pr-str (name-str n)) " 不合工具名规则 ^[a-zA-Z0-9_-]{1,64}$"
                           "（OpenAI / Anthropic 都会 400）；建议改成 " (pr-str suggested)
                           "——框架不自动改名：prompt 里写死的工具名会失配")
                      {:tool (name-str n) :suggested suggested :reason :invalid-tool-name})))))

;;; ============================================================
;;; wire 附加声明（TS-07）：:strict / :input-examples / :wire-extra
;;; ============================================================

(def wire-attr-keys
  "工具上与 wire 相关的声明键（deftool 选项 / 内联工具 map 的键）。provider 的 wire 层读它们，
   **不会原样发出去**。"
  [:strict :input-examples :wire-extra])

(defn check-wire-attrs!
  "校验工具的 wire 声明，非法即抛（deftool 加载期 / 内联工具装配期）：
   - `:strict` 只能是 nil / true / false；
   - `:wire-extra` 是 `{:anthropic map :openai map}`（只认这两个键）；
   - `:input-examples` 是 map 的序列；每个例子交给 `validate`（`(fn [example] -> problem 向量 | 错误行向量 | nil)`）
     校验，不合即抛 ex-info（ex-data `{:type :im.ttalk.agent/invalid-tool-args :tool 名 :example … :errors [行]
     :problems [problem]}`）——Anthropic 对不合 input_schema 的例子回 400，早报早好；
   - 显式 `:strict true` 又带 `:wire-extra {:anthropic {:allowed_callers …}}` ⇒ 抛（Anthropic：strict 工具不能程序化调用）。"
  [label {:keys [strict input-examples wire-extra] tool-name :name} validate]
  (when-not (or (nil? strict) (boolean? strict))
    (throw (ex-info (str label " 的 :strict 只能是 true / false，实为 " (pr-str strict)) {:strict strict})))
  (when (some? wire-extra)
    (when-not (and (map? wire-extra)
                   (every? #{:anthropic :openai} (keys wire-extra))
                   (every? map? (vals wire-extra)))
      (throw (ex-info (str label " 的 :wire-extra 应为 {:anthropic {…} :openai {…}}，实为 " (pr-str wire-extra))
                      {:wire-extra wire-extra}))))
  (when (and (true? strict) (some? (get-in wire-extra [:anthropic :allowed_callers])))
    (throw (ex-info (str label " 声明了 :strict true，又在 :wire-extra 里带 allowed_callers——"
                         "Anthropic 的 strict 工具不能程序化调用（代码执行），二选一")
                    {:strict strict :wire-extra wire-extra})))
  (when (some? input-examples)
    (when-not (and (sequential? input-examples) (every? map? input-examples))
      (throw (ex-info (str label " 的 :input-examples 应为参数 map 的序列，实为 " (pr-str input-examples))
                      {:input-examples input-examples})))
    (doseq [[i ex] (map-indexed vector input-examples)
            :let [found (seq (validate ex))]
            :when found
            :let [problems (when (map? (first found)) (vec found))
                  errors (if problems (mapv ts/problem->line problems) (vec found))]]
      (throw (ex-info (str label " 的 :input-examples 第 " (inc i) " 个不合参数 schema：\n- "
                           (clojure.string/join "\n- " errors))
                      (cond-> {:type :im.ttalk.agent/invalid-tool-args
                               :tool (some-> tool-name name)
                               :example ex
                               :errors errors}
                        problems (assoc :problems problems)))))))

;;; ============================================================
;;; 参数解析
;;; ============================================================

(def ^:private constraint-keys
  "deftool 参数约束选项 → JSON Schema 关键字（designs/runtime-borrow.md §8）。"
  {:enum :enum
   :pattern :pattern
   :minimum :minimum
   :maximum :maximum
   :exclusive-minimum :exclusiveMinimum
   :exclusive-maximum :exclusiveMaximum
   :min-length :minLength
   :max-length :maxLength
   :items :items
   :min-items :minItems
   :max-items :maxItems
   :properties :properties
   :required :required
   :additional-properties :additionalProperties})

(defn- ordered-map
  "按 keys 的声明顺序构造 Clojure map。array-map 超过 8 个键会退化成
   hash map（HashMap 的迭代序不保声明序），这里用排序 map 显式钉住顺序。"
  [keys entries]
  (let [ranks (into {} (map-indexed (fn [i k] [k i])) keys)]
    (into (sorted-map-by (fn [a b]
                           (let [ia (get ranks a Long/MAX_VALUE)
                                 ib (get ranks b Long/MAX_VALUE)]
                             (if (= ia ib)
                               (compare (str a) (str b))
                               (compare ia ib)))))
          entries)))

(defn- ->ordered-properties
  "对象参数的属性表支持两种写法：

   - map：`{:chapter {…} :title {…}}`。≤8 键时 Clojure reader 给的是 array map，
     键序跟源码文本一致；>8 键时 reader 就给 hash map 了（键序不再跟源码一致）。
   - `[[:chapter {…}] [:title {…}]]` 键值对 vector：**保序**，字段多于 8 个时用这个写法。

   非键值对 vector / 非 map 原样透传。"
  [v]
  (if (and (sequential? v)
           (every? #(and (vector? %) (= 2 (count %))) v))
    (ordered-map (mapv first v) v)
    v))

(defn- ->schema-fragment
  "递归归一化 schema 片段：属性表的键值对 vector 写法转成保序 map，并继续深入
   `:items` 与嵌套 `:properties`（数组条目的对象、对象里的对象，都吃同一套写法）。
   非 map 原样透传（`:required` / `:enum` 等）。"
  [v]
  (cond
    (map? v)
    (into (empty v)
          (for [[k val] v]
            [k
             (if (= k :properties)
               (->schema-fragment (->ordered-properties val))
               (->schema-fragment val))]))
    :else v))

(defn- parse-param
  "解析单个参数声明向量

   输入格式: [name type description] 或 [name type description :default val]
            约束选项（:enum :pattern :minimum …，见 constraint-keys）可与 :default 并列

   返回:
   {:name        参数名（symbol）
    :type        类型关键字
    :description 描述字符串
    :required    是否必需（无 :default 为 true）
    :default     默认值（如有）
    :constraints {JSON Schema 关键字 值}（如有；对象参数支持嵌套
                  :properties / :required / :additional-properties）}"
  [param-vec]
  (let [[pname ptype pdesc & opts] param-vec
        opts-map (apply hash-map opts)
        pairs (partition 2 opts)
        ;; 只认 constraint-keys 里的选项；JSON Schema 关键字的顺序跟声明顺序一致
        constraint-pairs (for [[k v] pairs
                               :let [jk (constraint-keys k)]
                               :when jk]
                           [jk (if (= jk :properties)
                                 (->schema-fragment (->ordered-properties v))
                                 (->schema-fragment v))])
        constraints (ordered-map (mapv first constraint-pairs) constraint-pairs)]
    (cond-> {:name        pname
             :type        ptype
             :description pdesc
             :required    (not (contains? opts-map :default))
             :default     (:default opts-map)}
      (seq constraints) (assoc :constraints constraints))))

;;; ============================================================
;;; Schema 生成
;;; ============================================================

(defn params->json-schema
  "将解析后的参数列表转换为 JSON Schema

   properties 按参数声明顺序写出（>8 个参数也保序，进 prompt cache 的稳定前缀）。
   `:properties` / `:items` 里的嵌套 map 原样透传；嵌套属性表（含 `:items` 里数组条目的对象、
   更深的嵌套对象）也可写成键值对 vector（`[[:字段 {…}] …]`）以保序——map 字面量 >8 键受
   Clojure reader 限制，键序不是源码文本序。

   返回:
   {:type       \"object\"
    :properties {:param1 {:type \"string\" :description \"...\"} ...}
    :required   [\"param1\" ...]}"
  [parsed-params]
  (let [properties (ordered-map
                     (mapv (comp keyword :name) parsed-params)
                     (for [{:keys [name type description constraints]} parsed-params]
                       [(keyword name)
                        (merge {:type        (clj-type->json-type type)
                                :description description}
                               constraints)]))
        required (->> parsed-params
                      (filter :required)
                      (mapv (comp clojure.core/name :name)))]
    (cond-> {:type       "object"
             :properties properties}
      (seq required) (assoc :required required))))

(defn build-tool-schema
  "构建 Anthropic 兼容的 tool schema

   参数:
   - fn-name:     函数名（keyword）
   - description: 函数描述
   - params:      解析后的参数列表

   返回:
   {:name         \"函数名\"
    :description  \"描述\"
    :input_schema {:type \"object\" :properties {...} :required [...]}}"
  ([fn-name description parsed-params]
   (build-tool-schema fn-name description parsed-params nil))
  ([fn-name description parsed-params {:keys [strict input-examples wire-extra]}]
   (cond-> {:name         (name fn-name)
            :description  description
            :input_schema (params->json-schema parsed-params)}
     ;; wire 声明只在声明了时才出现（provider 的 wire 层读它们，见 wire-attr-keys）
     (some? strict)       (assoc :strict strict)
     (seq input-examples) (assoc :input-examples (vec input-examples))
     (some? wire-extra)   (assoc :wire-extra wire-extra))))

(declare malli-args-check)

(defn tool-meta
  "运行时构建 deftool 的元数据片段：{:tool/schema … :tool/params […] :tool/args-* …}

   **为什么不能把 schema 当常量**：deftool 过去把 schema 作为常量塞进 var 元数据。
   AOT 编译时 Clojure 会把常量 map 重建（>8 键即 PersistentHashMap），参数声明顺序
   全丢——单测在 eval 下是绿的，发出去的包里模型看到的顺序却是乱的（见
   feedbacks/2026-11-11-deftool-order-lost-under-aot.md）。

   改为**命名空间加载期**构造：eval 与 AOT 走同一条路径，顺序由 `ordered-map` 钉住。

   参数:
   - fn-name:     工具名（keyword）
   - description: 工具描述
   - params:      参数声明向量（用户写法；参数名是符号）
   - args-schema: (可选) 作者 Malli schema——与参数声明生成的运行时 schema
                  `[:and …]` 合成后，**加载期**编译成 validator / explainer，
                  非法的 schema 当场抛（fail fast），不等到第一次调用
   - defaults:    (可选) `{kw 默认值}`——带 :default 的参数，校验前补进去
                  （只影响校验输入；工具体收到的仍是强转后的 args，
                  `:default` 照旧由解构 `:or` 补）

   返回: {:tool/schema … :tool/params […] :tool/args-schema … :tool/args-validator …}"
  ([fn-name description params]
   (tool-meta fn-name description params nil nil))
  ([fn-name description params args-schema]
   (tool-meta fn-name description params args-schema nil))
  ([fn-name description params args-schema defaults]
   (tool-meta fn-name description params args-schema defaults nil))
  ([fn-name description params args-schema defaults wire-attrs]
   (let [parsed (mapv parse-param params)
         ;; 单源双投影（§3.4）：声明生成的运行时 schema 与作者 schema 合成，
         ;; 作者 schema 不能放宽声明里的约束
         runtime-schema (ts/compose-schema
                          (ts/params->malli-schema parsed)
                          args-schema)
         meta (cond-> {:tool/schema (build-tool-schema fn-name description parsed wire-attrs)
                       :tool/params parsed
                       :tool/runtime-schema runtime-schema
                       ;; 强转跟着 schema 走（I-7）：生成 schema 上的 `:decode/tool` 由命名 transformer 执行
                       :tool/args-decoder (m/decoder runtime-schema ts/tool-transformer)
                       :tool/args-validator (m/validator runtime-schema)
                       :tool/args-explainer (m/explainer runtime-schema)
                       :tool/defaults defaults}
                args-schema (assoc :tool/args-schema args-schema))]
     ;; wire 声明（含 :input-examples）在**加载期**校验：例子走与调用同一条路（强转 → 补默认值 → 合成 schema）
     (check-wire-attrs! (str "工具 " (name fn-name)) (assoc wire-attrs :name (name fn-name))
                        (fn [example] (let [r (malli-args-check meta example)]
                                        (when-not (:valid r) (:problems r)))))
     meta)))

;;; ============================================================
;;; Malli args-schema：调用前校验（deftool 选项 :args-schema）
;;; ============================================================

(defn- malli-args-check
  "deftool 工具（每个都有生成的运行时 schema）：**归一 → 强转（decode）→ 补默认值 → 合成 schema 校验**
   （§3.2 §3.4，整条路径见 `ts/check-args`；decoder / validator / explainer 都是加载期编译好的）。

   返回 {:valid … :errors […] :problems […] :source :malli :args 强转后的 map}。有强转失败时只报强转失败——
   「应为整数（实为 \"3.5\"）」这种更精确的边界错误（不与其它错误混报，见 tool-test single-engine-verdict-matrix）。"
  [m args]
  (assoc (ts/check-args {:params (:tool/params m)
                         :input-schema (get-in m [:tool/schema :input_schema])
                         :decoder (:tool/args-decoder m)
                         :validator (:tool/args-validator m)
                         :explainer (:tool/args-explainer m)
                         :defaults (:tool/defaults m)}
                        (or args {}))
         :source :malli))

;;; ============================================================
;;; deftool 宏
;;; ============================================================

(defn- return-direct-form
  "deftool 的 `:return-direct` 选项 ⇒ 写进 var 元数据的形式：true / false / nil 照布尔；
   其余（`(fn [result] …)`、谓词符号）原样留着在加载期求值成谓词。"
  [x]
  (if (or (nil? x) (boolean? x)) (boolean x) x))

(defmacro deftool
  "定义工具函数

   同时生成带 tool schema 元数据的 Clojure 函数。

   用法:
   (deftool 函数名
     \"描述\"
     [[参数1 :类型 \"描述\"] [参数2 :类型 \"描述\" :default 默认值]]
     函数体...)

   (deftool 函数名
     \"描述\"
     [[参数1 :类型 \"描述\"]]
     {:sensitive true}      ; 选项 map（可选）
     函数体...)

   (deftool 函数名
     \"描述\"
     [[参数1 :类型 \"描述\"]]
     {:context true}        ; 需要只读 context
     ;; ctx 变量自动可用（只读快照）；写状态用 :writes
     {:result \"...\" :writes {:key val}})

   生成的 var 元数据:
   - :tool/schema    Anthropic 格式 tool schema（**加载期**构造，eval / AOT 一致）
   - :tool/params    参数定义列表
   - :tool/args-schema     Malli schema（仅当声明了 :args-schema）
   - :tool/args-decoder    加载期编译的 Malli decoder（`:decode/tool` 强转，见 validate-args）
   - :tool/args-validator  加载期编译的 Malli validator（调用前校验，见 validate-args）
   - :tool/args-explainer  加载期编译的 Malli explainer（出错时取逐条人话）
   - :tool/sensitive 是否为敏感工具
   - :tool/serial    是否串行工具（批内并行时整批退化）
   - :tool/timeout   超时毫秒（可选）。经 chat-client 调用时**开箱即生效**（缺省不超时；
                     优先级：本声明 > 引擎 {:timeout ms}）。语义为「放弃等待」而非
                     「终止执行」——超时后工具可能仍在后台跑完并产生外部副作用
                     （见 call-with-timeout 文档）
   - :tool/category  工具分类
   - :tool/context   是否需要（只读）context
   - :tool/tags      标签集合（用于过滤）
   - :tool/function  标记为 tool function"
  {:arglists '([name description params & body]
               [name description params opts-map & body])}
  [fn-name description params & body]
  (let [;; 分离选项 map 和函数体
        [opts body] (if (and (map? (first body))
                             (some #{:sensitive :timeout :category :context :tags :serial :retry
                                     :return-direct :args-schema :strict :input-examples :wire-extra}
                                   (keys (first body))))
                      [(first body) (rest body)]
                      [{} body])
        ;; 工具名：宏展开期就查（不合法即抛，给建议名；不自动改名）
        _ (check-name! (str "deftool " fn-name) (name fn-name))
        ;; 解析参数定义
        parsed-params (mapv parse-param params)
        ;; schema 在加载期由**参数声明本身**重建（AOT 下常量 map 会被重排，见 tool-meta）。
        ;; 参数声明按**数据**传过去（引号包住）：约束值是 JSON Schema 片段，不是代码——
        ;; 免得用户写的表达式在编译期被求值一次。
        ;; 提取参数名作为解构键
        param-names (mapv (comp symbol clojure.core/name :name) parsed-params)
        ;; 构建 :or 默认值 map：声明了 :default 的参数（:required false）在 LLM 省略时
        ;; 取声明的默认值，而非 nil。默认值为字面量（数字/字符串等），在 defn 上下文求值。
        or-map (into {} (for [{:keys [name default required]} parsed-params
                              :when (not required)]
                          [(symbol (clojure.core/name name)) default]))
        ;; 同一份默认值的 keyword 版：Malli 校验前补进去（只影响校验输入）
        kw-defaults (into {} (for [[k v] or-map]
                               [(keyword (clojure.core/name k)) v]))
        ;; 是否需要 context
        needs-context? (:context opts)
        ;; 生成参数符号
        arg-sym (gensym "args")
        ctx-sym 'ctx
        ;; 解析 tags
        tags-set (when-let [tags (:tags opts)]
                   (set tags))]
    (let [defn-form
          (if needs-context?
            ;; 需要 context 的 tool：生成 2-arity 函数 [args-map context]
            (if (seq param-names)
              `(defn ~fn-name
                 ~description
                 {:tool/sensitive ~(boolean (:sensitive opts))
                  :tool/serial    ~(boolean (:serial opts))
                  :tool/return-direct ~(return-direct-form (:return-direct opts))
                  :tool/retry     ~(:retry opts)
                  :tool/timeout   ~(:timeout opts)
                  :tool/category  ~(:category opts :general)
                  :tool/context   true
                  :tool/tags      ~tags-set
                  :tool/function  true}
                 [{:keys [~@param-names] :or ~or-map :as ~arg-sym} ~ctx-sym]
                 ~@body)
              `(defn ~fn-name
                 ~description
                 {:tool/sensitive ~(boolean (:sensitive opts))
                  :tool/serial    ~(boolean (:serial opts))
                  :tool/return-direct ~(return-direct-form (:return-direct opts))
                  :tool/retry     ~(:retry opts)
                  :tool/timeout   ~(:timeout opts)
                  :tool/category  ~(:category opts :general)
                  :tool/context   true
                  :tool/tags      ~tags-set
                  :tool/function  true}
                 [~arg-sym ~ctx-sym]
                 ~@body))
            ;; 普通 tool（保持兼容）：1-arity 函数 [args-map]
            (if (seq param-names)
              `(defn ~fn-name
                 ~description
                 {:tool/sensitive ~(boolean (:sensitive opts))
                  :tool/serial    ~(boolean (:serial opts))
                  :tool/return-direct ~(return-direct-form (:return-direct opts))
                  :tool/retry     ~(:retry opts)
                  :tool/timeout   ~(:timeout opts)
                  :tool/category  ~(:category opts :general)
                  :tool/context   false
                  :tool/tags      ~tags-set
                  :tool/function  true}
                 [{:keys [~@param-names] :or ~or-map :as ~arg-sym}]
                 ~@body)
              `(defn ~fn-name
                 ~description
                 {:tool/sensitive ~(boolean (:sensitive opts))
                  :tool/serial    ~(boolean (:serial opts))
                  :tool/return-direct ~(return-direct-form (:return-direct opts))
                  :tool/retry     ~(:retry opts)
                  :tool/timeout   ~(:timeout opts)
                  :tool/category  ~(:category opts :general)
                  :tool/context   false
                  :tool/tags      ~tags-set
                  :tool/function  true}
                 [~arg-sym]
                 ~@body)))]
      `(do
         ~defn-form
         ;; schema 在**加载期**重建，而不是当常量塞进元数据：
         ;; AOT 下常量 map 会被重建（>8 键即 hash map），参数声明顺序会丢。
         (alter-meta! (var ~fn-name)
           merge
           (im.ttalk.agent.tool/tool-meta ~(keyword fn-name)
                                            ~description
                                            '~params
                                            ;; Malli schema 是代码（可含谓词 / 正则），
                                            ;; 在**加载期**求值并编译——与参数声明
                                            ;; 按数据引号传递不同
                                            ~(:args-schema opts)
                                            ~kw-defaults
                                            ;; wire 声明（:strict / :input-examples / :wire-extra）：
                                            ;; 加载期求值，进 :tool/schema，例子在加载期校验
                                            ~(not-empty (select-keys opts wire-attr-keys))))))))

;;; ============================================================
;;; Tool Var 元数据查询
;;; ============================================================

(defn tool-function?
  "检查 var 是否为 tool function

   参数:
   - v: var 引用（如 #'get-weather）

   返回: boolean"
  [v]
  (boolean (:tool/function (meta v))))

(defn get-schema
  "获取 tool function 的 tool schema

   参数:
   - v: var 引用

   返回: tool schema map 或 nil"
  [v]
  (:tool/schema (meta v)))

(defn context-tool?
  "检查 tool function 是否需要（只读）context

   参数:
   - v: var 引用

   返回: boolean"
  [v]
  (boolean (:tool/context (meta v))))

(defn serial-tool?
  "检查 tool function 是否声明 :serial（副作用工具；
   批内并行时含 serial 工具的整批退化为按序执行）

   参数:
   - v: var 引用

   返回: boolean"
  [v]
  (boolean (:tool/serial (meta v))))

(defn return-direct-tool?
  "检查 tool function 是否声明 :return-direct（结果即最终答案，不再回灌 LLM；声明了谓词也算）

   参数:
   - v: var 引用

   返回: boolean"
  [v]
  (boolean (:tool/return-direct (meta v))))

(defn return-direct-spec
  "tool function 的 :return-direct 声明原样：true / false / 谓词 `(fn [result] …)`（真值才收尾）。"
  [v]
  (let [x (:tool/return-direct (meta v))]
    (if (fn? x) x (boolean x))))

(defn end-turn
  "工具成功交卷、要这一轮就此收尾时的返回值：`{:result r :writes {:loop/stop {:reason r :by by}}}`。
   react 批后看到 `:loop/stop` ⇒ `:completed`，最终答案 = `(str r)`，`:stopped-by` = by（缺省 `:tool`）。

   与 `{:return-direct true}` 的分别：这里由**工具自己**按业务成败决定 —— 打回时照常返回「请重做」（或抛异常），
   不写 `:loop/stop`，模型就有下一轮；失败 / 被拒的调用 writes 本来就不生效，所以抛异常也不会误收尾。
   同批别的工具照常执行完、结果照常落库。"
  ([r] (end-turn r :tool))
  ([r by] {:result r :writes {:loop/stop {:reason r :by by}}}))

(defn retry-spec
  "读取 tool function 的 :retry 声明（deftool 选项，幂等工具 opt-in）。

   返回: nil（未声明）| true | {:max-retries n :initial-delay-ms ms}"
  [v]
  (:tool/retry (meta v)))

(defn timeout-spec
  "读取 tool function 的 :timeout 声明（deftool 选项，毫秒）。

   与 `:serial` / `:retry` / `:return-direct` 同款——经 chat-client 调用时**开箱即生效**，
   由 `chat-client/invoke-tool` 强制。缺省不超时；引擎可给整体缺省
   `(…-tool-calling-manager {:timeout ms})`，本声明恒优先。

   内联工具的同名声明经 `chat-client/tool-timeout` 读取（本函数只管 var）。
   语义注意：JVM 上超时 = 放弃等待 ≠ 终止执行，详见 `call-with-timeout`。

   返回: nil（未声明）| 正整数毫秒"
  [v]
  (:tool/timeout (meta v)))

(defn valid-timeout?
  "`:timeout` 声明是否合法：nil（未声明）或正整数毫秒。

   非正整数一律拒绝——`\"5s\"` 会在 deref 处抛 ClassCastException，`-1` 会让该
   工具每次调用都立刻超时（静默、无从排查），`2.7` 会被静默截断。由
   `chat-client/build-chat-client` 在装配期校验（var 与内联工具汇合、尚未开始执行的最早时点）。"
  [t]
  (or (nil? t) (pos-int? t)))

(defn check-timeout!
  "校验 timeout 值，非法则抛 ex-info。label 是出错时点名的对象（如 \"工具 :foo\"）。

   **DRY**：此前 4 处（chat_client.clj validate-tool-timeouts! var/inline + build-chat-client
   manager + react.clj check-timeout-opt!）各自手抄 `:timeout 必须为正整数毫秒`
   消息串——消息串被两个模块的测试用正则钉住，改一处漏一处即出问题。"
  [label t]
  (when-not (valid-timeout? t)
    (throw (ex-info (str label " 的 :timeout 必须为正整数毫秒，实为 " (pr-str t))
                    {:timeout t}))))

(defn valid-retry?
  "`:retry` 声明是否合法：nil（未声明）| true（opt-in 用默认）| 正整数 map。
   与 `valid-timeout?` 对称——`:retry` 此前零校验，`{:max-retries \"3\"}` 在
   运行期 `(long ...)` 抛 CCE 且被收敛成指向工具的 :semantic 错误——症状偏离病因。"
  [r]
  (or (nil? r)
      (true? r)
      (and (map? r)
           (every? #(or (nil? (get r %)) (pos-int? (get r %)))
                   [:max-retries :initial-delay-ms]))))

(defn call-with-timeout
  "在**虚拟线程**上跑 f，最多等 timeout-ms 毫秒。

   返回 `[:ok v]` | `[:err throwable]` | `[:timeout]`——**不**替调用方决定结果
   形状，由调用点自行翻译。这是超时机制的**唯一实现**，消费者是
   `chat-client/invoke-tool`（强制「工具声明 > 引擎缺省」的生效超时）。

   **语义如实声明：超时 = 放弃等待，不是终止执行。**JVM 没有强杀原语
   （`Thread.stop` 已移除），到点只能 interrupt：
   - `Thread/sleep`、阻塞 IO（socket read 等）**会被真正打断**——虚拟线程上 JDK
     关闭 socket 并抛 `SocketException: Closed by interrupt`（JEP 353 起
     `java.net.Socket` 基于 NIO；实测 JDK 25 确认）。故「工具卡在外部 API 上」
     这个最常见的形态能干净取消，副作用不落地；
   - 但**不检查中断标志的代码打不断**（纯 CPU 循环为主，另有 native 调用、吞掉
     `InterruptedException` 的代码）——它会继续跑完，其副作用可能在超时**之后**
     才落地。这是残余风险，框架消不掉。

   用虚拟线程而非 `clojure.core/future`（send-off 平台线程池）的两个理由：
   (1) 阻塞 IO 因此真的可取消（平台线程会无视 interrupt 把请求读完）；
   (2) 被放弃的执行只占几 KB 栈，且不破坏 ToolCallingManager 各引擎的线程模型。

   `bound-fn*` 包装：调用方的动态绑定对 f 照常可见（与 `future` 的传导语义一致）——
   见设计原则 §3「边界内一致」。"
  [timeout-ms f]
  (let [p    (promise)
        ;; bound-fn* 须在**调用方的**绑定帧内求值，故不能挪进 startVirtualThread
        task (bound-fn* (fn []
                          (deliver p (try [:ok (f)]
                                          (catch Throwable e [:err e])))))
        th   (Thread/startVirtualThread task)
        r    (deref p timeout-ms ::timeout)]
    (if (= r ::timeout)
      (do (.interrupt th) [:timeout])
      r)))

(defn get-tags
  "获取 tool function 的标签集合

   参数:
   - v: var 引用

   返回: 标签集合（set）或 nil"
  [v]
  (:tool/tags (meta v)))

(defn has-any-tag?
  "检查 tool function 是否包含任意一个指定标签

   参数:
   - v:    var 引用
   - tags: 标签集合

   返回: boolean"
  [v tags]
  (boolean (when-let [tool-tags (get-tags v)]
             (some tool-tags tags))))

;;; ============================================================
;;; Tool Var 执行辅助
;;; ============================================================

(defn validate-args
  "调用前校验工具参数（`deftool` 工具由 `invoke` 自动执行）——**单引擎**：
  **边界强转（schema 上的 `:decode/tool`）→ Malli schema 校验**（见 `im.ttalk.agent.tool-schema`）。

   - 运行时 schema 由参数声明**生成**，声明里的 `:enum` / `:minimum` / 嵌套
     `:properties` 约束自动生效；
   - 作者 `:args-schema`（可选）与生成 schema 合成，只补声明表达不了的约束
     （谓词、跨字段），不能放宽声明；
   - 校验的是补上 `:default` 之后的参数；
   - 非 `deftool` var（无运行时 schema）不校验，原样放行。

   参数:
   - v:    tool function 的 var 引用
   - args: 参数 map

   返回:
   {:valid bool :errors [string] :problems [problem] :source :malli|:none :args map}
   ——每处错误一行（带路径与期望）；`:problems` 是同一批错误的数据形状
   （`[{:path :in-str :type :value :message}]`，见 `tool-schema/explain->problems`），与 `:errors` 一一对应；
   `:args` 是**强转后**应传给工具体的参数"
  [v args]
  (let [m (meta v)]
    (if (:tool/args-validator m)
      (malli-args-check m (or args {}))
      {:valid true :errors [] :problems [] :source :none :args (or args {})})))

(defn invoke
  "执行 tool function 并返回标准结果

   参数:
   - v:       tool function 的 var 引用
   - args:    参数 map
   - context: (可选) Context 对象（{:context true} 工具的只读快照）

   返回:
   {:success bool :result any :error string (:writes {k v})}
   参数校验失败时另带 `:problems`（数据，见 `validate-args`）。
   工具返回含 :writes 的 map（{:result r :writes {k v}}）时拆出写意图，
   由批次屏障处的 reducer 折叠进共享 context（工具本身不改 context）。"
  ([v args]
   (invoke v args nil))
  ([v args context]
   ;; 先按 schema 校验必填参数：LLM 漏传时给出明确错误，而非进入函数体以 NPE 炸出
   ;; （:default 参数不在 required 中，不受影响）。声明了 :args-schema 的工具
   ;; 在这里同时完成**边界强转**——工具体拿到的是声明类型的干净值。
   (let [{:keys [valid errors problems args]} (try (validate-args v (or args {}))
                                          ;; 校验本身出意外（不该发生）也按「参数校验失败」回，⛔ 甩出 invoke
                                          (catch Throwable t
                                            {:valid false :errors [(str "参数校验出错: " (ex-message t))]}))]
     (if-not valid
       (cond-> {:success false
                :error (str "参数校验失败（" (count errors) " 处）：\n- "
                            (clojure.string/join "\n- " errors)
                            "\n请按工具的参数 schema（含 :args-schema）修正后重试。")}
         (seq problems) (assoc :problems problems))
       (try
         (let [f (var-get v)
               needs-ctx? (context-tool? v)
               raw-result (if needs-ctx?
                            (f (or args {}) context)
                            (f (or args {})))
               ;; 任意工具可返回 {:result r :writes {k v}} 声明写意图（判据：含 :writes）
               [result writes] (if (and (map? raw-result)
                                        (contains? raw-result :writes))
                                 [(:result raw-result) (:writes raw-result)]
                                 [raw-result nil])]
           (cond-> {:success true
                    :result (if (string? result) result (pr-str result))}
             (seq writes) (assoc :writes writes)))
          (catch Throwable t
            (let [{:keys [message class]} (err/contain-throwable t)]
              {:success false :error message :error-class class})))))))

