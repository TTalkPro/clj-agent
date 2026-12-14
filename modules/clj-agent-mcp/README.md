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
| `im.ttalk.agent.mcp.tools` | MCP 工具 → clj-agent 内联工具（含 MCP Apps 的 UI 资源标记；工具名清洗 `wire-name`，调用用原名） |
| `im.ttalk.agent.mcp.server` | 服务端：`handle-message` 纯函数 + stdio 循环 + `serve-subscription!`（边取边写） |
| `im.ttalk.agent.mcp.notifier` | 服务端推送的广播 hub：`tools-changed!` 等通知所有监听者（modern listen 流、legacy 推送流） |
| `im.ttalk.agent.mcp.skills` | Skills 扩展（SEP-2640）的纯数据那一半：规范化、frontmatter、清单项、宿主侧校验 |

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
HTTP 用 POST + SSE 长读（0.10 修好：之前把字符串喂给只收字节的分帧核，一帧都收不到、30s 后 ack 超时；
现在流在 ack 之前结束 / 失败会立刻抛，非 2xx 带 `:status`）；循环传输直接拿到 `srv/Subscription` record。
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

**HTTP 绑定不在模块里**（`design-principles` §2：web 服务端依赖不进库）。现成的 Ring 端点（含推送）在
[clj-agent-server-core](../clj-agent-server-core/README.md) 的 `im.ttalk.agent.server.mcp`（只依赖本模块 + ring-core）。
自己接的话，三步见 [`examples/mcp/server_example.clj`](../../examples/mcp/server_example.clj)：
先 `check-headers`（三个标准头要与信封一致，`Mcp-Param-*` 还要与
`x-mcp-header` 声明一致；不一致回 `-32020`）→ `handle-message`
→ 通知返回 nil 时回 202 空体；返回 `Subscription`（`subscriptions/listen`）时开一条流交给 `serve-subscription!`。

### 推送（0.10）

```clojure
(require '[im.ttalk.agent.mcp.notifier :as notifier])

(def hub (notifier/notifier))
(def s (srv/server {:name "demo" :version "1" :tools [...] :notifier hub}))

(notifier/tools-changed! hub)     ;; 通知所有监听者；回收到的个数
(notifier/close-all! hub)         ;; 全部正常收尾（modern 流写 graceful close）
```

- `:notifier` 给了而没写 `:subscriptions`：缺省接受 `toolsListChanged`（有提示词 / 资源时再加对应几类），事件由 hub 供；
  discover / initialize 的 capabilities 随之报 `listChanged`。modern 监听者只收订阅的类型，legacy 收全部。
- `serve-subscription!` 边取边写：`(srv/serve-subscription! sub write! {:closed cf})`——先登记再写 ack、来一条写一条、
  `cf` 完成（对端走了）即停、`write!` 回 `false` 视为对端走了。`srv/legacy-events` 给自己写传输的宿主开 legacy 推送。
- `stdio-server!`：listen 流在虚拟线程上服务（读循环不被挡）；legacy 客户端 `initialize` 后直接推 hub 的通知。
- legacy 的 `ping` 回 `{}`；modern 的 `ping` 是 `-32601`（2026-07-28 已删）。

### 工具出错与日志

- 缺省：工具抛异常 ⇒ `isError` 结果，只带**异常类名**（`:expose-error-messages? true` 才带消息），完整消息进日志。
- `:on-tool-error (fn [{:keys [tool args exception ctx]}] …)`：回字符串 ⇒ 一块 text 的 isError 结果；回 map ⇒ 原样
  （补 `isError`）；回 nil / 钩子自己抛 ⇒ 缺省。
- `:log`：nil = timbre（缺省）；`false` = 不打；`(fn [level message data])` = 交给宿主（TUI 宿主别让 timbre 往终端打）。
- handler 想自己组 `CallToolResult`：返回 `(srv/call-tool-result {"content" […] "isError" true})`，原样回给客户端。

## Skills 扩展（`io.modelcontextprotocol/skills`，SEP-2640）

skill 是一棵文件：`skill://<skill-path>/SKILL.md` 加若干附属文件。发现走 `skills/list` / `skills/get`，
文件走标准的 `resources/read`。设计见 `designs/mcp-skills-extension.md`。

**服务端**：给 `:skills` 就自动声明扩展与 `resources`。

```clojure
(require '[im.ttalk.agent.mcp.server :as srv])

(def s
  (srv/server
   {:name "acme" :version "1.0"
    :skills [{:name "refunds" :path "acme/billing/refunds"          ;; 路径最后一段必须等于 name
              :description "处理退款申请。何时用：用户要退款。"
              :body "# 退款\n先查订单，细则见 references/POLICY.md。"
              :files {"references/POLICY.md" "三十天内可退。"}}]}))
;; :skills 也可以是零参函数（每次请求现取）——给 skill 目录会变的宿主
```

**客户端**：规范要求宿主做的「取回与核对」都在这几个函数里。

```clojure
(require '[im.ttalk.agent.mcp.client :as mc]
         '[im.ttalk.agent.mcp.skills :as skills])

(when (mc/skills-extension c)                     ;; 没声明就别发 skills/*（发了会在本地抛）
  (let [entries (mc/list-skills c)                ;; 清单：只有 frontmatter 与文件表，不取正文
        loaded (mc/load-skill c (first entries))] ;; 用到才取 SKILL.md，并核对 digest / size / frontmatter
    (:skill-md loaded)
    ;; 附属文件同样用到才读；清单外的文件、对不上的字节都会抛
    (mc/read-skill-file c (:entry loaded) "skill://acme/billing/refunds/references/POLICY.md")))

(try (mc/load-skill c "skill://acme/billing/refunds/SKILL.md")   ;; 只凭 URI 也能加载
     (catch clojure.lang.ExceptionInfo e
       (when (skills/verification-failed? e) (:reason (ex-data e)))))
```

- 核对失败（`:digest-mismatch` `:size-mismatch` `:frontmatter-mismatch` `:unlisted-file` `:bad-entry` …）
  **不是协议错误**：这份内容不能用，取当前清单项（`get-skill`）再来。
- `"dynamic"` 的 skill（server 发布不了稳定摘要）没有内容完整性，要 `{:allow-dynamic? true}` 才加载。
- frontmatter 用内置的 YAML **子集**解析器；子集之外的写法按「读不懂就不加载」处理，
  要完整 YAML 给 `{:parse-yaml f}`。我们自己写出去的 `SKILL.md` 值都是 JSON 写法，任何解析器都读得回来。
- **留给宿主的策略**（本模块不做）：把内容标上来源 server、按 (server, uri) 记身份、审批与清单绑定、
  忽略 `allowed-tools` 这类放宽权限的 frontmatter。

## 扩展方法、completion 与 MRTR 的几个帮手

```clojure
(srv/server
 {:name "acme" :version "1.0" :title "Acme 工具"             ;; title / description / website-url / icons 只用于显示
  :extensions {"com.acme/reports" {}}
  ;; 扩展方法：内建方法优先；协议错误用 method-error
  :methods {"reports/run" (fn [params _server]
                            (if-let [id (get params "id")]
                              {"ran" id}
                              (srv/method-error :invalid-params "缺少 id")))}
  ;; completion/complete：给了 handler 才声明 completions 能力
  :complete (fn [{:keys [ref argument context]}] {:values ["python" "pytorch"]})})

(mc/request-method! c "reports/run" {"id" 7})
(mc/complete c {"type" "ref/prompt" "name" "code_review"} {"name" "language" "value" "py"})
```

- 工具 / 资源 / 资源模板 / 提示词定义里的 `:title` `:annotations` `:icons` `:size` `:_meta` 原样带上 wire。
- `srv/url-elicitation-request`：URL 模式的 elicitation。**密钥与凭据必须走 URL 模式**，不许用 form 收。
- handler 返回 `input_required` 时，server 会对照这条请求的 `clientCapabilities`：客户端没声明的能力不许要，
  回 `-32021` 并在 `data.requiredCapabilities` 里列出缺的那几项（`elicitation: {}` 只算 form）。
- `srv/request-state-codec`：给 `requestState` 签名（HMAC-SHA256）。它在重试里是客户端可改的，
  影响授权或业务逻辑时必须保护：

```clojure
(let [{:keys [encode decode]} (srv/request-state-codec (System/getenv "MCP_STATE_SECRET"))]
  (srv/input-required {:requests {"confirm" (srv/elicitation-request {"message" "确认下单?"})}
                       :state (encode {"order" "A-17"})})
  (decode "被改过的字符串"))   ;; => nil（不抛：当作没带状态）
```

- client 选项 `:trace-context`（map 或零参函数）把 W3C `traceparent` / `tracestate` / `baggage` 放进 `_meta`；
  `:cache-max-entries` 给 result cache 设条数上限（缺省 512）。

## 连接池：不可达冷却 + 客户端作用域

```clojure
(require '[im.ttalk.agent.mcp.tools :as mcp-tools])

(def pool (mcp-tools/server-pool [{:url "https://a.example/mcp" :server-id "a"}
                                  {:command ["npx" "-y" "some-server"] :server-id "b"}]
                                 :cooldown-ms 30000        ;; 连不上的 server 冷却多久
                                 :client-scope :shared))   ;; :shared（缺省）| :per-call | (fn [spec] client)

(mcp-tools/pool-tools pool)            ;; 当前可用 server 的工具（会先 refresh!：重试冷却已过的）
(mcp-tools/available? pool "a_tool")  ;; 冷却中的 server 的工具 → false；池外工具一律 true
(mcp-tools/pool-status pool)
```

调用时**传输层**失败（不是 server 回的 JSON-RPC 错误）⇒ 该 server 冷却；冷却中它的工具快速失败、不碰网络。
配 core 的 `tool-availability-filter`（`(flt/tool-availability-filter #(mcp-tools/available? pool %))`），
冷却中的工具就不出现在这一轮发给模型的工具列表里，请求照常进行。本模块仍不依赖 agent 侧任何模块。

## 几条要知道的

1. **传输就是一个函数**。`(fn [msg] resp)` 就是合法 `Transport`——测试因此不起服务、
   不起进程，一个纯函数把整条双时代逻辑跑完；
2. **连接发生在装配期**。`connect-servers` 会真的去连、去 `tools/list`：server 挂了
   在起服务时就知道，而不是每轮对话多一次网络往返。代价是 server 中途加工具要重启；
   **运行中**挂掉的那一半交给连接池 `mcp-tools/server-pool`（下一节）；
3. **工具失败 ≠ 协议失败**。`isError` 是"活没干成"（回给模型让它换个说法），
   JSON-RPC 错误是"我们之间说话出了问题"（抛出来）。两者在客户端与服务端都分开；
4. **服务端默认不外泄异常消息**。对面是外部客户端，异常消息里常有路径与内部结构；
   缺省只回类名，完整消息进日志。本地开发用 `:expose-error-messages? true`；
5. **工具名清洗**。server 给的名字常带 `.` `/`（`server.tool`），而 OpenAI / Anthropic 只认 `^[a-zA-Z0-9_-]{1,64}$`：
   内联工具的 `:name` 是 `mcp-tools/wire-name` 清洗过的（`a.b/c` → `a_b_c`，超 64 截断 + 6 位哈希），`:original-name`
   是原名，**调 server 用原名**。算法与 core 的 `tool/sanitize-name` 逐字相同；清洗后撞名由 `build-chat-client` 加哈希改名。
   `available?` 认 wire 名也认原名；
6. **兼容边界**：modern client 是可选路径；钉住 legacy `:protocol-version` 或对面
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
