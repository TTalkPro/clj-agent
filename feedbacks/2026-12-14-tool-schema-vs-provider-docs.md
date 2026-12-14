# 工具 schema 对照 provider 官方文档：strict 开不了、可选参数被逼成必填、没有 Anthropic 方言、工具名不查

> 报的人：beamai / beamai_extra 移植 1.0 工具 schema 时对照文档审查（2026-12-14）
> 对照文档：Anthropic [structured outputs](https://platform.claude.com/docs/en/build-with-claude/structured-outputs)、
> [define tools](https://platform.claude.com/docs/en/agents-and-tools/tool-use/define-tools)（及 strict-tool-use、tool-reference）、
> OpenAI [function calling](https://developers.openai.com/api/docs/guides/function-calling) / structured outputs
> 严重度：🟡 不报错——strict 根本发不出去；一旦有人手工开 strict，可选参数全变必填 / provider 400
> 设计：[designs/tool-schema-wire.md](../designs/tool-schema-wire.md)，任务 TS-05～TS-08
> 状态：✅ 已修（2026-12-14）——①⑥ TS-07（provider 感知的 strict、`:input-examples`、`:wire-extra`）、② ④ TS-05、③ TS-06、⑤ TS-08

## ① 方言写了，没接到 provider——strict 实际开不了

**症状**：`tool-dialect/transform` 只是一个纯函数；deftool 没有声明 strict 的入口，发出去的工具永远不带 `strict`。

**位置**
- `modules/clj-agent-core/src/im/ttalk/agent/tool.clj:264` `build-tool-schema` 只产 `{:name :description :input_schema}`
- `modules/clj-agent-provider/src/im/ttalk/agent/provider/schema/openai.clj:25` `tool->schema` 只留 name / description / parameters（Chat Completions 丢 `strict`）
- `modules/clj-agent-provider/src/im/ttalk/agent/provider/schema/anthropic.clj:70` `wire-tool?` 对带 `:input_schema` 的工具原样透传——不做方言变换、也没 strict

**影响面**：想用 strict（OpenAI：保证参数合 schema；Anthropic：保证 `name` 合法、`input` 严格合 `input_schema`，所有模型、无需 beta 头）的宿主只能自己拼 wire 工具。

## ② `:openai-strict` 不把可选属性改成可空——开了 strict 可选参数全变必填

**位置**：`modules/clj-agent-core/src/im/ttalk/agent/tool_dialect.clj:214` `strict-objects!`

**症状**：required 铺满全部属性，但原本可选的属性类型不并上 `"null"`。OpenAI 文档：可选字段要留在 required 里、类型写成 `["string","null"]`，**enum 的取值也要加 `null`**。现在模型被迫给每个可选参数编一个值（例如 `limit` 随手填 0）。

## ③ 没有 Anthropic 的 strict 方言

Anthropic strict / structured outputs 的 JSON Schema 子集和 OpenAI 不同：
- 不支持（400）：`minimum` / `maximum` / `multipleOf`、`minLength` / `maxLength`、`minItems` / `maxItems` 只认 0 或 1、
  `oneOf`、`not`、与 `type` / `properties` 同层的 `anyOf`、递归、外部 `$ref`、`additionalProperties` 非 false、enum 里的复合值；
  `pattern` 不支持反向引用 / 环视 / `\b` / 大范围 `{n,m}`；`format` 只认 date-time、time、date、duration、email、hostname、uri、ipv4、ipv6、uuid。
- **不要求** required 铺满（和 OpenAI 不同），但每个对象都要 `additionalProperties: false`。
- 上限：每请求 20 个 strict 工具；全部 strict schema 合计 24 个可选参数、16 个联合类型（anyOf / type 数组）。
- 官方 SDK 的做法：删掉不支持的约束、把它写进字段 description（如 `{minimum: 100}`），再在客户端按原 schema 校验。

现在 `:openai-strict` 的输出发给 Claude 会保留这些约束 ⇒ 400。

## ④ `:openai-strict` 不清理 OpenAI 也不支持的关键字

OpenAI strict 不支持 `allOf`（已合并 ✓）、`not`、`if` / `then` / `else`、`dependentRequired` / `dependentSchemas`、`patternProperties`（只微调模型）；
`format` 只认 date-time、time、date、duration、email、hostname、ipv4、ipv6、uuid。上限：总属性 5000、嵌套 10 层、
枚举值合计 1000、名字 + 枚举 + const 合计 120000 字符。现在这些都原样发出去 ⇒ 400。

## ⑤ 工具名不查

**症状**：OpenAI 要求 `a-z A-Z 0-9 _ -`、最长 64；Anthropic `^[a-zA-Z0-9_-]{1,128}$`。deftool 的名字是 Clojure 符号（可含 `?` `!` `*` `.`），
内联 / MCP 工具名来自第三方（MCP server 常见 `server.tool`、带 `/`）。不合规的名字要等 provider 回 400 才暴露。

**位置**：`modules/clj-agent-mcp/src/im/ttalk/agent/mcp/tools.clj`（MCP 工具 → 内联工具，名字原样）；deftool / 内联注册无校验。

## ⑥ Anthropic 工具的附加字段没有入口

`input_examples`（每个例子须合 input_schema，否则 400；约 100～200 token / 个）、`eager_input_streaming`、`defer_loading`、`allowed_callers`
等字段 deftool 声明不了（手拼 wire 工具才能带）。

## 建议

见设计稿：provider 感知的 strict（工具 / 宿主声明 `:strict`，provider 按自己的方言变换，变换失败或超上限退回非 strict 并记 warning）、
`:openai-strict` 可选改可空 + 清理、新 `:anthropic-strict`（约束挪进 description，运行时仍按原 schema 校验）、工具名校验 + MCP 名字清洗映射、
`:input-examples` 等附加字段透传。
