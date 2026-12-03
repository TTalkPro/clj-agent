# clj-agent-a2a

[Agent2Agent（A2A）协议](https://a2a-protocol.org/latest/specification/) **1.0** 的服务端与客户端：一个 agent 把任务交给另一个
（不透明的）远程 agent。设计：[designs/a2a-module.md](../../designs/a2a-module.md)。

依赖：`im.ttalk/clj-http`（客户端与推送投递的 HTTP 传输）、clj-agent-core / clj-agent-client（clj-agent 执行器 adapter；
client 顺带传递 SQLite adapter 要的 next.jdbc）、cheshire、timbre。**零 web 依赖**：Ring 路由在 `clj-agent-server`。

## 四处 adapter

| 关注点 | 协议 / 契约 | 自带的 adapter |
|---|---|---|
| HTTP 服务端 | `im.ttalk.agent.a2a.endpoint` 的纯函数（中立请求 map ⇒ 中立响应） | `im.ttalk.agent.server.a2a`（clj-agent-server，Ring）⇒ Jetty / http-kit / Undertow |
| HTTP 客户端 | clj-http 的 transport 契约（选项 `:http-transport`） | JDK（缺省）、clj-http-apache、clj-http-netty |
| 存储 | `im.ttalk.agent.a2a.store/TaskStore` | `in-memory-store`（缺省）、`im.ttalk.agent.a2a.store.sqlite`（按需加载） |
| 执行器 | `im.ttalk.agent.a2a.executor/Executor` | 普通 fn、`im.ttalk.agent.a2a.executor.agent`（clj-agent 工具循环）、自定义 record |

## 服务端

```clojure
(require '[im.ttalk.agent.a2a.server :as a2a]
         '[im.ttalk.agent.a2a.convert :as convert]
         '[im.ttalk.agent.server.a2a :as a2a-http]
         '[im.ttalk.agent.server.jetty :as jetty])

(def srv
  (a2a/server {:card {:name "Echo" :description "Echoes your message"
                      :interfaces [{:url "http://127.0.0.1:8080/a2a" :binding :jsonrpc}
                                   {:url "http://127.0.0.1:8080/a2a/rest" :binding :http-json}]}
               :executor (fn [{:keys [message]}]
                           [:ok (str "echo: " (convert/message-text message))])}))

(jetty/start (a2a-http/routes srv {}) {:port 8080})
;; GET  /.well-known/agent-card.json   POST /a2a（JSON-RPC）   * /a2a/rest/...（HTTP+JSON）
```

进程内直接调操作层（测试、嵌入）：`(im.ttalk.agent.a2a.ops/call srv :send-message {"message" …})`。

### 执行器

`(fn [ctx] result)`；ctx 带 `:task`（可调 `im.ttalk.agent.a2a.task` 的 `working!` `add-artifact!` `append-artifact!` 发流式事件）、
`:task-id` `:context-id` `:message` `:history` `:extensions` `:tenant` `:owner` `:metadata`。

| 返回 | 效果 |
|---|---|
| `[:ok content]` | 产物 + `TASK_STATE_COMPLETED` |
| `[:message content]` | 只回一条 Message，不建任务（新任务以临时任务起跑，执行器发出对外可见的事件前都不登记、不入库） |
| `[:input-required q]` `[:auth-required x]` | 中断态，客户端带 `taskId` 续接 |
| `[:rejected r]` `[:error r]` | 拒绝 / 失败 |

接 clj-agent：

```clojure
(require '[im.ttalk.agent.a2a.executor.agent :as a2a-agent]
         '[im.ttalk.agent.chat-client :as chat-client]
         '[im.ttalk.agent.filter.memory :as mf]
         '[im.ttalk.agent.memory :as memory])

(def mem (memory/in-memory-store))
(def cc (chat-client/build-chat-client {:chat-model chat-model :tools [] :filters [(mf/memory-filter mem)]}))
(a2a/server {:card card :executor (a2a-agent/executor cc {:memory-store mem})})
;; contextId = 会话 ID（多轮接上）；工具审批挂起 ⇒ input-required，回 approve / reject 续跑；
;; 选项 :reply :message（纯问答，只回 Message）、:stream? true（token 分块进产物）
```

跨进程续跑：挂起快照存进 clj-agent 的 PauseStore（缺省进程内）。配 SQLite 的 PauseStore 和 SQLite 任务存储，
进程重启后带 taskId 回 approve / reject 照样续跑（环境类失败的挂起：approve ⇒ 重跑，其他 ⇒ 把错误交给模型）：

```clojure
(require '[im.ttalk.agent.pause :as pause]
         '[im.ttalk.agent.a2a.store.sqlite :as a2a-sqlite])

(a2a/server {:card card
             :store (a2a-sqlite/sqlite-store "agent.db")
             :executor (a2a-agent/executor cc {:memory-store mem
                                               :pause-store (pause/sqlite-pause-store "agent.db")})})
```

### 存储

任务对象每次变化整条写穿存储；终态 / 空闲的任务对象会退休，之后读存储、按需重建；记录停在 SUBMITTED / WORKING 而对象已不在
（进程重启）⇒ 重建时置 FAILED。

```clojure
(require '[im.ttalk.agent.a2a.store :as store]
         '[im.ttalk.agent.a2a.store.sqlite :as a2a-sqlite])

(store/in-memory-store {:ttl-ms 86400000 :max-tasks 10000})   ; 缺省（不给 :store 时用它）
(a2a-sqlite/sqlite-store "agent.db")                           ; 重启后任务还在，中断态任务能续接
```

自定义存储实现 `store/TaskStore`（`put-task!` `get-task` `list-tasks` `delete-task!` 与四个推送配置方法、`close!`）；
记录可用 `store/record->json` / `store/json->record` 转成纯 JSON 再存。

### server 选项

`:card` `:extended-card` `:executor` `:store` `:streaming?` `:push-notifications?` `:supported-versions`（缺省 `["1.0"]`，
缺 `A2A-Version` 头按 1.0）`:blocking-timeout-ms`（60000）`:task-retention-ms`（60000）`:task-idle-timeout-ms`（300000）
`:max-push-configs`（10）`:allow-private-webhooks?`（false）`:push`（投递器选项，含 `:http-transport`）
`:authenticate`（`(fn [request] principal-or-nil)`，principal = `{:owner … :authenticated? …}`；任务按 owner + tenant 隔离）。

## 客户端

```clojure
(require '[im.ttalk.agent.a2a.client :as client])

(def c (client/connect "https://agent.example.com" {:api-key "…"}))     ; 取名片、按名片顺序挑接口
(client/send-message c (client/text-message "hi"))                      ; => {"task" …} 或 {"message" …}
(client/send-streaming-message c (client/text-message "hi") {:on-event prn})
(client/client "https://host/a2a/rest" {:binding :http-json :http-transport transport})
```

其余操作：`get-task` `list-tasks` `cancel-task` `subscribe-to-task` `create-push-config` `get-push-config` `list-push-configs`
`delete-push-config` `get-extended-agent-card` `call`。对端 A2A 错误 ⇒ ex-info，`(client/remote-error e)` = `{:type :message :metadata}`。

远端 agent 当 clj-agent 工具（普通 map，conj 进 `:tools`）：

```clojure
(require '[im.ttalk.agent.a2a.tools :as a2a-tools])
(a2a-tools/remote-agent-tool c {})   ; => {:name "ask_<agent>" :description … :input_schema … :handler …}
```

## 命名空间

| ns | 内容 |
|---|---|
| `im.ttalk.agent.a2a.types` | 任务状态 / 角色枚举、时间戳、协议常量 |
| `im.ttalk.agent.a2a.convert` | 1.0 JSON 编解码与便捷构造 |
| `im.ttalk.agent.a2a.errors` | 线协议错误表（-32001～-32009、ErrorInfo、google.rpc.Status）与库级错误 |
| `im.ttalk.agent.a2a.jsonrpc` | JSON-RPC 方法名 ⇄ 操作 |
| `im.ttalk.agent.a2a.card` | Agent Card 生成 / 校验 / 选接口 / ETag |
| `im.ttalk.agent.a2a.card-sign` | 名片签名（JCS + JWS：ES256 / RS256 / EdDSA） |
| `im.ttalk.agent.a2a.store` | 存储协议 + 内存 adapter |
| `im.ttalk.agent.a2a.store.sqlite` | SQLite 存储 adapter（按需加载） |
| `im.ttalk.agent.a2a.executor` | 执行器协议 + fn adapter |
| `im.ttalk.agent.a2a.executor.agent` | clj-agent 工具循环执行器 adapter |
| `im.ttalk.agent.a2a.task` | 任务对象：状态机、产物分块、订阅、临时任务、写穿 |
| `im.ttalk.agent.a2a.push` | 推送投递（SSRF 闸、按序、重试） |
| `im.ttalk.agent.a2a.server` | 服务端实例：名片、活任务表、重建、退休 |
| `im.ttalk.agent.a2a.ops` | 11 个操作（与绑定无关） |
| `im.ttalk.agent.a2a.rest` | HTTP+JSON 路由 |
| `im.ttalk.agent.a2a.endpoint` | 与框架无关的 HTTP 端点（JSON-RPC / REST / 名片） |
| `im.ttalk.agent.a2a.client` | 客户端（两种绑定、SSE 聚合） |
| `im.ttalk.agent.a2a.tools` | 远端 agent ⇒ 内联工具 |

不做：gRPC 绑定、0.3 线协议。
