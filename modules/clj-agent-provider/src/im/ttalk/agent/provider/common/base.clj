(ns im.ttalk.agent.provider.common.base
  "OpenAI 兼容 Provider 基础模块

   为所有 OpenAI 兼容的 LLM Provider 提供统一的基础实现。
   支持: OpenAI, ZhiPu, Ollama, Gemini, Mistral 等。

   主要功能：
   - 统一的 API 调用包装
   - 通用的 Provider Record 实现
   - 配置管理

   使用示例：

   (require '[im.ttalk.agent.provider.common.base :as base])

   ;; 创建配置
   (def config (base/make-config
                 :openai
                 \"https://api.openai.com/v1\"
                 \"OPENAI_API_KEY\"))

   ;; 创建 Provider
   (def provider (base/create-provider config))"
  (:require [clojure.string :as str]
            [im.ttalk.agent.model :as proto]
            [im.ttalk.agent.provider.schema.openai :as schema]
            [im.ttalk.agent.provider.common.response-parser :as parser]
            [im.ttalk.agent.provider.wire.openai :as wire]
            [im.ttalk.agent.provider.common.openai-compat :as compat]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 配置构建
;;; ============================================================

(defn make-config
  "创建 Provider 配置

   参数：
   - provider-name: Provider 名称 (keyword)
   - base-url:      API 基础 URL（不含 endpoint 路径）
   - env-key:       API Key 的环境变量名

   可选参数：
   - :endpoint      API 端点路径 (默认 \"/chat/completions\")
   - :timeout       请求超时 (毫秒, 默认 120000)
   - :default-model 默认模型名称
   - :replay-reasoning? 历史 assistant 的推理原文要不要回传（`reasoning_content`）；不给 = 回传（见 `replay-reasoning?`）

   返回：
   配置 atom"
  [provider-name base-url env-key & {:keys [endpoint timeout default-model strict-dialect strict-base-url replay-reasoning?]
                                      :or {endpoint "/chat/completions"
                                           timeout 120000}}]
  (atom (cond-> {:provider-name provider-name
                 :api-key (System/getenv env-key)
                 :env-key env-key
                 :base-url base-url
                 :endpoint endpoint
                 :timeout timeout
                 :default-model default-model}
          ;; provider 认的 strict 方言（预设声明；缺省不认 ⇒ 工具不带 strict）
          strict-dialect (assoc :strict-dialect strict-dialect)
          ;; 认 strict 但 strict 只在另一个端点生效（DeepSeek：/beta）——带 strict 工具的请求改走这里
          strict-base-url (assoc :strict-base-url strict-base-url)
          ;; 预设声明了回不回传推理（智谱：不回传）——宿主可在 create-provider 选项里覆盖
          (some? replay-reasoning?) (assoc :replay-reasoning? (boolean replay-reasoning?)))))

(def ^:private no-replay-providers
  "历史推理不回传的 provider 名（来源）：智谱。"
  #{:zhipu})

(def ^:private no-replay-hosts
  "历史推理不回传的端点主机（本身或其子域）：智谱国内 / 国际。"
  ["bigmodel.cn" "z.ai"])

(defn- host-of ^String [url]
  (try (or (.getHost (java.net.URI. (str url))) "") (catch Exception _ "")))

(defn replay-reasoning?
  "这个 provider 实例要不要把历史 assistant 的推理原文（`reasoning_content`）带回去。

   缺省回传：DeepSeek 思考模式带 tools 时**必须**回传，缺了 400。
   不需要回传的家（智谱 GLM：服务端缺省 clear_thinking，回传的推理照样计入 prompt）不回传——
   每轮推理不再进下一次请求，会话内未命中与 prompt 长度都省。**先看来源、再看主机**：
   1. config 里显式给了 `:replay-reasoning?`（预设声明 / create-provider 选项）⇒ 照它；
   2. provider 名是 `:zhipu`（智谱预设，或宿主经通用 `openai-compat-provider` 给了 `:provider-name :zhipu`）⇒ 不回传；
   3. `:base-url` 的主机是 bigmodel.cn / z.ai（含子域）⇒ 不回传；
   其余回传。⇒ 智谱预设把地址换成中转站 / 本机代理照样认得出；通用 provider 直连智谱地址也认得出。
   捕获（IReplayableResponse）不受影响：载荷照旧挂在消息上，宿主落库 / 换家回放都还在。"
  [config]
  (let [c @config]
    (if (contains? c :replay-reasoning?)
      (boolean (:replay-reasoning? c))
      (let [h (host-of (:base-url c))]
        (not (or (contains? no-replay-providers (:provider-name c))
                 (some #(or (= h %) (.endsWith h (str "." %))) no-replay-hosts)))))))

(defn- wire-messages
  "中立消息 → OpenAI wire messages（按这个实例的回传开关）。"
  [config messages]
  (:messages (wire/neutral->wire messages {:replay-reasoning? (replay-reasoning? config)})))

(def ^:private strict-config-keys
  "provider 实例 config 里与 strict 相关、要并进每次调用 config 的键（调用 config 优先）。"
  [:strict-dialect :strict-tools])

(defn- join-url
  "base-url + endpoint（去 base 尾斜线、补 endpoint 头斜线）。"
  [base-url endpoint]
  (let [base (str/replace (or base-url "") #"/+$" "")
        ep (if (str/starts-with? (or endpoint "") "/") endpoint (str "/" endpoint))]
    (str base ep)))

(defn- strict-call-config
  "并进每次调用 config 的 strict 键；provider 声明了 `:strict-base-url` 时另给 `:strict-api-url`
   （带 strict 工具的请求改走的完整 URL，见 compat/effective-api-url）。"
  [cfg]
  (cond-> (select-keys cfg strict-config-keys)
    (:strict-base-url cfg) (assoc :strict-api-url (join-url (:strict-base-url cfg) (:endpoint cfg)))))

(defn update-config!
  "更新配置

   参数：
   - config: 配置 atom
   - opts:   要合并的选项

   返回：
   更新后的配置值"
  [config opts]
  (swap! config merge opts))

(defn get-api-key
  "获取 API Key

   优先使用配置中的值，否则从环境变量读取"
  [config]
  (or (:api-key @config)
      (System/getenv (:env-key @config))))

(defn get-api-url
  "构建完整 API URL

   将 base-url 和 endpoint 拼接为完整的 API 请求地址。
   去除 base-url 尾部斜线以避免重复。

   参数：
   - config: Provider 配置 atom

   返回：
   完整的 API URL 字符串"
  [config]
  (let [{:keys [base-url endpoint]} @config
        base (str/replace (or base-url "") #"/+$" "")
        ep (if (str/starts-with? (or endpoint "") "/")
             endpoint
             (str "/" endpoint))]
    (str base ep)))

;;; ============================================================
;;; 通用 API 调用
;;; ============================================================

(defn call-api
  "调用 API（同步）

   参数：
   - config:   Provider 配置 atom
   - llm-config: LLM 调用配置 {:model ... :max-tokens ...}
   - messages: 消息列表
   - tools:    工具列表

   返回：
   API 响应"
  [config llm-config messages tools]
  (let [cfg @config]
    (compat/call-api
      (get-api-url config)
      (get-api-key config)
      ;; provider 名下发给 compat：错误归一（:provider）与业务码表认家都靠它
      (merge {:provider-name (:provider-name cfg)} (strict-call-config cfg) llm-config)
      messages
      tools
      {:timeout (:timeout cfg)})))

(defn call-api-stream
  "流式调用 API（同步）

   参数：
   - config:    Provider 配置 atom
   - llm-config: LLM 调用配置
   - messages:  消息列表
   - tools:     工具列表
   - on-token:  Token 回调函数

   返回：
   最终完整响应"
  [config llm-config messages tools on-token]
  (let [cfg @config]
    (compat/call-api-stream
      (get-api-url config)
      (get-api-key config)
      ;; provider 名下发给 compat：错误归一（:provider）与业务码表认家都靠它
      (merge {:provider-name (:provider-name cfg)} (strict-call-config cfg) llm-config)
      messages
      tools
      on-token
      {:timeout (:timeout cfg)})))

(defn call-api-deferred
  "异步调用 API（返回 deferred<响应体>）——`call-api` 的孪生。

   2026-09-03 取代了旧的 callback 式 `call-api-async`：那套零调用点、把裸 HTTP
   map 交给回调、绕过 wire 转换与归一化，接不进 filter 链
   （docs/async-chat-model-design.md §0）。"
  [config llm-config messages tools]
  (let [cfg @config]
    (compat/call-api-deferred
      (get-api-url config)
      (get-api-key config)
      ;; provider 名下发给 compat：错误归一（:provider）与业务码表认家都靠它
      (merge {:provider-name (:provider-name cfg)} (strict-call-config cfg) llm-config)
      messages
      tools
      {:timeout (:timeout cfg)})))

(defn call-api-stream-deferred
  "异步流式调用 API（返回 deferred<最终响应>）——`call-api-stream` 的孪生。"
  [config llm-config messages tools on-token]
  (let [cfg @config]
    (compat/call-api-stream-deferred
      (get-api-url config)
      (get-api-key config)
      ;; provider 名下发给 compat：错误归一（:provider）与业务码表认家都靠它
      (merge {:provider-name (:provider-name cfg)} (strict-call-config cfg) llm-config)
      messages
      tools
      on-token
      {:timeout (:timeout cfg)})))

;;; ============================================================
;;; 通用 Provider Record
;;; ============================================================

(defrecord OpenAICompatProvider [config]
  proto/ILLMProvider

  (provider-name [_]
    (:provider-name @config))

  ;; 协议以中立消息为边界：内部转 OpenAI wire 格式
  (call-llm [_ llm-config messages tools]
    (call-api config llm-config (wire-messages config messages) tools))

  (call-llm-stream [_ llm-config messages tools on-token]
    (call-api-stream config llm-config (wire-messages config messages) tools on-token))

  (extract-tool-calls [_ response]
    (parser/extract-tool-calls response))

  (extract-text [_ response]
    (parser/extract-text response))

  (build-tool-result [_ tool-id content]
    (compat/build-tool-result tool-id content))

  (supports-function-calling? [_] true)

  (supports-stream? [_] true)

  (tool->schema [_ tool]
    (schema/tool->schema tool))

  ;; 不透明回放载荷（可选协议）：响应带 reasoning_content（DeepSeek / GLM / Kimi / Qwen 等思考模式）
  ;; ⇒ 抽成 :openai-reasoning，下一轮 wire/openai 原样带回 `reasoning_content`。
  ;; DeepSeek 带 tools 时缺了直接 400；只在有推理原文时捕获，其余响应照旧走重建路径。
  ;; 发不发由实例的 :replay-reasoning? 决定（见 replay-reasoning?）；捕获始终做。
  proto/IReplayableResponse
  (replay-blocks [_ raw-response]
    (let [r (get-in raw-response [:choices 0 :message :reasoning_content])]
      (when (and (string? r) (seq r))
        {:format :openai-reasoning :data r})))

  ;; 原生异步（可选协议）：wire 转换与同步分支逐字相同，只换传输那一层。
  ;; **同一个 defrecord 里协议名只能出现一次**（重复会让先前那组方法变抽象），
  ;; 故整块放最后。
  proto/IAsyncLLMProvider
  (call-llm-async [_ llm-config messages tools]
    (call-api-deferred config llm-config (wire-messages config messages) tools))

  (call-llm-stream-async [_ llm-config messages tools on-token]
    (call-api-stream-deferred config llm-config (wire-messages config messages)
                              tools on-token)))

;;; ============================================================
;;; 工厂函数
;;; ============================================================

(defn create-provider
  "从配置创建 Provider

   参数：
   - config: Provider 配置 atom

   返回：
   OpenAICompatProvider 实例"
  [config]
  (->OpenAICompatProvider config))

(defn create-provider-with-opts
  "创建 Provider 并应用额外选项

   参数：
   - config: 默认配置 atom（共享的 provider 默认值，只读快照）
   - opts:   额外选项（每实例独立，如 :api-key / :base-url）

   返回：
   OpenAICompatProvider 实例

   注意：每个实例持有从默认值快照 + opts 派生的**独立** config atom，
   绝不就地 mutate 共享的全局默认 atom——否则多实例（多租户 / 多 key /
   主备 key）会互相覆盖、并发创建有竞态。"
  [config opts]
  (->OpenAICompatProvider (atom (merge @config opts))))

;;; ============================================================
;;; 便捷宏：定义 Provider
;;; ============================================================

(defmacro defprovider
  "定义 OpenAI 兼容的 Provider —— 一处声明，消除各 provider 重复样板。

   必需：
   - :base-url       API 基础 URL
   - :env-key        API Key 的环境变量名

   可选：
   - :endpoint       API 端点路径（默认 \"/chat/completions\"）
   - :timeout        请求超时毫秒（默认 120000）
   - :default-model  默认模型名
   - :strict-dialect 该 provider 认的 strict 方言（如 OpenAI 官方 `:openai-strict`）；不给 = 不认 strict，
                     工具一律不带 `strict`（宿主可在 create-provider 选项里覆盖）
   - :strict-base-url strict 只在另一个基础 URL 生效时给（DeepSeek：`https://api.deepseek.com/beta`）——
                     这一次请求里有工具带 `strict: true` 才改走它，其余请求照旧
   - :replay-reasoning? 历史推理要不要回传；不给 = 回传（智谱给 false，宿主可在 create-provider 选项里覆盖）
   - :api-key        预置 API Key（如本地 Ollama 用 \"ollama\"）
   - :require-api-key?  创建时校验 api-key 非空，缺失抛错（gemini/mistral）
   - :require-model?    创建时校验 :model 必填，缺失抛错（ollama）

   用法：
   (defprovider openai
     :base-url \"https://api.openai.com/v1\"
     :env-key \"OPENAI_API_KEY\"
     :default-model \"gpt-4\")

   生成：default-config、call-<name>{,-stream,-async,-stream-async}、create-provider。"
  [provider-name & {:keys [base-url env-key endpoint timeout default-model strict-dialect strict-base-url
                           replay-reasoning? api-key require-api-key? require-model?]
                    :or {endpoint "/chat/completions"
                         timeout 120000}}]
  (let [name-str (name provider-name)
        config-sym (symbol "default-config")
        call-fn (symbol (str "call-" name-str))
        call-stream-fn (symbol (str "call-" name-str "-stream"))
        call-async-fn (symbol (str "call-" name-str "-async"))
        call-stream-async-fn (symbol (str "call-" name-str "-stream-async"))
        ;; 显式 gensym：需跨嵌套 syntax-quote 引用，不能用 auto-gensym
        cfg (gensym "cfg")
        opts (gensym "opts")
        prov (gensym "prov")]
    `(do
       ;; 配置
       (def ~config-sym
         ~(str "默认 " name-str " 配置")
         (let [~cfg (make-config ~(keyword provider-name) ~base-url ~env-key
                                 :endpoint ~endpoint
                                 :timeout ~timeout
                                 :default-model ~default-model
                                 :strict-dialect ~strict-dialect
                                 :strict-base-url ~strict-base-url
                                 :replay-reasoning? ~replay-reasoning?)]
           ~@(when api-key [`(update-config! ~cfg {:api-key ~api-key})])
           ~cfg))

       ;; 同步调用
       (defn ~call-fn
         ~(str "调用 " name-str " API（同步）")
         [config# messages# tools#]
         (call-api ~config-sym config# messages# tools#))

       ;; 流式调用
       (defn ~call-stream-fn
         ~(str "流式调用 " name-str " API")
         [config# messages# tools# on-token#]
         (call-api-stream ~config-sym config# messages# tools# on-token#))

       ;; 异步调用（deferred）——2026-09-03 取代 callback 式旁路，见 call-api-deferred
       (defn ~call-async-fn
         ~(str "异步调用 " name-str " API（返回 deferred<响应体>）")
         [config# messages# tools#]
         (call-api-deferred ~config-sym config# messages# tools#))

       ;; 异步流式调用（deferred）
       (defn ~call-stream-async-fn
         ~(str "异步流式调用 " name-str " API（返回 deferred<最终响应>）")
         [config# messages# tools# on-token#]
         (call-api-stream-deferred ~config-sym config# messages# tools# on-token#))

       ;; 工厂函数
       (defn ~'create-provider
         ~(str "创建 " name-str " Provider")
         ([] (~'create-provider {}))
         ([~opts]
          ~@(when require-model?
              [`(when-not (:model ~opts)
                  (throw (ex-info ~(str name-str " provider requires :model option")
                                  {:required :model})))])
          (let [~prov (create-provider-with-opts ~config-sym ~opts)]
            ;; 校验实例自身的 config（含本次 opts 的 :api-key），不是共享默认 atom
            ~@(when require-api-key?
                [`(when (clojure.string/blank? (get-api-key (:config ~prov)))
                    (throw (ex-info ~(str name-str " provider requires :api-key or " env-key)
                                    {:required :api-key})))])
            ~prov))))))

