# Core API

Module: `im.ttalk/clj-agent-core`

Source: [`modules/clj-agent-core/src`](../../../modules/clj-agent-core/src)

## Facade

Namespace: `im.ttalk.agent`

The facade exposes the most common core operations without requiring callers to
know every internal namespace.

| Function | Contract |
|---|---|
| `chat` | One LLM call through the `:chat` filter chain; no tool loop |
| `chat-stream` | One streaming LLM call; opts must contain `:on-token` |
| `chat-client` | Build a ChatClient from a declarative map |
| `chat-model` | Create a ChatModel from an `ILLMProvider` |
| `call-model` | Call a ChatModel directly, bypassing filters |

## ChatClient

Namespace: `im.ttalk.agent.chat-client`

```clojure
(require '[im.ttalk.agent.chat-client :as chat-client])

(def client
  (chat-client/build-chat-client
    {:chat-model model
     :tools [#'get-weather]
     :filters [my-filter]
     :tool-manager (react/sequential-tool-calling-manager)}))
```

Important `build-chat-client` options:

| Key | Meaning |
|---|---|
| `:chat-model` | Required; the configured `IChatModel` |
| `:tools` | Vector of `deftool` vars or inline tool maps |
| `:filters` | Ordered filter definitions |
| `:tool-manager` | Tool batch execution engine |
| `:settings` | Base settings merged into each ChatRequest |
| `:state-slots` | Typed, barrier-folded state slots for parallel tools |

Invoke API:

| Function | Returns | Notes |
|---|---|---|
| `invoke-chat` | `ChatClientResponse` | Normal, non-streaming `:chat` chain |
| `invoke-chat-stream` | `ChatClientResponse` | Token callback driven by `:on-token` |
| `invoke-tool` | Normal tool result | Executes one named tool on the `:tool` chain |
| `invoke-chat-async` | Deferred async chain result | Async variant of `invoke-chat`; response filters must use `fmap`/`fbind` |
| `invoke-chat-stream-async` | Deferred async chain result | Async streaming variant |

## ChatModel

Namespace: `im.ttalk.agent.chat-model`

`create-chat-model` wraps an `ILLMProvider` and retry policy in the ChatModel
contract used by ChatClient. `FnChatModel` accepts `:chat-fn` and optional
`:stream-fn`, making it the adapter point for tests and custom transports.
`IAsyncChatModel` is optional; it is discovered with `satisfies?` and falls back
to a virtual thread when absent.

## Tools

Namespace: `im.ttalk.agent.tool`

`deftool` creates a normal Clojure function and attaches an LLM tool schema to its
var.

```clojure
(require '[im.ttalk.agent.tool :refer [deftool]])

(deftool get-weather
  "Get current weather for a city."
  [[city :string "City name"]
   [unit :string "Temperature unit" :default "celsius"]]
  {:timeout 5000}
  (format "%s: 24 %s" city unit))
```

Common tool metadata keys:

| Key | Effect |
|---|---|
| `:sensitive true` | Subject to approval when approval is enabled |
| `:timeout ms` | Enforced execution timeout |
| `:serial true` | Keep this tool out of parallel batches |
| `:return-direct true` | Return the tool result as the final answer |
| `:retry policy` | Opt into idempotent retry behavior |
| `:context true` | Add a read-only context argument to the function |
| `:args-schema schema` | Validate args with Malli before the body runs |

Parameter types are `:string`, `:int`, `:float`, `:boolean`, `:array`, and
`:object`. Before the function is invoked, args go through **boundary coercion**
and Malli validation (single engine, see `docs/tool-schema-design.md`):

| Declaration | Accepts | Becomes | Rejected |
|---|---|---|---|
| `:int` | `3`, `"3"`, `"3.0"`, `"1e3"`, `3N`, `3.0M` | `Long` | `"3.5"`, `"abc"`, `3.5`, `2.5M`, `1/2`, floats beyond 2^53 |
| `:number` | numbers (incl. `3N`, `1/2`, `2.5M`), `"3.5"`, `"1e3"` | `Double` | `"abc"`, `"1d"`, `"0x1p3"`, overflow |
| `:boolean` | booleans, `"true"` / `"false"` | boolean | `"maybe"`, `1` |
| `:string` | strings | unchanged | numbers (not converted) |

Coercion is attached to the generated Malli schema (`:decode/tool` on each typed
node, run by the named transformer `tool-schema/tool-transformer`, compiled at load
time into `:tool/args-decoder`), so it applies at **every level** — `"3"` inside
`:items {:type "integer"}` or `"true"` inside a nested object is coerced too. When any
value fails to coerce, only the coercion failures are reported. `nil` counts as "not
provided"; unknown keys are preserved. The tool body receives the coerced values —
**do not `parse-long` an `:int` parameter**, it is already a number.

Coercion per type is the multimethod `tool-schema/decode-tool-value`; hosts can register
custom declared types (return the input unchanged when it cannot be decoded):

```clojure
(defmethod tool-schema/decode-tool-value :uuid [_ v]
  (or (when (string? v) (parse-uuid v)) v))

(deftool find-order "Find an order." [[id :uuid "Order id"]] id)  ;; body gets a java.util.UUID
```

### Validation problems as data

Failed results of `tool/validate-args` / `tool/invoke`, and the `:error` map of a
chat-client tool call (var and inline tools), carry `:problems` alongside the
unchanged `:errors` lines — one problem per line, lines are derived from problems
(`tool-schema/problem->line`):

```clojure
[{:path    [:opts :tags 0]             ;; value path (Malli :in)
  :in-str  "opts.tags[0]"
  :type    :im.ttalk.agent.tool/type   ;; see below
  :value   1                           ;; original value; pr-str > 200 chars ⇒ truncated text + :truncated? true
  :message "应为字符串"}]
```

`:type` (`tool-schema/problem-types`) is one of `:im.ttalk.agent.tool/missing-key`,
`extra-key`, `type`, the coercion failures `too-long` / `exp-range` / `unsafe-float` /
`overflow` / `out-of-range`, `constraint` (declared constraints) and `author` (your
`:args-schema`). Invalid `:input-examples` throw `ex-info` with
`{:type :im.ttalk.agent/invalid-tool-args :tool name :errors […] :problems […]}`.

### Malli `:args-schema`

Parameter declarations are projected into the runtime Malli schema automatically
(`:enum` / `:minimum` / nested `:properties` all apply). Add `:args-schema` only for
what declarations cannot express: predicates, cross-field rules. The author schema is
composed with the generated one (`[:and generated author]`) and compiled at namespace
load time; invalid args are reported before the tool body runs:

```clojure
(deftool book-flight
  "Book a flight."
  [[city :string "City"]
   [days :int "Days ahead" :default 1]]
  {:args-schema [:map
                 [:city [:and :string [:re #"^[A-Za-z]+$"]]]
                 [:days [:and :int [:> 0] [:<= 30]]]]}
  (str city " " days))

(tool/invoke #'book-flight {:city "123" :days "3"})
;; => {:success false
;;     :error "参数校验失败（1 处）：\n- city: should match regex（实为 \"123\"）\n请按工具的参数 schema（含 :args-schema）修正后重试。"}
;; :days "3" is coerced to 3 first and passes.
```

- Declared constraints are generated into the runtime schema — the author schema
  cannot loosen them (intersection semantics).
- Validation sees args with `:default` values filled in, so defaulted parameters can
  stay required in the schema.
- Generated errors are Chinese (`city: 应为字符串（实为 1）`); errors from the author
  schema fall back to Malli's own messages — authorship stays with the author.
- Declared constraints become Malli built-ins (`[:int {:min :max}]`, `[:string {:min :max}]`,
  `[:sequential {:min :max} …]`, `[:re]`, `[:enum]`, `[:>]` / `[:<]`), so the generated
  schema can be inspected and exported with `malli.json-schema/transform`.
- An author schema may carry its own `:decode/tool`; it runs after the generated coercion.
- Inline tool maps (delegate tools, MCP, A2A) are validated too (validate-only, never
  coerced): their JSON Schema
  goes through a **fail-open bridge** (`tool-schema/json-schema->malli`). Recognized
  keywords compile into Malli; unknown constructs (`$ref`, `anyOf`, `oneOf`, `allOf`,
  `format`, …) degrade to `:any` — never guessed, so a legal call is never rejected.
  A schema that cannot be compiled simply disables validation for that tool (build
  time never throws). Validation reads the args; the handler still receives them
  unchanged.

### Wire dialects (`im.ttalk.agent.tool-dialect`)

The same JSON Schema can be projected into a provider dialect **without touching
validation** (pure JSON → JSON):

```clojure
(require '[im.ttalk.agent.tool-dialect :as dialect])

(dialect/transform {:type "object" :properties {:city {:type "string"}}}
                   :openai-strict)
;; => {:type "object", :properties {:city {:type ["string" "null"]}},
;;     :required ["city"], :additionalProperties false}
```

| Profile | Transform |
|---|---|
| `:default` | Identity (Claude-like wide dialect) |
| `:openai-strict` | `additionalProperties:false` everywhere, `required` = all keys and **formerly optional properties become nullable** (`type` gains `"null"`, `enum` gains `null`, `const` → `anyOf [{const} {type null}]`, `anyOf` gains a null branch), `oneOf → anyOf`, `allOf` merged in place, local `$ref` unraveled; unsupported keywords (`not`, `if/then/else`, `dependent*`, `patternProperties`, `unevaluated*`, `format` outside the allow-list) are moved into the node's description as a `约束：{…}` line |
| `:anthropic-strict` | `additionalProperties:false` everywhere, `required` untouched; unsupported constraints (numeric bounds, lengths, `minItems`/`maxItems` other than 0/1, `format` outside the allow-list, `pattern` with backreferences / lookaround / `\b` / `{n,m}` with m > 100, `not`, …) moved into the description; recursive / external `$ref`, `anyOf` next to `type`/`properties`, compound `enum`/`const` → error |
| `:gemini` | Uppercase `type`, `[x "null"]` → `nullable: true` |

Runtime validation always uses the **original** schema — constraints moved into the description are
still enforced, and an optional argument given as `null` (at any depth) is treated as absent.

#### Provider-aware strict, examples and extra wire fields

Declare `{:strict true}` on a `deftool` (or `:strict true` on an inline tool map), or pass
`:strict-tools true` in the provider / call options. The provider's wire layer picks the dialect:
OpenAI Chat Completions / Responses ⇒ `:openai-strict` + `strict: true`, Anthropic ⇒ `:anthropic-strict`
+ `strict: true`, providers without strict support ⇒ unchanged. `dialect/plan-strict` decides per tool;
a transform failure or a per-request limit overflow (`dialect/strict-limits`) sends that tool
non-strict with a warning (invariant I-6).

`:input-examples [map …]` are validated against the runtime validator at load time (deftool) or at
`build-chat-client` (inline tools) and sent only to Anthropic as `input_examples`.
`:wire-extra {:anthropic {…} :openai {…}}` is merged verbatim into that provider's tool object.

#### Tool names

Names must match `^[a-zA-Z0-9_-]{1,64}$` (the intersection of OpenAI and Anthropic). A `deftool`
symbol with `?`, `!`, `*`, `.` … throws at macro-expansion time with a suggested name; a hand-written
inline tool with an invalid name makes `build-chat-client` throw. External tools (MCP / A2A /
delegate) are sanitized with `tool/sanitize-name` (invalid chars → `_`, over 64 → truncated plus a
6-hex hash); the map carries `:wire-name` / `:original-name` and calls still use the original name.
Collisions after sanitizing get a hash suffix at `build-chat-client`.

```clojure
(require '[im.ttalk.agent.tool :as tool])
(tool/valid-name? "a.b/c")   ;; => false
(tool/sanitize-name "a.b/c") ;; => "a_b_c"
```

Hardening (mirrors OpenAI's `strict_schema.py`): node budget 100000 / depth limit
100, recursive or external `$ref` → error, **open object → error** (an explicit
`additionalProperties` other than `false` is never silently rewritten).

## Filters

Namespace: `im.ttalk.agent.filter`

Filters are assembled once and precompiled into five chains:

| Chain | Scope |
|---|---|
| `:chat` | One ChatModel request/response |
| `:tool` | One tool invocation |
| `:turn` | The whole ReAct turn |
| `:iteration` | One LLM response plus its tool batch |
| `:token-xform` | Outbound streaming token transducer |

Create a filter with `create-filter`, compose chain results with `fmap`, `fbind`,
and `fcatch`, and replace filters on an existing client with `with-filters`.

Built-ins added by the Spring AI round:
- `safeguard-turn-filter` marks its reply as a refusal. Pass `:throw? true` to throw
  `:guardrail-refusal-error` instead.
- `completion-gate-filter` and `validation-turn-filter` do not retry refusals.
- `tool-availability-filter` takes `(fn [tool-name] -> bool)` and drops unavailable
  tools from the current request's `:tools`.
- `image-retention-filter` (namespace `im.ttalk.agent.filter.image-retention`, off by
  default) takes `{:keep-last n :tools #{…}}` and keeps only the last n images in
  matching tool results, replacing older ones with `"[image from round k omitted]"`.
  It edits the send view only; stored history is untouched.

## Neutral model data

The `im.ttalk.agent.model.*` namespaces define the stable boundary:

- `model`: `ILLMProvider`, optional async provider protocol.
- `model.message`: system/user/assistant/tool message constructors and accessors.
- `model.response`: normalized `ChatResponse`, text, finish reason, and usage;
  `finish-category` (`:completed` `:truncated` `:tool-call` `:filtered` `:other`
  `:unspecified`), `response-raw-finish-reason`, `mark-refusal`, `refusal?`,
  `refusal-by`, `cacheable?`, and `throw-if-filtered!`.
- `model.request`: `ChatRequest` and immutable option helpers.
- `model.content`: multimodal text/image/file/audio parts; `parts?` and
  `split-media` (parts -> `{:text … :media […]}`) for wire translation.
- `model.error`: canonical error constructors, predicates, and formatting.
  `:content-filtered-error` covers `:guardrail-refusal-error`: `content-filtered?`
  matches both, `guardrail-refusal?` only the latter, and `content-filtered-ex`
  builds either one.
- `model.embedding`: optional embedding provider protocol.

Keep application and adapter code on these types whenever possible; vendor wire
maps should not leak above the provider layer.
