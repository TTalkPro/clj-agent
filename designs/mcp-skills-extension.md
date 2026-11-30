# MCP Skills 扩展（SEP-2640）

> Status: ✅ Implemented in `tasks/M-07.md`、`tasks/M-08.md`。
> Scope: `modules/clj-agent-mcp`。Spec: 扩展 `io.modelcontextprotocol/skills`（Beta），以
> `modelcontextprotocol/ext-skills` 仓库的 `specification/beta/skills.mdx` 与 `schema/beta/schema.ts` 为准
> （SEP-2640 是历史稿：它的例子缺 `ttlMs` / `cacheScope` / `size`，规范正文是必填）。

## Problem

0.7 把 `2026-07-28` 的协议核心做完了，但扩展只是**声明**（`capabilities.extensions`）：server 的分派不认
任何扩展方法，client 也没有 `skills/*` 的调用。宿主要对外提供 skill，只能自己手写一份端点。
官方 TypeScript SDK 的 `main` 有 `extension` 导出与 `ext/skills`（`skillsClient`、`catalogBuild`、`catalogSource`）。

## Design

1. **扩展运行时**（M-07）。`server` 选项 `:methods`：方法名 → `(fn [params server] result)`。内建方法优先
   （扩展盖不掉 `tools/list`）；handler 返回结果 map，或 `(method-error code message)` 表示协议错误。
   结果照常进 modern 信封（`resultType`、server identity、cache hint）。client 侧 `request-method!`
   按方法名字符串发请求，`server-extension` 读对面的声明。
2. **`im.ttalk.agent.mcp.skills`：纯数据的那一半**（M-08）。零 I/O，server / client 都 require 它，
   手写端点的宿主也可以只用它：
   - `skill` / `catalog`：定义 → 规范化的值，装配期校验（名字规则、路径末段 = name、路径不许往上跳、上限）；
   - `entry` / `list-result` / `get-result` / `read-result` / `directory-result` / `resources`：各方法的 wire 结果；
   - `validate-entry` / `check-limits` / `verify-file` / `verify-frontmatter` / `content-bytes`：规范要求**宿主**做的校验。
3. **服务端**。`server` 选项 `:skills`：定义的数组，或**零参函数**（每次请求现取，给目录会变的宿主）。
   给了就自动声明扩展（`{"directoryRead" true}`）与 `resources`；显式写在 `:extensions` 里的设置优先。
   `skills/list`、`skills/get`、`resources/directory/read` 三个方法；skill 文件走标准的
   `resources/list` / `resources/read`（规范：没有技能专用的读法）。
4. **客户端**。`skills-extension`、`list-skills`、`get-skill`、`read-skill-file`、`load-skill`、
   `read-resource-directory`。规范写成 MUST 的宿主义务里，**取回与核对**这一半落在这里：
   - 没看到 server 的声明就不发 `skills/*`（本地抛）；没声明 `directoryRead` 不发目录读取；
   - 清单项形状不合规的丢掉（`list-skills`）或拒绝（`get-skill`）；
   - 每个取回的文件核对 `digest` 与 `size`；清单外的文件本地就拒；
   - `SKILL.md` 的 frontmatter 与清单项**逐字段相等**；
   - 不预取：`load-skill` 只取 `SKILL.md`，附属文件用到才读；
   - 上限 512 文件 / 16 MiB；`"dynamic"` 的 skill 没有内容完整性，要 `:allow-dynamic?` 才加载。
5. **frontmatter 的 YAML**。本模块不加 YAML 依赖。写：值一律写成 JSON（YAML 1.2 是 JSON 的超集），
   任何解析器都读得回来。读：内置**子集**解析器（嵌套 map、块 list、`|` / `>` 块标量、引号标量、
   JSON 流式值）；子集之外**抛而不是猜**，在校验路径上等价于「读不懂就不加载」。
   要完整 YAML 用 `:parse-yaml` 换成真解析器。

## Explicitly not in this design

- **宿主策略**：把 skill 内容标上来源 server、按 (server, uri) 记身份、审批与清单绑定、
  忽略 `allowed-tools` 这类放宽权限的 frontmatter、名字冲突的命名空间、不跨 server 读文件。
  这些要 UI 与持久化，属于用本模块的宿主；`load-skill` 的 docstring 点了名。
- 核对过的文件的磁盘缓存（规范对它另有要求：只许宿主可写，或每次访问重算 SHA-256）。
- 把 MCP 上的 skill 接进 clj-agent 自己的 skill 工具（`clj-agent-tools`）：mcp 模块不依赖 agent 侧。
- 客户端在 `clientCapabilities.extensions` 里声明 Skills 扩展：规范没有要求。

## Acceptance

- `skills-test`：frontmatter 写读往返与子集边界、规范化与装配期拒绝、清单项 / 分页 / 目录、
  宿主侧校验的每一种失败、服务端分派（modern 与 legacy）、client ↔ server 往返、
  **会篡改内容的传输**（同长度换字 ⇒ digest 不过；加一段 ⇒ size 不过）。
- 既有 61 条测试不动地继续全绿。
