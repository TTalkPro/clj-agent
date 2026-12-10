# MCP 服务端推送 + 服务端拆模块（0.10）

> 日期：2026-12-09。起因：coxswain（Clojure 版 Emacs）对外提供 MCP，用 clj-agent-mcp 0.9.468 的
> `handle-message` / `check-headers` 做协议，但 HTTP 端点、推送流、`ping`、工具出错的处理都是它自己补的
> （coxswain `tasks/MC-03.md`、`MC-09.md` 进度节，`src/coxn/mcp/protocol.clj`、`src/coxn/mcp/http.clj`）。
> 用户定：先把这些缺口补进 clj-agent，之后 coxswain 改用 clj-agent 的 MCP HTTP 端点 + 访问守卫 + 缺省服务端（Jetty）。
> 编号前缀 `MS`，任务单 `tasks/MS-01.md`～`tasks/MS-08.md`。
> 状态：✅ 已实施（2026-12-09；只编码，未提交）。

## 1. 现状与缺口

| # | 缺口 | 现状（0.9.468） | 决定 |
|---|---|---|---|
| 1 | HTTP 端点不能推送 | `im.ttalk.agent.server.mcp` 只回 JSON；`subscriptions/listen` 的 seam（`Subscription` record）到了端点被当成普通响应编码；GET 405 | MS-01：listen 回 SSE 长流；广播 hub `mcp.notifier`；legacy GET 推送流（§3） |
| 2a | `ping` | 派发表里没有：legacy 客户端探活收到 `-32601` | MS-02：legacy 回 `{}`；modern 仍 `-32601`（2026-07-28 已删该方法，原有测试钉着） |
| 2b | `tools.listChanged` | capabilities 从不声明 | MS-02：真推得出去才报（§2.3） |
| 2c | capabilities 重复键 | coxswain MC-09 修过两个 `"tools"` | **不是上游的 bug**：上游 capabilities 一律关键字键、编出来只有一个 `"tools"`；coxswain 往关键字键 map 上 assoc 了字符串键 `"tools"`。上游补测试钉住「编码后只有一个」，docstring 写明「改这份 map 用关键字键」 |
| 3 | stdio 的 `serve-subscription!` | `(into [ack] (events))` 先攒完整个序列才写——无限序列永远不写；`stdio-server!` 收到 `Subscription` 直接 `p/encode` 一个 record | MS-03：边取边写；stdio 在虚拟线程上服务 listen 流（§4） |
| 4 | 工具出错 | 只回异常类名（缺省对，防泄露）；`timbre/warn` 打日志——宿主是 TUI 时搅乱屏幕。coxswain 用「哨兵键」绕过整个 tool-result | MS-04：`:on-tool-error` 钩子、`:log` 去向、`call-tool-result` 直通；缺省行为不变 |
| 5 | 客户端 HTTP `listen!` | `transport/stream-listen!` 把**字符串**交给只收 byte[] 的 `sse/feed!` ⇒ ClassCastException 被流吞掉 ⇒ 一帧都收不到、30s 后「ack 超时」。只有回环测试 | MS-05：修；流在 ack 之前结束 / 失败立刻报；加真 HTTP 服务端的测试 |
| 6 | 模块太重 | clj-agent-server 依赖 agui（连带 core / client）与 a2a；只要 MCP 端点的宿主也得全拉 | MS-06：拆出 `clj-agent-server-core`（§5） |
| 7 | jlink 模块清单 | 没有；coxswain 打包运行时漏过 jdk.httpserver | MS-07：实测 + `bb jlink-check` + CI（§6） |

## 2. 广播 hub：`im.ttalk.agent.mcp.notifier`

### 2.1 为什么是独立的可变对象

`server` 是纯值（每条请求可以现组：coxswain 的工具表随权限档变，就是每条请求组一个）。监听表是可变的、要比 server 值活得久，
所以单独放一个 hub：`(notifier/notifier)`，server 的 `:notifier` 选项引用它。现组的每个 server 值挂同一个 hub 即可。

### 2.2 API

| 函数 | 作用 |
|---|---|
| `notifier` | 新建 hub |
| `subscribe hub filter closed` | 登记监听者，回**阻塞的惰性序列**（底下一条 `LinkedBlockingQueue`）；**调用时就登记**（不是第一次取元素时） |
| `notify! hub msg` | 发给要它的监听者，回个数 |
| `tools-changed!` / `prompts-changed!` / `resources-changed!` / `resource-updated! uri` | 四类标准通知 |
| `listener-count` | 开着的监听者数（coxswain 模式行 `MCP:n`） |
| `close-all!` | 每条序列正常结束 ⇒ modern 流写 graceful close（停机 / 「断开全部」） |

过滤：modern 监听者按它被**接受**的 filter 收（规范：MUST NOT 发未请求的类型；`resources/updated` 按 URI）；
legacy 监听者（filter = `:legacy`）收全部。事件不缓存、不重放（2026 已删 resume）。

序列结束的三条路：`close-all!`（正常收尾）、这条流的 `closed` future 完成（对端断开 / 停机 ⇒ 注销）、hub 之外的 `:events`
（自带事件源的老写法，行为不变）。

### 2.3 server 的 `:notifier` 选项与 `listChanged`

- 给了 `:notifier` 而没写 `:subscriptions`：缺省接受 `toolsListChanged`，有提示词再接受 `promptsListChanged`，
  有资源 / skills 再接受 `resourcesListChanged`，静态资源 URI 可订阅 `resources/updated`；`:events` 由 hub 供。
  写了 `:subscriptions` 就以它的 filter 为准；它没给 `:events` 时仍由 hub 供。
- `listChanged`：只在**真推得出去**时报。modern（`server/discover`）看 `:subscriptions` 接受哪几类；legacy（`initialize`）
  只认 `:notifier`——legacy 的推送路径（GET 推送流 / stdio）只有 hub 供得上事件，只配了自带 `:events` 的 `:subscriptions`
  时给 legacy 报 `listChanged` 就是谎报。`capabilities` 多一个 arity：`(capabilities s :legacy)`。
- `:events` 的参数多一个 `:closed`（流结束信号，可能为 nil），老的 `(fn [{:keys [id filter]}])` 不受影响。

## 3. HTTP 端点（`im.ttalk.agent.server.mcp`）

- **POST `subscriptions/listen`**（modern）⇒ 200 `text/event-stream`，`serve-subscription!` 边取边写：ack → 事件 → graceful
  close；每条消息一个 `event: message` 事件（同 TypeScript SDK）。流的结束信号直接用 SSE 流的 `aborted`
  （`im.ttalk.agent.server.sse`：对端断开在写时发现、停机时宿主完成、`close!`）——hub 据此注销。
- **心跳** `:heartbeat-ms`（缺省 15000）：一行 SSE 注释。两个作用：防代理掐空闲连接（clj-agent-mcp 客户端 `listen!` 的空闲上限
  缺省 30s，取一半）；JVM 上**对端断开只在写的时候发现**，闲着的流靠它发现断连、注销监听者。
- **legacy GET 推送流**：评估后**做**。2025-11-25 / 2025-06-18 的 Streamable HTTP 规定客户端 MAY 发 GET 开一条 SSE 收服务端主动
  消息，服务端要么给 SSE、要么 405；会话（`Mcp-Session-Id`）是**可选**的，无状态服务端可以不发会话、照样开 GET 流。
  我们的 hub 本来就不按会话分，代价只是 handle-get 二十行。条件：配了 `:notifier`、`Accept` 含 `text/event-stream`、
  `MCP-Protocol-Version` 头不是 modern；不接受 SSE ⇒ 406；没配 hub 或 modern ⇒ 405（modern 的推送只走 listen）。
  不做：GET 流的 `Last-Event-ID` 续传（不缓存事件）、会话、legacy `resources/subscribe`。
- **按请求现组 server**：`handler` / `routes` 的 `server` 可以是 `(fn [req] server)`。
- Origin 判定挪到 `im.ttalk.agent.server.origin`（§5），另加 `origin-loopback`：只放 `http(s)://` + 回环主机名——coxswain MC-09
  自己写的那条规则。token 与 Host 校验仍是访问守卫 `im.ttalk.agent.server.guard` 的事（Jetty 宿主 `:guard` 选项）。

### 3.1 coxswain 迁移后的最小接线

```clojure
(require '[im.ttalk.agent.mcp.notifier :as notifier]
         '[im.ttalk.agent.mcp.server :as srv]
         '[im.ttalk.agent.server.jetty :as jetty]
         '[im.ttalk.agent.server.mcp :as mcp-http]
         '[im.ttalk.agent.server.origin :as origin])

(def hub (notifier/notifier))
(defn server-for [_req]                              ;; 每条请求按当前权限档现组
  (srv/server {:name "coxswain" :version "…" :tools (visible-tools) :notifier hub
               :log (fn [level message data] (log-to-buffer! level message data))
               :on-tool-error (fn [{:keys [tool exception]}] (str tool " failed: " (ex-message exception)))}))

(def host (jetty/start (mcp-http/routes "/mcp" server-for {:origin-allowed (origin/origin-loopback)})
                       {:host "127.0.0.1" :port 0
                        :guard {:token token :loopback-host-only? true}}))
(notifier/tools-changed! hub)                        ;; 权限档变了
(notifier/listener-count hub)                        ;; 模式行 MCP:n
(notifier/close-all! hub)                            ;; mcp-disconnect-all
(jetty/stop! host)
```

依赖：`im.ttalk/clj-agent-server-jetty`（连带 server-core / mcp / clj-http / ring），不拉 AG-UI / A2A / agent 运行时。

## 4. `serve-subscription!` 与 stdio

`(serve-subscription! sub write! {:closed cf})`：

1. 先取事件源（hub 在这一刻登记）、再写 ack——ack 之后的变化不会漏（coxswain 写过同一条）；
2. 来一条写一条；每写一条前看 `:closed`，完成了就不写（graceful close 也不写——写不出去了）；
3. `write!` 回 `false` 或抛异常 ⇒ 当作对端走了：完成 `:closed`、停（异常照抛）；
4. 返回前总会完成 `:closed`（hub 注销）。返回写出的帧数（同原来）。

`stdio-server!`：listen ⇒ 在一条虚拟线程上 `serve-subscription!`，读循环不被挡；配了 `:notifier` 的 legacy 客户端发过
`initialize` ⇒ 先登记 legacy 监听者、再回 initialize 响应，之后 hub 的通知直接写 stdout；全部写出加锁（一行不会被两条消息交错）；
stdin 关闭 ⇒ 完成全部流的 `closed`、等线程收尾。

客户端回环（`listen!` 的非 HTTP 分支）同样把 `closed` 传进事件源，`close!` 完成它——否则 hub 的阻塞序列永远等下去。

## 5. 拆模块：`clj-agent-server-core`

| 模块 | 坐标 | 内容 | 依赖 |
|---|---|---|---|
| **clj-agent-server-core**（新） | `im.ttalk/clj-agent-server-core` | `server.http` / `routing` / `guard` / `origin`（新）/ `sse` / `strings` / `mcp` / `adapter.{http-kit,undertow}` | clj-agent-mcp（→ clj-http、cheshire、timbre）、ring-core |
| clj-agent-server | `im.ttalk/clj-agent-server` | `server.agui*`、`server.a2a` | **server-core**、agui、a2a、cheshire |
| clj-agent-server-jetty | `im.ttalk/clj-agent-server-jetty` | `server.jetty` | **server-core**（原来是 server）、ring-jetty-adapter |

- **ns 名一个不改**：文件只是换了 jar。clj-agent-server 依赖 server-core，所以锦书 / 观澜 / Keelson 这些依赖 clj-agent-server
  的用户照旧拿得到全部 ns。
- `origin-allow` / `origin-any` / `origin-ok?` 原在 `server.agui.http`（AG-UI 的 ns），MCP 端点也用——挪到 `server.origin`，
  `agui.http` 里同名 var 原样保留（转调），老代码不用改。
- `strings` 是全模块共用的一张文案表（含 AG-UI 的条目），整张留在 core：拆表要动 ns 名，得不偿失。
- clj-agent-server-jetty 改依赖 server-core：只要 MCP 端点的宿主配它就够。**兼容性**：原来只依赖 jetty、靠它传递拿 AG-UI /
  A2A 的用户会断——在 .13 上查过，Keelson / 锦书 / 观澜要么同时依赖 clj-agent-server，要么不依赖 jetty，不受影响。
- 测试设施 `server/support.clj` 随 core；server 与 jetty 的 `:test` alias 把 `../clj-agent-server-core/test` 加进 classpath。
- 构建表（build.clj）server-core 排在 server / server-jetty 前（`:release` override 要解析到它的同版本坐标）。

## 6. jlink 模块清单

实测（JDK 25.0.2，`bb jlink-check`）：Jetty 宿主 + MCP 端点（含推送、守卫、timbre 缺省日志）只要

```
java.base,java.sql
```

- 只给 `java.base` ⇒ `ClassNotFoundException: java.sql.Timestamp`（clojure.core 的 `#inst` 打印用它）。`java.sql` 连带
  `java.logging` / `java.xml` / `java.transaction.xa`。Jetty 12 本身只要 java.base（jdeps 各 jar 也只报 java.base）；
  `jdk.unsupported`、`java.management`、`java.naming` 都不需要。运行时约 106 MB（GraalVM CE 的 jlink 会多带 `jdk.internal.vm.ci`）。
- jdeps 在这里不够用：Clojure 源码 jar 没有类可分析（只抓到 clojure.jar 自身对 java.desktop / java.sql / java.xml /
  jdk.unsupported 的引用，其中只有 java.sql 真在启动路径上），jackson 的 modular jar 还让 `--print-module-deps` 直接报错。
  所以以**实测**为准：`scripts/jlink-modules.txt` 是清单，`bb jlink-check` 用它造运行时、在里面跑 `scripts/jlink_smoke.clj`
  （原始套接字：legacy initialize、tools/call、工具出错、modern listen 的 ack → 推送 → graceful close、legacy GET 推送流、401 / 403），
  CI 有一个 `jlink` job（JDK 21）。
- 宿主按需另加：`java.net.http`（还用 clj-http / MCP 客户端）、`jdk.httpserver`（还用 `com.sun.net.httpserver`——coxswain
  改用 Jetty 后就不要了）、`jdk.unsupported`（别的库要 `sun.misc.Unsafe`）、`jdk.crypto.ec`（JDK 21 上 HTTPS 用 EC 证书；JDK 22 起已并进 java.base）。

## 7. 版本

minor 走到 `0.10`（新模块 + 推送），各模块同步 `0.10.<git-count>`（build.clj / `bb version`）。行为变化见 CHANGELOG
`[0.10.0]`；除「legacy ping 不再 -32601」「discover / initialize 在有推送时多报 `listChanged`」「server-jetty 不再传递 AG-UI / A2A」
外都是新增。

## 8. 不做 / 余项

- legacy `resources/subscribe` / `unsubscribe`（要按会话记订阅）；GET 流的 `Last-Event-ID` 续传。
- 多进程扇出（hub 是进程内的）。
- Claude Code 实连验收留给 coxswain 迁移那一轮。
