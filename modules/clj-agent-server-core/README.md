# clj-agent-server-core

HTTP 服务端的**通用部分 + MCP 端点**（0.10 从 [`clj-agent-server`](../clj-agent-server/README.md) 拆出，
[designs/mcp-push-and-server-core.md](../../designs/mcp-push-and-server-core.md) §5）。全是 Ring 处理器 / 中间件，
**只依赖 clj-agent-mcp（→ clj-http）与 ring-core**——只要对外提供 MCP 的宿主（编辑器、桌面应用）不必拉 AG-UI / A2A /
agent 运行时。缺省宿主 [`clj-agent-server-jetty`](../clj-agent-server-jetty/README.md) 只依赖本模块。

ns 名与拆分前**完全一样**：clj-agent-server 依赖本模块，老用户无感。

## MCP 端点 + 推送 + 守卫 + Jetty（最小接线）

```clojure
(require '[im.ttalk.agent.mcp.notifier :as notifier]
         '[im.ttalk.agent.mcp.server :as srv]
         '[im.ttalk.agent.server.jetty :as jetty]
         '[im.ttalk.agent.server.mcp :as mcp-http]
         '[im.ttalk.agent.server.origin :as origin])

(def hub (notifier/notifier))                         ;; 广播 hub：比 server 值活得久

(defn server-for [_req]                               ;; 每条请求现组（工具表随权限变）；也可以直接给一个 server 值
  (srv/server {:name "my-editor" :version "1.0"
               :tools [{:name "echo" :description "回声"
                        :parameters {"type" "object" "properties" {"text" {"type" "string"}}}
                        :handler (fn [args _ctx] (get args "text"))}]
               :notifier hub
               :log false                             ;; 或 (fn [level message data] …)：TUI 宿主别让 timbre 往终端打
               :on-tool-error (fn [{:keys [tool exception]}] (str tool " 失败：" (ex-message exception)))}))

(def host (jetty/start (mcp-http/routes "/mcp" server-for {:origin-allowed (origin/origin-loopback)})
                       {:host "127.0.0.1" :port 0
                        :guard {:token "至少 16 字节的随机串" :loopback-host-only? true}}))

(notifier/tools-changed! hub)    ;; 工具表变了 ⇒ 推给所有监听者（modern listen 流 + legacy GET 流）
(notifier/listener-count hub)    ;; 开着几条推送流
(notifier/close-all! hub)        ;; 全部正常收尾
(jetty/stop! host)               ;; 停机：开着的流随之结束
```

客户端：`Authorization: Bearer <token>`，例如 `claude mcp add --transport http my-editor http://127.0.0.1:<端口>/mcp --header "Authorization: Bearer …"`。

## MCP 端点（`im.ttalk.agent.server.mcp`）

`(mcp-http/handler server opts)` / `(mcp-http/routes path server opts)`，`server` 是 server 值或 `(fn [req] server)`：

| 请求 | 响应 |
|---|---|
| `POST` 一条 JSON-RPC | JSON（通知 202 空体；校验类错误 `-32602 -32020 -32021 -32022` ⇒ 400；坏 JSON 400 `-32700`；数组 400 `-32600`；超 `:max-body-bytes` 413） |
| `POST subscriptions/listen`（modern） | 200 `text/event-stream`：ack → 事件（来一条推一条，`event: message`）→ graceful close；闲够 `:heartbeat-ms`（缺省 15000）写一行注释 |
| `GET` + `Accept: text/event-stream`（legacy 2025-11-25 及更早） | 有 `:notifier` ⇒ 200 SSE 推送流；不接受 SSE ⇒ 406；没 hub 或 modern 版本头 ⇒ 405 |
| `OPTIONS` | 预检 204 |
| 其他 | 405 + `Allow` |

Origin 缺省**拒**（带 Origin 且不在 `:origin-allowed` 里 ⇒ 403；不带 Origin 放行）。对端断开在写时发现（心跳就是那一次写），
停机时宿主完成流的中止信号——两者都会让 hub 注销监听者。协议本身在 clj-agent-mcp（`handle-message` / `check-headers` /
`serve-subscription!`，见 [clj-agent-mcp](../clj-agent-mcp/README.md)）。

## 裁剪运行时（jlink）

本模块 + Jetty 宿主只要 **`java.base,java.sql`**（2026-12-09 实测；只给 java.base 缺 `java.sql.Timestamp`）。
清单在 [`scripts/jlink-modules.txt`](../../scripts/jlink-modules.txt)，`bb jlink-check` 按它造运行时并跑一遍冒烟
（`scripts/jlink_smoke.clj`）。还用 clj-http / MCP 客户端的宿主另加 `java.net.http`；用 `com.sun.net.httpserver` 的加 `jdk.httpserver`。

## 换服务端

库代码只按 Ring SPEC 写。http-kit 2.8 与 Undertow（luminus adapter 1.4.1）不实现 SPEC 的流式正文，配 adapter 侧垫片：

```clojure
(require '[im.ttalk.agent.server.adapter.http-kit :as hk-shim]
         '[im.ttalk.agent.server.adapter.undertow :as ut-shim])

(org.httpkit.server/run-server (hk-shim/wrap-streaming handler) {:port 3000})
(ut-shim/install!)                                    ;; 进程里调一次
(ring.adapter.undertow/run-undertow handler {:port 3000})
```

⚠️ http-kit 上 SSE 发现不了断连（推送流一直挂到 `close-all!`）；要断连检测用 Jetty 或 Undertow。

## 命名空间

| ns | 内容 |
|---|---|
| `im.ttalk.agent.server.mcp` | MCP Streamable HTTP 端点（JSON、listen 的 SSE 长流、legacy GET 推送流） |
| `im.ttalk.agent.server.routing` | 路由表 ⇒ Ring 处理器（`router`）：按具体度选路、路径中方法不中 ⇒ 405 + Allow |
| `im.ttalk.agent.server.guard` | 本机访问守卫中间件：token（头 / Bearer / query）+ Host 只认回环（挡 DNS rebinding） |
| `im.ttalk.agent.server.origin` | Origin 放行谓词：`origin-allow` / `origin-loopback` / `origin-any` / `origin-ok?` |
| `im.ttalk.agent.server.http` | Ring 请求 / 响应小工具、读请求体与上限、`wrap-errors` / `wrap-body-limit` |
| `im.ttalk.agent.server.sse` | SSE 响应（SPEC 流式正文）：写入串行化、心跳、`gone?` / `aborted`、停机登记 |
| `im.ttalk.agent.server.strings` | 文案与错误（`msg` / `error` / `code`；全部服务端模块共用一张表） |
| `im.ttalk.agent.server.adapter.{http-kit,undertow}` | 不实现 SPEC 流式正文的 adapter 的垫片 |
