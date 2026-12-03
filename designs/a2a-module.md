# clj-agent-a2a：A2A 1.0 协议模块

> 状态：✅ 已实施（2026-12-03，A-01～A-06；只编码，未提交）
> 依据：[A2A 1.0.0 规范](https://a2a-protocol.org/latest/specification/)（以 `specification/a2a.proto` 为准）。
> 行为参照：beamai_extra 的 `beamai_a2a`（Erlang）——只认 1.0、存储接口、临时任务 / 只回 Message 等语义与之对齐。
> 任务：[A-01](../tasks/A-01.md) … [A-06](../tasks/A-06.md)。

## 0. 一句话

新模块 `clj-agent-a2a`（`im.ttalk.agent.a2a.*`）放协议、任务、操作、与框架无关的 HTTP 端点和客户端；
HTTP 服务端的 Ring 那一层进 `clj-agent-server`（`im.ttalk.agent.server.a2a`）。**四处都是 adapter**：

| 关注点 | 协议 / 契约 | adapter |
|---|---|---|
| HTTP 服务端 | `endpoint/handle-jsonrpc` / `handle-rest` / `agent-card`（纯函数） | `server.a2a`（Ring）⇒ Jetty（clj-agent-server-jetty）/ http-kit / Undertow（server.adapter.* 垫片） |
| HTTP 客户端 | clj-http transport 契约（`:http-transport`） | JDK（缺省）/ clj-http-apache / clj-http-netty |
| 存储 | `store/TaskStore` | `in-memory-store`（缺省）/ `store.sqlite`（按需加载） |
| 执行器 | `executor/Executor` | 普通 fn / `executor.agent`（clj-agent 工具循环）/ 自定义 |

## 1. 立项判据（design-principles §1）

- 现在有人要用：用户要求 A2A 能力进 clj-agent（2026-12-03），且要求 HTTP 服务端 / 客户端、存储、执行器都走 adapter。
- 不建怎么办：A2A 1.0 的线协议（11 个操作、两种绑定、SSE、任务状态机、推送、名片签名）不是几行能写的。
- 2026-06-03 删掉的旧 `clj-agent-a2a`（`be11403`）是 0.3 之前的写法（`message/send`、小写状态），与 1.0 不兼容；
  按 §1.3「已否决的方案重启时须重新设计」，本模块是重写，不是捡回。

## 2. 模块边界与依赖

```
clj-agent-server ──► clj-agent-a2a ──► clj-http（客户端 / 推送投递）
  （server.a2a：Ring）     ├──► clj-agent-core / clj-agent-client（executor.agent；client 传递 next.jdbc 给 store.sqlite）
                           └──► cheshire、timbre
```

- 零 web 依赖（§2）：Ring 只进 clj-agent-server，Jetty 只进 clj-agent-server-jetty。
- 依赖 core / client 与 clj-agent-agui 同理：A2A 是 agent 协议，clj-agent 执行器 adapter 是主用法；
  MCP 是工具协议，所以 clj-agent-mcp 不依赖 agent 侧。
- 远端 agent ⇒ 工具（`a2a.tools/remote-agent-tool`）产出普通 map（clj-agent 内联工具约定），同 `mcp.tools`。

## 3. 线协议要点

- 字段 camelCase；枚举写 proto 名（`TASK_STATE_COMPLETED`、`ROLE_USER`）；时间戳 ISO 8601 UTC 毫秒。
- Part 四选一：`text` / `raw`（base64）/ `url` / `data`，另有 `mediaType`、`filename`、`metadata`。
- `SendMessage` 结果包一层 `{"task": …}` / `{"message": …}`；流事件 `StreamResponse`（`task` / `message` / `statusUpdate` /
  `artifactUpdate`），流关闭即结束；SSE 只发 `data:` 行（JSON-RPC 下每帧是一个 JSON-RPC 响应）。
- 错误：JSON-RPC `error.data` 是带 `@type` 的数组（`google.rpc.ErrorInfo`，`domain = a2a-protocol.org`）；REST 错误体
  `google.rpc.Status`。码表 -32001～-32009；认证 -32010 / 401、无权限 -32013 / 403（与 beamai_a2a 一致）。
- 名片 `/.well-known/agent-card.json`；REST `Content-Type: application/a2a+json`；`SubscribeToTask` 正文写 POST、proto 写 GET
  ⇒ 服务端都收、客户端发 POST。只认 1.0：缺 `A2A-Version` 头或空值按 1.0，明确写了别的版本 ⇒ -32009。
- 推送：`POST` StreamResponse，`Authorization: <scheme> <credentials>`、`X-A2A-Notification-Token`（1.0 正文没写 token 的传法，沿用 0.3 的头名）。

## 4. 存储 adapter

`TaskStore`：`put-task!` `get-task` `list-tasks` `delete-task!` `put-push-config!` `get-push-config` `list-push-configs`
`delete-push-config!` `close!`。

- **单写者写穿**：一个任务只有它的任务对象写 `put-task!`（锁内，每次变化整条），所以不需要乐观锁；推送配置由操作层写。
- **查询下推**：`list-tasks` 的 owner / tenant（精确匹配，调用者隔离）/ context-id / state / since / offset / limit 交给实现，
  结果按状态时间倒序、同时间按 id 倒序 ⇒ SQL 实现直接映射成 WHERE / ORDER BY / LIMIT。
- `in-memory-store`：ConcurrentHashMap；`:ttl-ms`（终态记录保留期）、`:max-tasks`（超限淘汰最早到终态的）。
- `store.sqlite`：两张表（`a2a_tasks` 存过滤列 + 记录 JSON；`a2a_push_configs`），单常开连接 + locking（同 `memory.sqlite`），
  可与 `memory.sqlite`、AG-UI 的 `thread-store.sqlite` 共用一个库文件。
- **退休与重建**：终态任务对象 `task-retention-ms` 后、中断态且无人订阅无执行器 `task-idle-timeout-ms` 后从活任务表摘掉，
  记录留在存储；推进操作（续接 / 取消 / 订阅）经 `server/activate` 按记录重建（`ConcurrentHashMap/compute` 保证一份）；
  记录停在 SUBMITTED / WORKING ⇒ 孤儿 ⇒ 重建时置 FAILED。SQLite adapter 因此让任务跨进程重启存活。

## 5. 执行器 adapter

`Executor` 一个方法 `execute`；`clojure.lang.Fn` 扩展了它（普通 fn 即执行器；不扩展 IFn，免得 map / 关键字被误当执行器）。
返回值约定见 `executor` 的 ns 文档：`[:ok c]` `[:message c]` `[:input-required q]` `[:auth-required x]` `[:rejected r]` `[:error r]`。

**临时任务 / 只回 Message**：阻塞或流式、不带推送配置的新任务先以临时身份跑——不登记、不写存储、不发事件；不带消息的
非终态变化静默吸收；首个对外可见动作（带消息的状态、中断 / 终态、产物、阻塞超时、执行器结束没给结论、崩溃）先提交。
执行器在临时阶段返回 `[:message …]` ⇒ 客户端拿到 Message、服务端不留记录；已提交后 ⇒ 以该消息完成。等待方离开（SSE 发现
对端断开）⇒ `task/abandon!` 丢弃临时任务并中断执行器线程。

`executor.agent/executor`：`react/invoke` 跑工具循环；contextId = 会话 ID（挂 memory filter 时多轮接上）；`:paused` ⇒
`[:input-required 说明]`，快照（`pause/snapshot`）存进 clj-agent 的 PauseStore（`:pause-store`，key `a2a-task:<taskId>`，
缺省进程内），客户端带 taskId 回 approve / reject ⇒ 读快照 `react/resume`（审批：:approved / :rejected；
`:env-retry`：:retry / :proceed），不再挂起就清快照。配 `sqlite-pause-store` + A2A 的 SQLite 任务存储即跨进程续跑；
invoke 缺省 `:pause-transcript? true`，新进程的 ChatMemory 为空时由快照回填历史。
`:reply :message` ⇒ 只回 Message；`:stream? true` ⇒ token 分块追加到产物、结束时整体替换。

## 6. HTTP 服务端 adapter

`endpoint` 只认中立请求 `{:method :path :query :headers :body}`，回 `{:status :headers :body}` 或
`{:status 200 :headers :stream s :frame f}`；`server.a2a` 把 Ring 请求转成中立请求、把流接到 `server.sse`（每帧
`data: (frame 事件)`，`sse/gone?` ⇒ `ops/stream-close!`）。Origin / CORS 同 `server.mcp`：带 Origin 且不在 `:origin-allowed`
⇒ 403，不带 Origin 的服务端到服务端调用放行。预检：版本 → 扩展（必需扩展缺失 ⇒ -32008）→ `:authenticate`。

## 7. HTTP 客户端 adapter

一元调用用 transport 的 `:request`，SSE 用 `:stream-lines`（按行拼事件，`data:` 多行合并）；流式结果聚合成最终
`{"task" …}` / `{"message" …}`。对端错误 ⇒ ex-info（`errors/kind` = :remote-error，`client/remote-error` 取错误值）；
传输失败 ⇒ :transport-error。

## 8. 不做

gRPC 绑定；0.3 线协议；OAuth / OIDC / mTLS 的实际校验（名片里只声明）；限流（宿主加 Ring 中间件）。
