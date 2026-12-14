# Provider API

Module: `im.ttalk/clj-agent-provider`

Source: [`modules/clj-agent-provider/src`](../../../modules/clj-agent-provider/src)

## Provider factory

Namespace: `im.ttalk.agent.provider.factory.builder`

| Function | Configuration order |
|---|---|
| `create-provider` | Explicit provider type and opts only |
| `create-provider-with-defaults` | Built-in defaults, then user opts |
| `create-provider-from-env` | Environment variables |
| `create-provider-auto` | Built-in defaults, environment, then user opts |

```clojure
(require '[im.ttalk.agent.provider.factory.builder :as factory])

(def openai (factory/create-provider-from-env :openai))
(def anthropic (factory/create-provider :anthropic {:api-key "..."}))
(def compatible
  (factory/create-provider :openai-compatible
                           {:base-url "https://internal.example.com/v1"
                            :api-key "..."}))
```

Factory configuration resolution lives in
`im.ttalk.agent.provider.factory.config`; provider registration is in
`im.ttalk.agent.provider.factory.registry`.

## Supported conversation providers

| Provider key | Notes |
|---|---|
| `:openai` | OpenAI Chat Completions |
| `:openai-responses` | OpenAI Responses wire protocol |
| `:anthropic` | Anthropic Messages |
| `:deepseek`, `:zhipu`, `:ollama`, `:gemini`, `:mistral`, `:minimax` | First-class adapters |
| `:dashscope` | Alibaba Cloud DashScope |
| `:xai`, `:moonshot`, `:openrouter`, `:siliconflow` | OpenAI-compatible ecosystems |
| `:openai-compat` | Generic adapter; base URL required |
| `:mock` | Offline tests and examples |

Exact keys are provider-specific. Common keys include `:api-key`, `:base-url`,
`:model`, `:max-tokens`, `:temperature`, timeout keys, proxy settings, and
`:thinking` controls.

## Embeddings

Namespace: `im.ttalk.agent.provider.embeddings`

Embeddings use the optional `IEmbeddingProvider` protocol in
`im.ttalk.agent.model.embedding`. The provider module includes OpenAI-compatible
and DashScope-native implementations. Conversation provider support does not imply
embedding support; probe with `embedding-provider?` or equivalent checks.

## Streaming and transport

Provider stream namespaces convert vendor Server-Sent Events into neutral token
and response callbacks. `im.ttalk.agent.provider.http.stream-client` adds request
model validation, cancellation, retry classification, and canonical provider
errors.

OpenAI-compatible and Anthropic streams also emit provisional tool-call parts:
`{:tool-call-deltas [{:index :id :name :args-delta}] :partial? true}`. They exist
for live previews only. They are never executed and never stored, and they do not
count as delivered output, so they don't switch off the "retry only before the
first token" rule. The final calls come from the accumulated response. HTTP itself is delegated to `im.ttalk/clj-http`; do not instantiate vendor
HTTP clients in application code.

Wire and schema namespaces under `im.ttalk.agent.provider.wire.*` and
`im.ttalk.agent.provider.schema.*` are implementation details unless you are adding
a new provider dialect.

## Strict tools

Declare `:strict true` on a tool (a `deftool` option or a key of an inline tool map),
or pass `:strict-tools true` in the provider / call options — an explicit `:strict false`
on the tool wins. The provider's wire layer decides the dialect and whether `strict: true`
is sent:

| Provider | Dialect | Wire |
|---|---|---|
| OpenAI Chat Completions | `:openai-strict` | `function.strict: true` |
| OpenAI Responses | `:openai-strict` | flat `strict: true` |
| Anthropic (official endpoint) | `:anthropic-strict` | `strict: true`, `input_examples` |
| Other compatible endpoints (Zhipu / DeepSeek / MiniMax / DashScope …) | — | unchanged |

`:strict-dialect` (provider preset or host option) overrides the dialect; `:strict-base-url`
is used when strict only applies to a different base URL. A tool that cannot be transformed,
or that exceeds the per-request limits (Anthropic: 20 strict tools / 24 optional parameters /
16 union types; OpenAI: 10 nesting levels / 5000 properties / 1000 enum values /
120000 characters), is sent non-strict with a warning — semantics are never silently changed.

Runtime validation always uses the **original** schema: constraints that the dialect moved
into the description are still enforced, and an optional argument given as `null` (at any
depth) is treated as absent.

`:input-examples [map …]` are validated at load time (deftool) or at `build-chat-client`
(inline tools) and sent only to Anthropic. `:wire-extra {:anthropic {…} :openai {…}}` is
merged verbatim into that provider's tool object.
