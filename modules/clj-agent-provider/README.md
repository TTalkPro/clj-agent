# clj-agent-provider

LLM Provider 和 ChatModel 工厂模块

[English](#english) | 中文

## 架构概览

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                              clj-agent-provider                                   │
│                                                                              │
│   Layer 1: Provider 实现层                                                   │
│   ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐         │
│   │ OpenAI   │ │ Responses│ │Anthropic│ │ Zhipu/Gemini/Ollama ...          │
│   └──────────┘ └──────────┘ └──────────┘ └──────────┘ └──────────┘         │
│                                    ▲                                         │
│   Layer 2: Factory 工厂层 ─────────┘                                         │
│   ┌────────────────┐ ┌────────────────┐ ┌────────────────┐                  │
│   │ registry.clj   │ │ config.clj     │ │ builder.clj    │                  │
│   │ (注册表)       │ │ (配置管理)     │ │ (Provider创建) │                  │
│   └────────────────┘ └────────────────┘ └────────────────┘                  │
│                                    ▲                                         │
│   实现 core 的协议 ────────────────┘                                         │
│   ┌─────────────────────────────────────────────────────────────────┐       │
│   │   provider/*.clj 实现 im.ttalk.agent.model/ILLMProvider           │       │
│   │   （call-llm 收中立消息，内部转各厂商 wire；通用 ChatModel 在 core）│       │
│   └─────────────────────────────────────────────────────────────────┘       │
└─────────────────────────────────────────────────────────────────────────────┘
```

## 设计原则

1. **可插拔** - Provider 注册表机制支持动态添加
2. **配置灵活** - 环境变量、代码配置、默认值三级合并
3. **ChatClient 兼容** - 输出标准 `{:chat-fn :stream-fn}` ChatModel map（同步 + 流式）
4. **延迟加载** - Provider 首次使用时才注册，避免循环依赖
5. **声明式** - OpenAI 兼容 provider 一律用 `base/defprovider` 一处声明（base-url/env-key/default-model + 可选 `:api-key`/`:require-api-key?`/`:require-model?`），自动生成 config、调用函数与 `create-provider`，消除样板

## 依赖

```clojure
;; deps.edn
{:deps {im.ttalk/clj-agent-provider {:local/root "../clj-agent-provider"}}}
```

内部依赖：`clj-agent-core`（实现其 `im.ttalk.agent.model/ILLMProvider` 协议；
三个内置协议栈 —— OpenAI Chat Completions（`common/base`）、
Anthropic Messages（`anthropic`）与 OpenAI Responses（`openai-responses`）——
另实现可选协议 `IAsyncLLMProvider`，走原生异步 HTTP。
没实现它的 provider 由 `chat-model/call-async*` 用虚拟线程兜底，异步入口一样可用；
设计见 [`docs/async-chat-model-design.md`](../../docs/async-chat-model-design.md)）

外部依赖：
- cheshire/cheshire 5.12.0（JSON）
- com.taoensso/timbre 6.3.0（日志）

> HTTP 传输通过 `clj-http` 的 transport 契约注入；缺省是 JDK adapter（`java.net.http`）。
> 可选实现（如 Apache HttpClient、Netty）提供 transport map；`provider.http.*` 在其上做 provider 门面
>（JSON、canonical error、重试判据）。

## 支持的 Provider

| Provider | 关键字 | 环境变量前缀 | 说明 |
|----------|--------|-------------|------|
| OpenAI | `:openai` | `OPENAI_*` | GPT 系列，Function Call；`:parallel-tool-calls`、`:reasoning-effort`/`:verbosity`（o 系列 / GPT-5）、结构化输出（`json_object` / `json_schema`+`strict`）、多模态输出（`:modalities`/`:audio`）；prompt cache 命中归一化到 `:cache-read-tokens` |
| OpenAI Responses | `:openai-responses` | `OPENAI_RESPONSES_*` | `/v1/responses` 协议；`instructions`、扁平 function 工具、`reasoning`、`previous_response_id`、结构化输出、流式与工具回放 |
| Anthropic | `:anthropic` | `ANTHROPIC_*` | Claude 系列，Function Call；服务端 `web_search` 工具、Citations 引用、Skills（beta）、`:service-tier`、prompt caching 策略层（含 `:tool-results` / `:system-and-conversation`）、响应限流头解析（`:rate-limit`） |
| 智谱 | `:zhipu` | `ZHIPU_*` | GLM 系列（glm-5/4.7/4.6），**双协议**：OpenAI 兼容（默认，对话补全文档字段全量支持：`:thinking/:do-sample/:tool-stream/:request-id/:user-id`、预置工具 web_search/retrieval/mcp 透传）+ Anthropic 兼容（`create-anthropic-provider`）；**异步任务**：`submit-async`/`await-async-result`；历史推理**缺省不回传**（`:replay-reasoning? false`，保留式思考时选项里开；先看来源再看主机——通用 `openai-compat-provider` 给 `:provider-name :zhipu` 或地址是 bigmodel.cn / z.ai 也不回传） |
| Gemini | `:gemini` | `GOOGLE_*` | Google Gemini |
| Mistral | `:mistral` | `MISTRAL_*` | Mistral |
| DeepSeek | `:deepseek` | `DEEPSEEK_*` | deepseek-chat / reasoner，Function Call；reasoning_content → `:reasoning`；**前缀续写**（`call-prefix-completion{,-stream}`，beta）；SSE 末块 usage（含 cache hit/miss） |
| MiniMax | `:minimax` | `MINIMAX_*` | MiniMax-M 系列，**Anthropic 兼容端点**（`/anthropic/v1/messages`，Bearer 鉴权） |
| DashScope | `:dashscope` | `DASHSCOPE_*` | 阿里云百炼（通义千问等）；**原生 SSE 流式**（`X-DashScope-SSE` + `incremental_output`，专属 `stream/dashscope` 解析器） |
| Ollama | `:ollama` | `OLLAMA_*` | 本地模型 |
| xAI | `:xai` | `XAI_*` | Grok 系列（grok-4.5 / 4.3 / 4.20-reasoning） |
| Moonshot | `:moonshot` | `MOONSHOT_*` | Kimi 系列（kimi-k2.5 / k3、moonshot-v1-*）；默认国内站，国际站覆盖 `:base-url` 为 `https://api.moonshot.ai/v1` |
| OpenRouter | `:openrouter` | `OPENROUTER_*` | 多厂商聚合网关，模型 id 带厂商前缀（`openai/gpt-4o-mini`）；署名头走 `:extra-headers`、路由参数走 `:extra-body` |
| SiliconFlow | `:siliconflow` | `SILICONFLOW_*` | 硅基流动（`Qwen/Qwen3-8B`、`deepseek-ai/DeepSeek-V3` 等）；embedding 默认 `BAAI/bge-m3` |
| OpenAI 兼容 | `:openai-compat` | 自定义 | vLLM、LocalAI 等 |
| Mock | `:mock` | - | 测试用 |

## 命名空间

| 命名空间 | 说明 |
|---------|------|
| `im.ttalk.agent.provider.factory.builder` | Provider 构建器 |
| `im.ttalk.agent.provider.factory.registry` | Provider 注册表 |
| `im.ttalk.agent.provider.factory.config` | 环境变量配置管理 |
| `im.ttalk.agent.provider.openai` | OpenAI 实现 |
| `im.ttalk.agent.provider.openai-responses` | OpenAI Responses 实现 |
| `im.ttalk.agent.provider.anthropic` | Anthropic 实现（含可配置端点，支持 Anthropic 兼容服务） |
| `im.ttalk.agent.provider.zhipu` | Zhipu 实现（双协议：OpenAI 兼容 + Anthropic 兼容） |
| `im.ttalk.agent.provider.ollama` | Ollama 实现 |
| `im.ttalk.agent.provider.gemini` | Gemini 实现 |
| `im.ttalk.agent.provider.mistral` | Mistral 实现 |
| `im.ttalk.agent.provider.deepseek` | DeepSeek 实现 |
| `im.ttalk.agent.provider.minimax` | MiniMax 实现（复用 anthropic provider 的 Anthropic 兼容端点） |
| `im.ttalk.agent.provider.dashscope` | DashScope（阿里云百炼）实现 |
| `im.ttalk.agent.provider.xai` | xAI（Grok）实现 |
| `im.ttalk.agent.provider.moonshot` | Moonshot（Kimi）实现 |
| `im.ttalk.agent.provider.openrouter` | OpenRouter 聚合网关实现 |
| `im.ttalk.agent.provider.siliconflow` | SiliconFlow（硅基流动）实现 |
| `im.ttalk.agent.provider.embeddings` | Embedding provider（实现 + 工厂，与对话 provider 分开） |
| `im.ttalk.agent.provider.openai-compat-provider` | 通用 OpenAI 兼容 provider（base-url 必填） |
| `im.ttalk.agent.provider.api` | Provider 统一门面 |
| `im.ttalk.agent.provider.mock` | Mock Provider |
| `im.ttalk.agent.provider.common.base` | Provider 基座 + defprovider 宏（辅助层）；`OpenAICompatProvider` 实现 `ILLMProvider` + `IAsyncLLMProvider` |
| `im.ttalk.agent.provider.common.openai-compat` | OpenAI 兼容协议层（辅助层） |
| `im.ttalk.agent.provider.common.cache` | Anthropic prompt caching 策略层；`:cache-ttl` 可按断点给档（辅助层） |
| `im.ttalk.agent.provider.common.request-hook` | 宿主请求体钩子 `:configure-request`：发出前对最终请求体的最后一改（辅助层） |
| `im.ttalk.agent.provider.common.response-parser` | 响应归一化（辅助层） |
| `im.ttalk.agent.provider.common.memo` | 有界记忆化（schema 转换缓存，辅助层） |
| `im.ttalk.agent.provider.common.embeddings` | Embedding HTTP 调用与响应归一（OpenAI 兼容 + DashScope 原生，辅助层） |
| `im.ttalk.agent.provider.common.business-codes` | 厂商业务码表：insufficient_quota@429 / Anthropic billing_error / 智谱 1308-1311 / MiniMax 1039·2056 → `:quota-exhausted-error`，context_length_exceeded / prompt is too long → `:context-overflow-error`（辅助层） |
| `im.ttalk.agent.provider.common.rate-limit` | 统一限流快照：OpenAI `x-ratelimit-*` 与 `anthropic-ratelimit-*` 折成同一形状，挂到响应 `:rate-limit`（辅助层） |
| `im.ttalk.agent.provider.common.thinking` | thinking 档位统一：`:thinking-effort` / `:thinking-enabled` 按各家风格生成 wire，显式 `:thinking` 优先（辅助层） |
| `im.ttalk.agent.provider.anthropic-server-tools` | Anthropic 服务端工具块（web_search / code_execution）的可读视图 `describe`，不进历史 |
| `im.ttalk.agent.provider.schema.openai` | OpenAI Schema 转换（2-arity 带 strict 选项：`:openai-strict` + `function.strict`） |
| `im.ttalk.agent.provider.schema.anthropic` | Anthropic Schema 转换（2-arity 带 strict 选项：`:anthropic-strict` + `strict`、`input_examples`；框架键不上 wire） |
| `im.ttalk.agent.provider.schema.strict` | provider 感知的 strict 公共一段：选项解析 `opts`（`:strict-dialect` / `:strict-tools`）、`plan`（逐工具 strict / 降级 + warn）、框架键剥离（辅助层） |
| `im.ttalk.agent.provider.stream.openai` | OpenAI 流式处理 |
| `im.ttalk.agent.provider.stream.openai-responses` | OpenAI Responses 流式处理 |
| `im.ttalk.agent.provider.stream.anthropic` | Anthropic 流式处理 |
| `im.ttalk.agent.provider.stream.dashscope` | DashScope 原生 SSE 流式处理 |
| `im.ttalk.agent.provider.wire.{openai,openai-responses,anthropic}` | wire 格式转换（provider 内部） |
| `im.ttalk.agent.provider.http.client` | HTTP 门面（同步 / 异步；传输是 `im.ttalk.http`） |
| `im.ttalk.agent.provider.http.stream-client` | SSE 真流式（传输由 `:http-transport` 注入；本 ns 管解析、canonical error、模型核对、重试与取消） |
| `im.ttalk.agent.provider.http.retry` | 重试与错误分类（指数退避 + Retry-After） |

## 快速开始

```clojure
(require '[im.ttalk.agent.provider.factory.builder :as factory])
(require '[im.ttalk.agent.chat-model :as chat-model])

;; 1. 创建 Provider
(def provider (factory/create-provider-from-env :openai))

;; 2. 创建 ChatClient 兼容的 ChatModel
(def cm (chat-model/create-chat-model
          provider
          {:model "gpt-4"
           :max-tokens 4096
           :temperature 0.7}))

;; 3. 注册到 ChatClient（声明式）
(chat-client/build-chat-client {:chat-model cm :tools [...] :filters [...]})
```

## API 参考

### Provider 创建

```clojure
(require '[im.ttalk.agent.provider.factory.builder :as factory])

;; 基本创建
(factory/create-provider :openai)
(factory/create-provider :anthropic {:api-key "sk-..."})
(factory/create-provider :openai-responses {:api-key "sk-..." :model "gpt-5"})

;; 从环境变量创建
(factory/create-provider-from-env :openai)
;; 使用 OPENAI_API_KEY, OPENAI_BASE_URL 等

;; 使用默认配置 + 用户覆盖
(factory/create-provider-with-defaults :openai {:model "gpt-4-turbo"})

;; 自动配置（合并：默认 < 环境变量 < 用户参数）
(factory/create-provider-auto :openai {:model "gpt-4"})
(factory/create-provider-auto :openai {:api-key "sk-..."} false)  ;; 不读环境变量
```

### OpenAI Responses

`:openai-responses` 与 `:openai` 共享上层 ChatModel/Agent API，但 wire 协议独立。
默认 `base-url` 不含 `/v1`，`:api-path` 默认 `/v1/responses`；兼容网关只需覆盖
`:base-url`（例如 `http://127.0.0.1:4000`）。

```clojure
(def p (factory/create-provider :openai-responses
                                {:api-key "sk-..." :model "gpt-5"}))
;; 兼容网关 / LiteGate：
;; {:base-url "http://127.0.0.1:4000" :api-path "/v1/responses"}
```

响应中的 `output` items 会翻译成统一文本 / reasoning / tool calls；工具循环的
`function_call` 以 `:blocks` 不透明载荷回放，`reasoning` 与 message 不做跨网关
回放（部分兼容端点不支持）。

### ChatModel 创建

```clojure
(require '[im.ttalk.agent.chat-model :as chat-model])

(def cm (chat-model/create-chat-model
          provider                   ;; Provider 实例（必需）
          {:model "gpt-4"            ;; 模型名称（必需）
           :max-tokens 4096          ;; 最大 token（默认 4096）
           :temperature 0.7}))       ;; 温度（可选）

;; ChatModel 是一个 map:
;; {:chat-fn           (fn [messages opts] -> 归一化响应)   ;; 同步
;;  :stream-fn         (fn [messages opts on-token] -> normalized-response)}
;; provider 不支持流式时 :stream-fn 自动回退同步，并把全文作为单个 token emit
```

### Provider 注册表

```clojure
(require '[im.ttalk.agent.provider.factory.registry :as registry])

;; 注册自定义 Provider
(registry/register-provider! :my-provider
  (fn [opts] (create-my-provider opts)))

;; 查询
(registry/get-providers)          ;; 所有已注册 Provider
(registry/get-factory :openai)    ;; 获取工厂函数
(registry/supported-providers)    ;; 支持的类型列表
```

### HTTP transport 注入

provider 的跨实现插件边界是 `:http-transport`。缺省不变：一个包住 JDK `HttpClient` 的进程级 transport
（HTTP/1.1、虚拟线程 executor、建连 30 秒、不跟随重定向）。给 provider 配置传 transport map 后，
非流式同步、非流式 deferred、流式同步、流式 deferred 四条路径都会使用同一个注入值；OpenAI compatible、
Anthropic、OpenAI Responses、DashScope 与 embeddings 都传递这个键。

```clojure
(require '[im.ttalk.agent.provider.factory.builder :as factory]
         '[im.ttalk.http.apache :as apache]
         '[im.ttalk.http.netty :as http-netty])

(def http-transport (apache/transport {:connect-timeout-ms 10000}))
;; 宿主已有 Netty event loop 基础设施时，可换成：
;; (def http-transport (http-netty/transport {:connect-timeout-ms 10000}))

(def provider
  (factory/create-provider :openai
    {:api-key "sk-…"
     :model "gpt-4"
     :http-transport http-transport}))
```

provider 只要求 transport 满足 `im.ttalk.http.transport` 契约。transport 不解析 JSON、不判定业务码、
不重试、不核对回包模型、不解释限流头——这些仍由 `provider.http.*` 与 ChatModel 重试层负责。
transport 异常会在 provider 边界归一成现有 canonical error：IO 型失败仍表现为
`{:status 0 :error … :success? false}` 或流式 network / timeout error，`Retry-After` 与可重试判定语义不变。

旧键 `:client` **deprecated**：迁移期只接受 `java.net.http.HttpClient`，非流式也会生效（修复此前被忽略的问题）。
它不是任意 HTTP client 的插件类型；配置优先级是 `:http-transport` > `:client` > 缺省。
宿主显式创建的 transport 由宿主负责关闭。

### 配置管理

```clojure
(require '[im.ttalk.agent.provider.factory.config :as config])

;; 从环境变量加载
(config/load-config-from-env :openai)
;; => {:api-key "sk-..." :base-url "..."}

;; 验证配置
(config/validate-config :openai config-map)
;; => [:ok validated-config] 或 [:error errors]

;; 合并解析
(config/resolve-config :openai user-opts use-env?)
;; => [:ok merged-config] 或 [:error errors]

;; 默认配置
(config/get-default-config :openai)
```

### 提示词控制（采样参数）

调用 config（即传给 ChatModel / `call-llm` 的 map）按「存在才设」透传，不再强塞默认值：

```clojure
;; Anthropic
{:model "claude-opus-4-8" :max-tokens 4096
 :temperature 0.3 :top-p 0.8 :top-k 40
 :stop ["END"]                 ;; => stop_sequences
 :metadata {:user_id "u1"}
 :thinking {:type "adaptive"}} ;; 原样透传

;; OpenAI 兼容（openai / zhipu / deepseek / ...）
{:model "gpt-4" :max-tokens 512
 :temperature 0.2 :top-p 0.9
 :frequency-penalty 0.1 :presence-penalty 0.2 :seed 7 :n 1
 :tool-choice "auto" :parallel-tool-calls false  ;; 并行工具调用开关（精确透传 false）
 :reasoning-effort "high" :verbosity "low"        ;; o 系列 / GPT-5 推理与冗长度
 :modalities ["text" "audio"] :audio {:voice "alloy" :format "wav"}  ;; gpt-4o-audio 多模态输出
 :response-format {:type "json_object"}
 :extra-body {:enable_thinking false}}  ;; 各家私有字段逃生通道，直接 merge 进请求体
```

`:extra-body` 只能**加 / 覆盖**。要**删**库生成的键（kimi-k2 不收 `temperature`、k2.7-code 不收 `thinking`），
用 `:configure-request`——发出前对**最终请求体**的最后一改
（思考字段、`:extra-body`、流式的 `:stream true` 都已在场；同步 / 流式 / deferred 同一处调用；
OpenAI 兼容、Responses、Anthropic 三条线同一语义；返回非 map 当场抛）：

```clojure
{:model "kimi-k2.7-code" :temperature 0.6 :thinking-enabled true
 :configure-request (fn [payload] (dissoc payload :temperature :thinking))}
```

### 思考档位（`:thinking-effort` / `:thinking-enabled` / `:thinking-style`）

上层只写档位或开关，`common.thinking` 按各家写法生成字段；显式 `:thinking` / `:reasoning-effort` 优先。
OpenAI 兼容线的写法由 `:thinking-style` 选，缺省按 provider 预设（`:deepseek` → `:nested`，`:zhipu` / `:openai` → `:plain`，
其余 `:plain`）：

| style | `:thinking-effort :high` 时的请求体 |
|---|---|
| `:plain` | `reasoning_effort: "high"` |
| `:nested` | `thinking: {type: "enabled", reasoning_effort: "high"}` |
| `:top-level` | `thinking: {type: "enabled"}` + `reasoning_effort: "high"` |
| `:qwen` | `enable_thinking`（开 true / 关 false，流式非流式一样；档位不上线）——百炼**兼容模式**用这个 |
| `:none` | 不写 |

- **只按 provider 选、不看模型**：同一家不同模型写法不同时（Kimi K2.x 用 `thinking{type}`、K3 只认 `reasoning_effort "max"`），
  显式给 `:thinking-style` 或用 `:configure-request`。
- qwen3.8 **不写思考键也会思考**；要关请显式 `:thinking-enabled false`。
- `:dashscope` 是**原生** API，固定写 `parameters.enable_thinking`（开 true / 关 false），`:thinking-style` 只认 `:none`；
  显式 `:enable-thinking` 压过档位；`thinking_budget` 等原生私有字段走 `:extra-parameters`（并入 `parameters`）。
  流式的 `reasoning_content` 增量照 OpenAI 流的口径单独发 `:reasoning-token`。

> **流式暂定工具调用增量**（SA-05）：OpenAI 兼容流与 Anthropic 流在工具参数增量处另发
> `{:tool-call-deltas [{:index :id :name :args-delta}] :partial? true}`——只给界面预览，
> 从不被当成调用、不进记忆，也不算「已交付」（不影响首个 token 前才重试）；最终调用以累积结果为准。

### 多模态输入（图片 / PDF / 音频）

中立消息的 `:content` 除字符串外，还可以是**内容部件向量**（`im.ttalk.agent.model.content`），
由各家 wire 转换器翻译成自家形状——同一份对话历史换 provider 不用改。

```clojure
(require '[im.ttalk.agent.model.content :as content]
         '[im.ttalk.agent.model.message :as msg])

(msg/user [(content/text-part "这张图里有几只猫？")
           (content/image-part "https://example.com/cats.png")])       ;; 远端 URL
(msg/user [(content/image-part (clojure.java.io/file "cat.png"))])     ;; 本地文件（自动 base64 + 猜类型）
(msg/user [(content/image-part base64-str {:media-type "image/png"})]) ;; 内联 base64
(msg/user [(content/file-part pdf-base64 {:media-type "application/pdf" :filename "报告.pdf"})])
(msg/user [(content/audio-part wav-base64 {:media-type "audio/wav"})])
```

翻译规则与边界：

| 部件 | OpenAI 兼容 | Anthropic |
|---|---|---|
| `image/*` URL | `image_url.url` | `image` + `url` source |
| `image/*` 内联 | `image_url` 的 data URI | `image` + `base64` source（media-type 须具体，不收 `image/*`） |
| `application/pdf` 内联 | `file.file_data` | `document` + `base64` source（`:filename` → `title`） |
| `audio/*` 内联 | `input_audio`（仅 wav / mp3） | ❌ 不支持 |
| URL 形态的音频 / PDF | ❌ 不支持 | PDF 支持 url source |

- **不支持的组合抛规范错误**（`:validation-error`，不可重试），不静默丢内容——
  丢了内容模型只会答非所问，排查成本远高于当场报错。
- **厂商原生块照旧透传**：向量里 `:type` 为**字符串**的元素（Anthropic 的
  `{:type "document" ...}`、带 `cache_control` 的块等）原样发出，可与中立部件混用。
- DashScope **原生** text-generation 端点不收内容部件（qwen-vl 走另一个端点、
  形状也不同），该 provider 在边界处直接报错并指路：多模态请用 `:openai-compat`
  指向 DashScope 兼容模式 + qwen-vl 模型。

### 文本向量化（Embedding）

embedding 模型与对话模型是**两种模型**（另一个端点、另一套参数、另一份计费），
所以是独立实例、独立协议（`im.ttalk.agent.model.embedding/IEmbeddingProvider`），
不给 `ILLMProvider` 加方法。好处是**能力探测不撒谎**：没有 embedding 服务的厂商
（如 Anthropic）在表里根本没有条目，`embedding-provider?` 直接为 false。

```clojure
(require '[im.ttalk.agent.provider.embeddings :as emb])

(def e (emb/create-provider :openai))            ;; 取 OPENAI_API_KEY，默认 text-embedding-3-small
(emb/embed e ["你好" "世界"])
;; => {:embeddings [[...] [...]] :model "text-embedding-3-small"
;;     :usage {:input-tokens 8 :total-tokens 8} :provider :openai}

(emb/embed-one e {:dimensions 256} "只要一条")   ;; => [0.01 ...]

;; 自建 / 私有兼容端点
(emb/create-provider :openai-compat
  {:base-url "https://my-gw.internal/v1" :api-key "..." :model "bge-m3"})

(emb/supported-providers)
;; => [:dashscope :gemini :mistral :mock :ollama :openai :openai-compat :siliconflow :zhipu]
```

| 内置 | 默认模型 | 单次批上限 | 形状 |
|---|---|---|---|
| `:openai` | text-embedding-3-small | 2048 | OpenAI 兼容 |
| `:zhipu` | embedding-3 | 64 | OpenAI 兼容 |
| `:siliconflow` | BAAI/bge-m3 | 32 | OpenAI 兼容 |
| `:mistral` | mistral-embed | 128 | OpenAI 兼容 |
| `:gemini` | text-embedding-004 | - | OpenAI 兼容端点 |
| `:ollama` | nomic-embed-text | - | OpenAI 兼容（本地，免 key） |
| `:dashscope` | text-embedding-v3 | 10 | DashScope 原生（`input.texts` + `parameters.dimension`） |
| `:openai-compat` | 无（必填 `:model` + `:base-url`） | - | OpenAI 兼容 |
| `:mock` | mock-embedding | - | 确定性假向量，离线测试用（**无语义**） |

- 超批**自动切片**并按原序拼回，usage 逐片累加；返回向量与入参 `texts` 同序等长
  （按服务端 `index` / `text_index` 重排，不假定顺序），条数对不上宁可抛 `:parse-error`
  也不给错位向量。
- 调用时 config 覆盖实例 config：`{:model :dimensions :batch-size :timeout :retry
  :encoding-format :user :extra-headers :extra-body}`（DashScope 另有 `:text-type`）。
- 失败与 chat 路径同一套规范错误词汇（401 → `:auth-error` 且不可重试）。

### 结构化输出（OpenAI 兼容）

Responses 端点也接受 Chat 风格 `:response-format`，provider 会转换成
`text.format`；`json_schema` 的 name/schema/strict/description 保持不变。

`:response-format` 透传，支持 JSON 模式与严格 JSON Schema：

```clojure
;; 1) JSON 对象模式
{:model "gpt-4" :response-format {:type "json_object"}}

;; 2) 严格 JSON Schema（strict 强约束字段/类型）
{:model "gpt-4"
 :response-format {:type "json_schema"
                   :json_schema {:name "Person" :strict true
                                 :schema {:type "object"
                                          :properties {:name {:type "string"}
                                                       :age {:type "integer"}}
                                          :required ["name"]}}}}
```


### strict 工具（provider 感知，TS-07）

工具上声明 `:strict true`（`deftool` 选项或内联工具 map 的键），或在 provider / 调用选项上给
`:strict-tools true`（对所有工具开；工具上显式 `:strict false` 优先）。**哪种方言、带不带 `strict: true`
由 provider 的 wire 层定**（`designs/tool-schema-wire.md`）：

| provider | 方言 | 发什么 |
|---|---|---|
| OpenAI（Chat Completions，预设 `:strict-dialect :openai-strict`） | `:openai-strict` | `function.strict: true`；可选参数改可空 |
| OpenAI Responses（缺省 `:openai-strict`） | `:openai-strict` | 扁平工具 `strict: true` |
| Anthropic 官方端点（provider 名 `:anthropic`） | `:anthropic-strict` | `strict: true`；约束挪进 description；`input_examples` |
| 智谱 / DeepSeek / MiniMax / DashScope / 其余兼容端点 | 无 | 原 schema、不带 strict |

```clojure
(require '[im.ttalk.agent.provider.openai :as openai]
         '[im.ttalk.agent.provider.anthropic :as anthropic])

;; 宿主级：所有工具 strict
(openai/create-provider {:api-key "sk-..." :strict-tools true})
;; 自建网关确认认 strict：覆盖预设方言（:strict-dialect nil = 关掉）
(anthropic/create-provider {:api-key "..." :provider-name :my-gw :strict-dialect :anthropic-strict
                            :input-examples? true})
```

- **变换失败 / 超上限 ⇒ 该工具按非 strict 原样发 + 一条 warn 日志**（I-6，不静默改语义）。上限：Anthropic 每请求
  strict 工具 ≤ 20、可选参数合计 ≤ 24、联合类型合计 ≤ 16（按顺序累计）；OpenAI 单个 schema 对象嵌套 ≤ 10 层、
  属性 ≤ 5000、枚举值 ≤ 1000、名字 + 枚举 + const ≤ 120000 字符。OpenAI 线上显式不要 / 被降级的工具发 `strict: false`
  （Responses 不写 strict 会自己尝试 strict 化）。
- 运行时校验永远按**原** schema（方言挪进 description 的约束照样拒）；可选参数给 `null` 视同没给。
- `:wire-extra {:anthropic {…} :openai {…}}` 原样并进对应 provider 的工具对象（OpenAI Chat 并进 `function`）。

### 缓存控制（Anthropic prompt caching）

策略驱动，自动按渲染顺序 tools→system→messages 注入 `cache_control`（≤4 断点）：

```clojure
{:model "claude-opus-4-8"
 :cache-strategy :system-and-tools
 :cache-ttl "1h"}                   ;; nil=5min，"1h"=1小时
```

`:cache-ttl` 也可**按断点给档**（键 `:tools` / `:system` / `:conversation` / `:tool-results`，缺键或 nil = 5min）。
典型是前缀长缓存、对话尾巴短缓存（尾巴每轮被取代，付 1h 的 2× 写入费纯亏）：

```clojure
{:cache-strategy :system-and-conversation
 :cache-ttl {:system "1h" :conversation nil}}   ;; system 1h + 尾巴 5m，恰好 2 个断点
```

- 服务端规则：**长 TTL 必须排在短 TTL 之前**（渲染顺序 tools→system→messages）；违者与拼错的键一样，
  组请求时当场抛 `ex-info`（`:type :invalid-cache-ttl`），不等服务端 400。
- 任一实际断点为 `"1h"` 时自动并入 beta `extended-cache-ttl-2025-04-11`（与 `:beta` 合并去重）——
  兼容端点（MiniMax `/anthropic`）少了它会静默退回 5m。

可用策略（`:cache-strategy`）：

| 策略 | 断点位置 | 适用场景 |
|------|---------|---------|
| `:none`（默认） | 不缓存 | — |
| `:system` | system 末块 | 长系统提示 |
| `:tools` | 最后一个工具 | 工具定义大 |
| `:system-and-tools` | system + tools（2 断点） | 两者都大 |
| `:conversation` | 最后一条消息末块 | 缓存历史到当前问题前 |
| `:tool-results` | 最后一个 `tool_result` 块 | **多轮工具循环**跨轮复用工具结果 |
| `:system-and-conversation` | system + 对话历史（2 断点） | 系统提示 + 历史都长 |

命中情况见归一化 usage 的 `:cache-read-tokens` / `:cache-write-tokens`
（OpenAI 兼容协议缓存自动生效，无需 `cache-strategy`，命中同样落在 `:cache-read-tokens`）。

### Anthropic 服务端工具与限流

```clojure
(require '[im.ttalk.agent.provider.schema.anthropic :as schema])

;; web_search 服务端工具（已是 wire 格式，直接放入 tools）
(anthropic/call-anthropic
  {:model "claude-opus-4-8" :max-tokens 4096
   :service-tier "auto"}                     ;; 容量路由："auto" | "standard_only"
  messages
  [(schema/web-search-tool {:max-uses 5
                            :allowed-domains ["docs.anthropic.com"]})])
```

同步调用成功时，响应体附带 `:rate-limit`（源自 `anthropic-ratelimit-*` 头）：

```clojure
{:requests-limit 1000 :requests-remaining 999 :requests-reset "2026-..."
 :tokens-limit 80000 :tokens-remaining 48000 :tokens-reset "2026-..."
 :retry-after 30}
```

### Anthropic Citations（引用）

把可引用文档作为 `document` 内容块放入消息，模型回答时会摘引，响应 `text` 块带 `citations`：

```clojure
(require '[im.ttalk.agent.provider.schema.anthropic :as schema]
         '[im.ttalk.agent.provider.anthropic :as anthropic])

(let [resp (anthropic/call-anthropic
             {:model "claude-opus-4-8" :max-tokens 1024}
             [{:role "user"
               :content [(schema/text-document "地球绕太阳公转。" {:title "天文常识"})
                         {:type "text" :text "地球绕什么转？"}]}]
             [])]
  (anthropic/extract-citations resp))
;; => [{:type "char_location" :cited_text "..." :document_index 0
;;      :document_title "天文常识" :start_char_index .. :end_char_index ..}]
```

### Anthropic Skills（beta）

> ⚠️ Skills / code_execution 为 Anthropic **beta** 功能，需开 `anthropic-beta` 头；
> 下列 beta 标识与工具类型字符串可能随官方调整，必要时用构造器 opts 覆盖。

```clojure
(anthropic/call-anthropic
  {:model "claude-opus-4-8" :max-tokens 4096
   :beta schema/default-skills-beta                     ;; 启用相应 anthropic-beta 头
   :container (schema/skills-container                  ;; => 请求体 container.skills
                [(schema/skill "xlsx") (schema/skill "pdf")])}
  messages
  [(schema/code-execution-tool)])                       ;; Skills 通常需配代码执行工具
```

### 重试机制（opt-in）

在 config 设 `:retry` 即启用：指数退避 + 满抖动、可重试/不可重试错误二分类、尊重 `Retry-After`：

```clojure
{:model "..." :retry {:max-retries 3 :base-delay 1000 :multiplier 2.0 :max-delay 30000}}
{:model "..." :retry true}   ;; 用默认配置
;; 不设 :retry 则零开销、不改变默认行为
```

可重试：408/409/425/429/5xx/529 及网络层错误；不可重试：其余 4xx。
失败抛 `ex-info`，data 含 `:status :request-id :retryable? :headers`。

### Anthropic 兼容端点（复用 anthropic provider）

`anthropic` provider 的端点可配置（base-url / 路径 / 鉴权方式 / 版本头），
任何「Anthropic Messages API 兼容」的服务都能直接复用其请求/响应/流式/工具调用/
缓存/重试机制。MiniMax 即按此实现：

```clojure
(anthropic/create-provider
  {:provider-name :minimax
   :base-url "https://api.minimaxi.com"
   :api-path "/anthropic/v1/messages"
   :auth-scheme :bearer        ;; :x-api-key（官方）| :bearer（MiniMax 等）
   :anthropic-version nil       ;; nil 则不发送该头
   :api-key "..."})
```

MiniMax 用 `MiniMax-M2.7` 等推理模型，Anthropic 格式下推理内容独立成块，
`extract-text` 直接得到干净答案；流式也能拿到 usage（含 cache token）。

## 环境变量

```bash
# OpenAI
export OPENAI_API_KEY="sk-..."
export OPENAI_BASE_URL="https://api.openai.com/v1"  # 可选
export OPENAI_MODEL="gpt-4"                          # 可选

# Anthropic
export ANTHROPIC_API_KEY="sk-ant-..."
export ANTHROPIC_MODEL="claude-3-5-sonnet-20241022"

# 智谱
export ZHIPU_API_KEY="..."
export ZHIPU_MODEL="glm-4"

# Gemini
export GOOGLE_API_KEY="..."

# Mistral
export MISTRAL_API_KEY="..."

# DeepSeek
export DEEPSEEK_API_KEY="sk-..."

# MiniMax
export MINIMAX_API_KEY="..."

# DashScope（阿里云百炼）
export DASHSCOPE_API_KEY="sk-..."

# xAI (Grok)
export XAI_API_KEY="xai-..."

# Moonshot (Kimi)
export MOONSHOT_API_KEY="sk-..."

# OpenRouter
export OPENROUTER_API_KEY="sk-or-..."

# SiliconFlow（硅基流动）
export SILICONFLOW_API_KEY="sk-..."

# Ollama（本地部署，无需 API Key）
export OLLAMA_BASE_URL="http://localhost:11434"
```

## 扩展自定义 Provider

```clojure
;; 1. 实现 Provider 创建函数
(defn create-my-provider
  ([] (create-my-provider {}))
  ([opts]
   (let [api-key (or (:api-key opts) (System/getenv "MY_API_KEY"))]
     {:provider-type :my-provider
      :api-key api-key
      :base-url (:base-url opts "http://localhost:8000")})))

;; 2. 注册到 Registry
(registry/register-provider! :my-provider create-my-provider)

;; 3. 使用
(def provider (factory/create-provider :my-provider {:api-key "..."}))
(def cm (chat-model/create-chat-model provider {:model "my-model"}))
```

---

<a name="english"></a>

## English

### Overview

`clj-agent-provider` provides a unified LLM provider integration layer with:

- **Provider Registry**: Lazy-loaded provider registration
- **Factory Builder**: Multiple creation methods (manual, env vars, auto-merge)
- **ChatModel Creation**: Wraps providers into ChatClient-compatible `{:chat-fn :stream-fn}` maps
- **Schema Translation**: Request/response format translation for each provider

### Supported Providers

OpenAI, Anthropic, Zhipu, DeepSeek, MiniMax, DashScope (Alibaba), Gemini, Mistral, Ollama, OpenAI-compatible, Mock

### Key APIs

```clojure
(require '[im.ttalk.agent.provider.factory.builder :as factory])
(require '[im.ttalk.agent.chat-model :as chat-model])

(def provider (factory/create-provider-from-env :openai))
(def cm (chat-model/create-chat-model provider {:model "gpt-4"}))
```

- `factory/create-provider` - Create by type with opts
- `factory/create-provider-from-env` - Create from environment variables
- `factory/create-provider-auto` - Smart config resolution
- `chat-model/create-chat-model` - Create ChatClient-compatible ChatModel
- `registry/register-provider!` - Register custom providers

Strict tools are provider-aware: declare `:strict true` on a tool (or `:strict-tools true` on the
provider / call options) and the wire layer picks the dialect — OpenAI Chat / Responses ⇒ `:openai-strict`
+ `strict: true`, Anthropic ⇒ `:anthropic-strict` + `strict: true` (+ `input_examples`), other compatible
endpoints ⇒ unchanged. A tool that cannot be transformed or exceeds the per-request limits is sent
non-strict with a warning (`im.ttalk.agent.provider.schema.strict`).

Providers accept `:http-transport` as the cross-implementation HTTP plugin boundary;
the legacy `:client` remains JDK-only and deprecated.
