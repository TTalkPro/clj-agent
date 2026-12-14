(ns im.ttalk.agent.provider.schema.strict
  "provider 感知的 strict（TS-07，`designs/tool-schema-wire.md` §1）：wire 层的公共一段。

   core 只管声明（工具上的 `:strict` / `:input-examples` / `:wire-extra`）与纯函数方言
   （`im.ttalk.agent.tool-dialect`）；**哪种方言、带不带 `strict: true`** 由 provider 的 wire 层定：

   | provider | 方言 | 依据 |
   |---|---|---|
   | OpenAI（Chat Completions / Responses） | `:openai-strict` | 预设 `:strict-dialect` |
   | Anthropic | `:anthropic-strict` | provider 名为 `:anthropic` |
   | 其它 OpenAI 兼容 / Anthropic 兼容（智谱、MiniMax、DashScope 原生…） | 不带 strict | 拿不准的缺省不带 |

   宿主在 provider 选项或调用选项上可给：
   - `:strict-tools true`——对所有工具开 strict（工具上显式 `:strict false` 优先）；
   - `:strict-dialect :openai-strict | :anthropic-strict | nil`——覆盖预设（自建网关确认认 strict 时用）。

   变换失败 / 超上限 ⇒ 该工具按非 strict 原样发 + 一条 warn 日志（I-6）。转换结果按工具列表有界缓存，
   同一份列表的 warning 只记一次。"
  (:require [im.ttalk.agent.tool :as tool]
            [im.ttalk.agent.tool-dialect :as dialect]
            [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)

(def framework-keys
  "框架自己的工具键（声明 / 调度用）——**不发**到 wire 上。Anthropic 的「已带 `:input_schema` 就原样透传」
   曾经把 A2A / delegate 工具的 `:timeout` 原样发了出去。"
  (into [:handler :timeout :serial :retry :return-direct :sensitive :tags :category :context
         :wire-name :original-name]
        tool/wire-attr-keys))

(defn strip-framework-keys
  "去掉框架键，留下 wire 键（`:name` `:description` `:input_schema` 与宿主手写的 `cache_control` 一类）。"
  [t]
  (apply dissoc t framework-keys))

(defn opts
  "从 provider / 调用的合并 config 读 strict 选项：`{:dialect … :strict-tools bool}`。

   `:strict-dialect` 在 config 里（哪怕是 nil）就以它为准，否则用 provider 的缺省方言 `default-dialect`。"
  [config default-dialect]
  {:dialect (if (contains? config :strict-dialect) (:strict-dialect config) default-dialect)
   :strict-tools (boolean (:strict-tools config))})

(defn plan
  "`tool-dialect/plan-strict` + 把降级原因记成 warn 日志。"
  [tools strict-opts]
  (let [p (dialect/plan-strict tools strict-opts)]
    (doseq [w (keep :warning p)]
      (log/warn w))
    p))

(defn tool-name
  "工具名 → 字符串。"
  [n]
  (if (keyword? n) (name n) n))
