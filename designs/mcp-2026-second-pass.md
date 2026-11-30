# MCP 2026-07-28 第二轮：对照规范与 TypeScript SDK 补齐

> Status: ✅ Implemented in `tasks/M-09.md`～`tasks/M-12.md`（Skills 扩展另见 `designs/mcp-skills-extension.md`）。
> Scope: `modules/clj-agent-mcp`。对照物：MCP `2026-07-28` 规范（changelog 与各页）、
> TypeScript SDK `main`（v2：`support-2026-07-28` 迁移页、`packages/core`）。

## 对照结果

| 项 | 规范 / SDK | 0.7.461 | 本轮 |
|---|---|---|---|
| 扩展方法运行时 | SDK 有 `extension` 导出 | 只有声明 | ✅ M-07 |
| Skills 扩展（SEP-2640） | SDK `ext/skills` | 无 | ✅ M-08 |
| `title` / `annotations` / `icons` / `size` / `_meta` | Tool / Resource / ResourceTemplate / Prompt / Implementation 的字段 | wire 函数丢掉了 | ✅ M-09 |
| `completion/complete` | 核心特性（`completions` 能力） | 只有方法名常量 | ✅ M-10 |
| URL 模式 elicitation | 密钥与凭据 MUST 走 URL 模式 | 只有 form 的构造器 | ✅ M-11 |
| `-32021` 能力闸 | server MUST NOT 要客户端没声明的能力 | 有错误构造器，没人用 | ✅ M-11 |
| `requestState` 完整性 | 影响授权 / 逻辑时 MUST 保护；SDK `createRequestStateCodec` | 明说「不做签名」 | ✅ M-11 |
| Trace Context `_meta`（SEP-414） | `traceparent` / `tracestate` / `baggage` | 无 | ✅ M-12 |
| 客户端 result cache 上限 | SDK `InMemoryResponseCacheStore({maxEntries})` 缺省 512 | 无上限 | ✅ M-12 |

## Design

- **字段直通**（M-09）。`tool->wire` 等四个函数把定义里的 `:title` `:annotations` `:icons` `:size` `:_meta`
  原样带上 wire；`server` 的 `:title` / `:description` / `:website-url` / `:icons` 进 `Implementation`。
  只做直通，不校验 icon 的 scheme / MIME —— 那是定义方的事。
- **completion**（M-10）。`server` 选项 `:complete`，handler 吃 `{:ref :argument :context}`、回
  `{:values :total :hasMore}`；一次最多 100 个候选，多的截掉并标 `hasMore`。给了 handler 才声明 `completions`。
  client 侧 `complete`。
- **MRTR 补齐**（M-11）。
  - `url-elicitation-request`：`{"mode" "url" "url" … "message" …}`。
  - 能力闸：modern 请求的 handler 返回 `input_required` 时，按 `inputRequests` 里的方法对照这条请求
    `_meta` 里的 `clientCapabilities`；缺 ⇒ 这一轮作废，回 `-32021` 并在 `data.requiredCapabilities` 里列出
    （`elicitation`、`elicitation.url`、`elicitation.form`、`sampling`、`roots`）。`elicitation: {}` = 只支持 form。
  - `request-state-codec`：HMAC-SHA256 的 `{:encode :decode}`。`decode` 对任何不合规输入回 nil（不抛），
    签名用定长比较。模块仍不替 handler 决定状态里放什么。
- **trace context 与缓存上限**（M-12）。client 选项 `:trace-context`（map 或零参函数），只放行三个标准键；
  `:cache-max-entries`（缺省 512），超了先扔过期的、再按到期时间从早到晚扔。

## Explicitly not in this design

- **Tasks 扩展**（`io.modelcontextprotocol/tasks`，SEP-2663）：已移出核心；TypeScript SDK 的 ROADMAP 也列为未实现。
- **授权**：`iss` 校验、按 issuer 存凭据、CIMD 取代 DCR、DPoP、Workload Identity Federation。本模块没有 OAuth。
- **取消与进度**：`notifications/cancelled`（stdio）与 `notifications/progress`。Streamable HTTP 上「关流即取消」
  属于传输 owner；进度通知要走请求自己的 SSE 响应流，本模块的 HTTP 传输目前是一问一答。
- Events、Server Cards 扩展（Beta，去向未定）。
- MRTR 客户端 `max-rounds` 缺省值（我们 3，SDK 10）：保守值，调用方可改，不动。

## Acceptance

`skills-test` 里各有一条：`metadata-fields-pass-through-test`、`completion-test`、
`input-required-needs-declared-capability-test`、`request-state-codec-test`、`trace-context-and-cache-bound-test`。
`clojure -M:test`（clj-agent-mcp）与全仓 `bb check` 全绿。
