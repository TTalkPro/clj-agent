(ns im.ttalk.agent.provider.schema.openai
  "OpenAI Schema 转换

   将工具定义转换为 OpenAI Function Call 格式。

   使用示例：

   (require '[im.ttalk.agent.provider.schema.openai :as schema])

   ;; 转换单个工具
   (schema/tool->schema {:name :calculator
                         :description \"计算器\"
                         :parameters {...}})

   ;; 批量转换
   (schema/tools->schemas tools)"
  (:require [im.ttalk.agent.provider.common.memo :as memo]
            [im.ttalk.agent.provider.schema.strict :as strict]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; Schema 转换
;;; ============================================================

(defn tool->schema
  "将工具定义转换为 OpenAI function 格式

   参数：
   - tool: 工具定义 map
     {:name :keyword
      :description \"...\"
      :parameters {...}}

   返回：
   OpenAI 格式的 function schema
   {:type \"function\"
    :function {:name \"...\" :description \"...\" :parameters {...}}}

   说明：
   - 兼容两种参数键名：OpenAI 风格 :parameters 与 Anthropic/deftool 风格
     :input_schema（deftool 宏生成的 schema 用后者）—— 二者均归一化到
     OpenAI function 的 :parameters，避免 OpenAI 路径下工具参数被静默丢成空对象。

   示例：
   (tool->schema {:name :calculator
                  :description \"执行数学计算\"
                  :parameters {:type \"object\"
                               :properties {:expr {:type \"string\"}}}})"
  [{:keys [name description parameters input_schema wire-extra]}]
  {:type "function"
   ;; :wire-extra {:openai {…}} 原样并进 function 对象（宿主的逃生口，designs/tool-schema-wire.md §1）
   :function (merge {:name (if (keyword? name) (clojure.core/name name) name)
                     :description description
                     :parameters (or parameters input_schema {:type "object" :properties {}})}
                    (when (map? (:openai wire-extra)) (:openai wire-extra)))})

(defn- planned->schema
  "`strict/plan` 的一项 → OpenAI function 工具：strict 的带 `strict: true` 与变换后的 schema。"
  [{:keys [tool wire? strict? opt-out? schema]}]
  (if wire?
    tool
    (let [t (tool->schema (assoc tool :parameters schema))]
      (cond
        ;; strict 放在 wire-extra 之前：宿主显式写了 :openai {:strict …} 仍以它为准
        strict? (update t :function #(merge {:strict true} %))
        ;; 显式不要 / 被降级：明说 false（Responses 不写 strict 会自己尝试 strict 化）
        opt-out? (update t :function #(merge {:strict false} %))
        :else t))))

(defn schema->tool
  "将 OpenAI function schema 转换为工具定义

   参数：
   - schema: OpenAI schema map

   返回：
   标准工具定义

   示例：
   (schema->tool {:type \"function\"
                  :function {:name \"calculator\" ...}})"
  [{:keys [function]}]
  {:name (keyword (:name function))
   :description (:description function)
   :parameters (:parameters function)})

(defn wire-tool?
  "工具是否已是 wire 格式（带 :type 的预置/原生工具），无需转换

   覆盖 GLM 的 web_search / retrieval / mcp、OpenAI 原生 function wire 格式等。"
  [tool]
  (and (map? tool) (contains? tool :type)))

(def ^:private convert-tools
  (memo/bounded
    (fn [tools] (mapv (fn [t] (if (wire-tool? t) t (tool->schema t))) tools))
    32))

(def ^:private convert-tools-strict
  (memo/bounded
    (fn [[tools strict-opts]] (mapv planned->schema (strict/plan tools strict-opts)))
    32))

(defn tools->schemas
  "批量转换工具定义为 OpenAI schemas

   - 简单定义 {:name :description :parameters} -> 包装为 function 格式
   - 已带 :type 的 wire 格式（如 GLM {:type \"web_search\" ...}、
     {:type \"retrieval\" ...}、{:type \"mcp\" ...}）-> 原样透传

   参数：
   - tools: 工具定义列表
   - strict-opts（可选）：`{:dialect :openai-strict | nil :strict-tools bool}`（见 `schema.strict/opts`）——
     要 strict 的工具按 `:openai-strict` 变换并带 `function.strict: true`；变换失败 / 超上限的按非 strict 发 + warn。
     不给 = 一律不 strict（不认 strict 的 provider 走这个）

   转换结果按 tools 列表（与 strict-opts）有界缓存：chat-client 常驻的工具列表在 ReAct 循环
   每轮 LLM 调用时重复转换，缓存后同一列表只转一次。

   返回：
   OpenAI schema 列表"
  ([tools]
   (convert-tools tools))
  ([tools strict-opts]
   (if (:dialect strict-opts)
     (convert-tools-strict [(vec tools) strict-opts])
     (convert-tools tools))))

(defn schemas->tools
  "批量转换 OpenAI schemas 为工具定义

   参数：
   - schemas: OpenAI schema 列表

   返回：
   工具定义列表"
  [schemas]
  (mapv schema->tool schemas))
