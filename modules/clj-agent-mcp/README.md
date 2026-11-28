# clj-agent-mcp

MCP（Model Context Protocol）的 **client + server 两侧**，实现到规范
[`2026-07-28`](https://modelcontextprotocol.io/specification/2026-07-28)，
并**向下兼容** `initialize` 握手时代的老 server / 老客户端。

**不依赖 agent 侧的任何模块**（core / client / provider）：本模块不认识 agent / chat-client / 事件流。
工具接入产出的是普通 map（`{:name :description :parameters :handler}`），谁要用谁 conj 进 `:tools`。
唯一的内部依赖是零依赖的 `clj-http`：Streamable HTTP 传输建在它上面（`http-transport` 的
`:client` / `:proxy` 选项、SSE 响应体按 WHATWG 分帧），见 `designs/http-module.md`。

## 2026-07-28 改了什么（为什么这不是“升级”而是重写）

| | legacy（≤ 2025-11-25） | modern（≥ 2026-07-28） |
|---|---|---|
| 开场 | `initialize` 握手 + `notifications/initialized` | **没有握手**；`server/discover` 可选但服务端 MUST 实现 |
| 版本 / 能力 / 身份 | 握手协商一次，之后靠会话记住 | **每条请求自带**，在 `params._meta` 里 |
| HTTP | 有 `Mcp-Session-Id` 会话 | **无会话**；`Mcp-Method` / `Mcp-Name` / `MCP-Protocol-Version` 变必填头 |
| 结果 | 就是 result 对象 | 多一个 `resultType`（`complete` / `input_required`） |
| roots / sampling / logging | 正常特性 | **全部 deprecated**（SEP-2577） |
| 新错误码 | — | `-32020` 头不匹配 / `-32021` 缺客户端能力 / `-32022` 版本不支持 |

modern 侧在本模块已经实现：无握手 discovery、每请求 envelope 校验、MRTR、
`subscriptions/listen` seam、result cache hints 和 `x-mcp-header` 参数镜像。
legacy 语义继续保留；这不是一次破坏性替换。

## 命名空间

| ns | 干什么 |
|---|---|
| `im.ttalk.agent.mcp.protocol` | **纯数据**：方法名、`_meta` 键、错误码、版本、信封构造与解析。零 I/O |
| `im.ttalk.agent.mcp.transport` | Streamable HTTP 与 stdio。**`(fn [msg] resp)` 也是合法传输** |
| `im.ttalk.agent.mcp.client` | 双时代客户端：判时代、`tools/*`、`resources/*`、`prompts/*`、翻页 |
| `im.ttalk.agent.mcp.tools` | MCP 工具 → clj-agent 内联工具（含 MCP Apps 的 UI 资源标记） |
| `im.ttalk.agent.mcp.server` | 服务端：`handle-message` 纯函数 + stdio 循环 |

## 客户端

```clojure
(require '[im.ttalk.agent.mcp.client :as mc]
         '[im.ttalk.agent.mcp.tools :as mcp-tools])

(def c (mc/client {:url "https://example.com/mcp"}))       ;; 或 {:command ["npx" "-y" "…"]}
(mc/connect! c)          ;; => {:era :modern|:legacy :protocol-version … :capabilities …}
(mc/list-tools c)
(mc/call-tool c "get_weather" {"city" "北京"})

;; 直接接进 agent：
(mcp-tools/with-tools agent-spec [{:url "https://example.com/mcp" :server-id "demo"}])
```

**判时代的规则**（照规范 PR #2844 与官方 C# SDK）：先按 modern 发一条
`server/discover`——

- 成功且版本对得上 → modern；
- `-32021` / `-32020` → **原样抛，不回退**（那是"对面确实是 modern，只是我们发的
  东西它不收"，退回握手治不好，只会把真错藏起来）；
- `-32022` → 按 `data.supported` 重挑一个版本；只剩 legacy 版就退回握手；
- **其他任何** JSON-RPC 错误 / HTTP 400 / 404 / 超时 → 退回 `initialize`。
  判据不能只认一个错误码，这是规范明写的。

时代是 **server 的属性**，判一次记住，后续请求都按它走。

### Multi Round-Trip Requests

工具 / resource / prompt handler 可以返回 `input_required`，客户端再带着
`inputResponses` 重试。缺省是 manual 模式；打开 `:auto-fulfill` 后，应用层
handler 决定答案，协议状态机由 client 完成：

```clojure
(mc/client {:url "https://example.com/mcp"
            :input-required
            {:auto-fulfill true
             :handler (fn [{:keys [requests state round]}]
                        {"approval" "yes"})}})
```

重试使用新的 JSON-RPC id，最多 3 轮；MRTR retry 永远绕过 result cache。

### Subscriptions

`mc/listen!` 返回 ack、server 接受的 filter、事件 stream 和显式 `close!`。
HTTP 用 POST + SSE 长读；循环传输直接拿到 `srv/Subscription` record。
**没有自动重连**——2026 已删除 resume，静默重连会藏掉断点：

```clojure
(let [{:keys [stream close!]} (mc/listen! c {:tools-list-changed true})]
  ;; 从 stream 消费事件；变更处理完成后显式 close!
  (close!))
```

### Cacheable results

server 用 `:cache-hints` 声明默认、按 operation 或按 resource URI 的
`ttlMs` / `cacheScope`；client 只缓存六个规范允许的只读方法。调用侧可用
`:cache-mode :use | :refresh | :bypass` 控制，`:cache-partition` 隔离 private
缓存。`mc/invalidate-cache!` / `mc/invalidate-list!` / `mc/invalidate-resource!`
是精确失效入口。

### Parameter header mirroring

工具 schema 的 property 可以声明 `x-mcp-header`。HTTP client 从 `tools/list`
记住原始 schema，`tools/call` 时把 body 参数镜像成 `Mcp-Param-*` 头；非 ASCII
值用严格的 `=?base64?<UTF-8 Base64>?=` sentinel。boolean、integer、string 按
协议比较；object / array 不能镜像。server 会拒绝缺失、不一致、未声明或非法头，
错误仍是 `-32020`。

## 服务端

```clojure
(require '[im.ttalk.agent.mcp.server :as srv])

(def s (srv/server {:name "clj-agent" :version "0.3"
                    :instructions "这台机器上的工具。"
                    :cache-hints {:default {:ttl-ms 60000 :cache-scope :private}}
                    :extensions {"io.example/list" {:pages true}}
                    :tools [{:name "get_weather" :description "查天气"
                             :parameters
                             {"type" "object"
                              "properties"
                              {"city" {"type" "string"
                                       "x-mcp-header" "City"}}}
                             :handler (fn [args ctx] "晴")}]}))

(srv/stdio-server! s)          ;; 阻塞
(srv/handle-message s msg)     ;; 或者自己接到别的传输上——纯函数
```

同一个 `handle-message` **同时服务两种客户端**，靠请求自己的形状分流
（带 modern `_meta` → 无状态语义；`initialize` → legacy 语义）。

**HTTP 绑定不在模块里**（`design-principles` §2：web 服务端依赖不进库）。
接线三步见 [`examples/mcp/server_example.clj`](../../examples/mcp/server_example.clj)：
先 `check-headers`（三个标准头要与信封一致，`Mcp-Param-*` 还要与
`x-mcp-header` 声明一致；不一致回 `-32020`）→ `handle-message`
→ 通知返回 nil 时回 202 空体。

## 几条要知道的

1. **传输就是一个函数**。`(fn [msg] resp)` 就是合法 `Transport`——测试因此不起服务、
   不起进程，一个纯函数把整条双时代逻辑跑完；
2. **连接发生在装配期**。`connect-servers` 会真的去连、去 `tools/list`：server 挂了
   在起服务时就知道，而不是每轮对话多一次网络往返。代价是 server 中途加工具要重启；
3. **工具失败 ≠ 协议失败**。`isError` 是"活没干成"（回给模型让它换个说法），
   JSON-RPC 错误是"我们之间说话出了问题"（抛出来）。两者在客户端与服务端都分开；
4. **服务端默认不外泄异常消息**。对面是外部客户端，异常消息里常有路径与内部结构；
   缺省只回类名，完整消息进日志。本地开发用 `:expose-error-messages? true`；
5. **兼容边界**：modern client 是可选路径；钉住 legacy `:protocol-version` 或对面
   不支持 discovery 时继续走 `initialize`。server 仍接受 legacy `initialize`。
   OAuth 框架未实现，token 先放 `:headers`。Tasks / Apps / Events 扩展和完整
   OAuth flow 明确不在本轮范围。HTTP server→client 请求要靠调用方接住 streaming
   body；本模块只提供 MRTR 构造与状态机。

## 测试

```bash
clojure -M:test                 # 模块内
clojure -M:test --focus im.ttalk.agent.mcp.server-test   # 含 client↔server 往返
```

往返测试把 client 的传输直接接到 server 的 `handle-message` 上——两侧对不上的地方，
它比任何一侧的单测都先红。
