# 工具 schema 对齐 provider 文档：provider 感知的 strict、Anthropic 方言、工具名（TS-05～TS-08）

> 起因：[feedbacks/2026-12-14-tool-schema-vs-provider-docs.md](../feedbacks/2026-12-14-tool-schema-vs-provider-docs.md)
> 前序：[docs/tool-schema-design.md](../docs/tool-schema-design.md)（1.0：单源双投影 / 单引擎 / 方言层 / fail-open 桥）
> 同轮：beamai `designs/tool_schema_wire.md`（同一套决定的 Erlang 版）
> 状态：✅ 已实现（2026-12-14，用户定四条都做）。落地记录见各 tasks/TS-05～TS-08.md 的「落地」节

## 0. 不变量（沿用 1.0）

- I-1～I-5 照旧：声明是唯一事实源；运行时校验只走 Malli，**永远按原 schema**（方言删掉的约束运行时仍然校验）；
  方言是纯函数 JSON → JSON；外来 schema fail-open。
- 新增 **I-6**：wire 降级只能「不带 strict 原样发」，不能静默改语义——变换失败 / 超上限 ⇒ 该工具非 strict 发送 + warning（带工具名与原因）。

## 1. provider 感知的 strict（TS-07）

- 声明：deftool 属性 `:strict true`；内联工具（delegate / MCP / A2A / 手写 map）`:strict true`；宿主级 provider 选项
  `:strict-tools true`（对所有工具开；工具上显式 `:strict false` 优先）。缺省全关（行为不变）。
- 发送时由 **provider 的 wire 层**选方言：OpenAI 兼容 Chat Completions 与 Responses ⇒ `:openai-strict` + `strict: true`；
  Anthropic ⇒ `:anthropic-strict` + `strict: true`；其它（DashScope 原生、智谱等不认 strict 的）⇒ 原 schema、不带 strict。
  `openai-compat` 是否带 strict 由 provider 预设声明（OpenAI 官方 / OpenRouter / DeepSeek 等按各自文档；拿不准的缺省不带）。
  **落地（2026-12-14，与 beamai 对齐）**：DeepSeek 预设 `:strict-dialect :openai-strict` + `:strict-base-url
  "https://api.deepseek.com/beta"`——这一次请求里有工具带 `strict: true` 才改走 beta 端点（`compat/effective-api-url`），
  其余请求照旧；OpenRouter / xAI 文档查不到 strict，不带。
- 已有 `tool-dialect/transform` 保留为公开函数；core 不再在注册时决定方言（core 不知道 provider）。
- 每请求上限预检（`:anthropic-strict`）：strict 工具 ≤ 20、全部 strict schema 可选参数合计 ≤ 24、联合类型合计 ≤ 16；
  超了按工具顺序把超出的那些降级为非 strict（I-6）。OpenAI：单个 schema 嵌套 ≤ 10 层、属性 ≤ 5000、枚举值 ≤ 1000、
  名字 + 枚举 + const 字符 ≤ 120000，超了该工具降级。
- 附加字段：deftool / 内联工具 `:input-examples [map …]`（注册期按运行时校验器校验每个例子，不合 ⇒ 加载期抛 / 内联装配报错）；
  通用逃生口 `:wire-extra {:anthropic {...} :openai {...}}` 原样并进对应 provider 的工具对象（`eager_input_streaming`、`defer_loading`、
  `allowed_callers`、`cache_control` 等）。`input_examples` 只发 Anthropic；`strict: true` 的工具不能带 `allowed_callers` 代码执行（文档限制）
  ——冲突时报错。

## 2. `:openai-strict` 补全（TS-05）

- 原来不在 `required` 里的属性改可空：`type` 并上 `"null"`；有 `enum` 的同时把 `null` 加进 enum；有 `const` 的改成
  `anyOf [{const …} {type null}]`；只有 `anyOf` 的加 `{type: null}` 分支；没有 type 的原样。
- 清理不支持的关键字：`not`、`if` / `then` / `else`、`dependentRequired` / `dependentSchemas`、`patternProperties`、`unevaluated*`
  ——删掉并写进该节点 description（同 §3 的格式）；`format` 不在允许表（date-time、time、date、duration、email、hostname、ipv4、ipv6、uuid）
  的删掉并写进 description。
- 运行时配合：模型给可选参数（**任意层**）null ⇒ 视同没给。clj-agent 现状：顶层 `coerce-args` 丢 nil ✓，嵌套 `object-schema`
  用 `[:maybe]` ✓——加测试钉住即可。

## 3. 新 `:anthropic-strict`（TS-06）

- 每个对象节点 `additionalProperties: false`（显式非 false ⇒ open object 报错，同 openai）；**required 不铺满**、可选属性不改可空。
- 删掉并写进 description：`minimum` `maximum` `exclusiveMinimum` `exclusiveMaximum` `multipleOf` `minLength` `maxLength`、
  值不是 0 / 1 的 `minItems` / `maxItems`、`not`、`if/then/else`、`dependent*`、`patternProperties`、不在允许表的 `format`
  （date-time、time、date、duration、email、hostname、uri、ipv4、ipv6、uuid）、含反向引用 / 环视 / `\b` `\B` / `{n,m}` 中 m > 100 的 `pattern`。
  description 追加格式：原 description 后加一行 `约束：{"minimum": 1, "maxLength": 20}`（JSON，键按原名），无原 description 则只有这一行。
- `oneOf → anyOf`；`allOf` 合并（冲突类型 ⇒ 报错）；本文档内 `$ref` 展开、递归 ⇒ 报错；外部 `$ref` ⇒ 报错。
- `anyOf` 与 `type` / `properties` 同层 ⇒ 报错（不猜怎么拆）。enum / const 只允许标量（字符串 / 数字 / 布尔 / null），有复合值 ⇒ 报错。
- 根必须是对象。节点预算 / 深度沿用。

## 4. 工具名（TS-08）

- 规则取两家交集：`^[a-zA-Z0-9_-]{1,64}$`。
- 自己声明的工具（deftool / 手写内联）：**注册期报错**（deftool 加载期抛，内联装配 `build-chat-client` 报错），错误里给出建议名。
  deftool 的符号名若含 `-` 以外的非法字符（`?` `!` `*` `.` …）直接报错——不自动改名（改名会让 prompt 里写死的工具名失配）。
- 外来工具（MCP / A2A / delegate 动态生成）：**清洗**——非法字符换 `_`，超 64 截断并加 6 位哈希后缀保证唯一；同一注册表内撞名再加哈希。
  清洗后的名字发给模型，调用 MCP server 时用原名（工具闭包持有原名）；映射在工具元数据 `:wire-name` / `:original-name` 可查。
- 校验函数公开：`tool/valid-name?`、`tool/sanitize-name`（供宿主用）。

## 5. 验收

- 每个方言规则一条单测（含失败路径：open object、递归 ref、复合 enum、anyOf 同层、超上限降级）；
- provider 层：OpenAI Chat / Responses / Anthropic 三条路径拦截真实请求体，断言 `strict` 与变换后的 schema；不认 strict 的 provider 不带；
- 端到端：开 strict 的工具在可选参数（顶层与嵌套、enum）给 null 时照常执行；Anthropic strict 删掉的约束在运行时仍报错；
- 工具名：deftool 非法名加载期抛；MCP 工具 `a.b/c` 发出去叫 `a_b_c`、调用时 server 收到原名。
- 门禁：`bb test`、`bb check-docs`、`clojure -M:test:copilotkit --focus :examples`。
