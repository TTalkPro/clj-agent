# A2A API

Module: `im.ttalk/clj-agent-a2a`

Source: [`modules/clj-agent-a2a/src`](../../../modules/clj-agent-a2a/src)

The module implements [Agent2Agent (A2A) protocol](https://a2a-protocol.org/latest/specification/)
**1.0**: one agent hands a task to another, opaque, remote agent. It contains the
data model, the task lifecycle, the eleven protocol operations, a
framework-neutral HTTP endpoint, and a client for both the JSON-RPC and HTTP+JSON
bindings. It has no web dependency; Ring routes live in `clj-agent-server`
(see [Server API](server.md)).

Four concerns are adapters:

| Concern | Contract | Shipped adapters |
|---|---|---|
| HTTP server | Pure functions in `im.ttalk.agent.a2a.endpoint` | `im.ttalk.agent.server.a2a` (Ring) on Jetty, http-kit, or Undertow |
| HTTP client | clj-http transport contract (`:http-transport`) | JDK (default), `clj-http-apache`, `clj-http-netty` |
| Task storage | `im.ttalk.agent.a2a.store/TaskStore` | In-memory (default), SQLite (`im.ttalk.agent.a2a.store.sqlite`) |
| Executor | `im.ttalk.agent.a2a.executor/Executor` | Plain functions, the clj-agent tool loop (`im.ttalk.agent.a2a.executor.agent`), custom records |

Only protocol version 1.0 is implemented. A request without an `A2A-Version`
header is treated as 1.0; an explicit unsupported version is rejected with
`VersionNotSupported` (-32009). The gRPC binding is not provided.

## Server instance

Namespace: `im.ttalk.agent.a2a.server`

```clojure
(require '[im.ttalk.agent.a2a.server :as a2a]
         '[im.ttalk.agent.a2a.convert :as convert])

(def srv
  (a2a/server
    {:card {:name "Echo"
            :description "Echoes your message"
            :interfaces [{:url "http://127.0.0.1:8080/a2a" :binding :jsonrpc}
                         {:url "http://127.0.0.1:8080/a2a/rest" :binding :http-json}]}
     :executor (fn [{:keys [message]}]
                 [:ok (str "echo: " (convert/message-text message))])}))

(a2a/close! srv)
```

| Option | Default | Meaning |
|---|---|---|
| `:card` | required | Agent Card configuration (see [Agent Card](#agent-card)) |
| `:executor` | required | Executor adapter |
| `:store` | in-memory store | Task storage adapter |
| `:extended-card` | none | Card overrides visible only to authenticated callers |
| `:streaming?` / `:push-notifications?` | `true` | Advertised capabilities |
| `:supported-versions` | `["1.0"]` | Accepted `A2A-Version` values |
| `:blocking-timeout-ms` | 60000 | Maximum wait of a blocking `SendMessage` |
| `:task-retention-ms` | 60000 | How long a finished task object stays in memory (the record stays in the store) |
| `:task-idle-timeout-ms` | 300000 | How long an interrupted, unwatched task object stays in memory |
| `:max-push-configs` | 10 | Push configurations per task |
| `:allow-private-webhooks?` | `false` | Allow loopback/private webhook targets (tests only) |
| `:push` | `{}` | Push delivery options, including `:http-transport` |
| `:authenticate` | anonymous | `(fn [request] principal-or-nil)`; `nil` answers 401 |

A principal is `{:owner "..." :authenticated? true}`. Tasks are scoped to the
owner and the request `tenant`; another caller's task is reported as
`TaskNotFound`. The extended card requires `:authenticated? true`.

| Function | Contract |
|---|---|
| `server` | Build a server instance; card generation and store initialization happen here |
| `close!` | Interrupt running executors and close the store |
| `config` | The runtime configuration, including the generated card |
| `lookup` | Find a task in the caller's scope: live object or stored record |
| `activate` | Return a live task object, rebuilding it from the store when needed |

## Operations

Namespace: `im.ttalk.agent.a2a.ops`

The eleven abstract operations, independent of the binding. Inputs and results
are wire JSON maps with string keys.

```clojure
(require '[im.ttalk.agent.a2a.ops :as ops])

(ops/call srv :send-message {"message" (convert/text-message :user "hi")})
;; => {:ok {"task" {...}}}  or  {:ok {"message" {...}}}  or  {:error {:type ... :message ...}}
```

| Operation | JSON-RPC method | HTTP+JSON route |
|---|---|---|
| `:send-message` | `SendMessage` | `POST /message:send` |
| `:send-streaming-message` | `SendStreamingMessage` | `POST /message:stream` |
| `:get-task` | `GetTask` | `GET /tasks/{id}` |
| `:list-tasks` | `ListTasks` | `GET /tasks` |
| `:cancel-task` | `CancelTask` | `POST /tasks/{id}:cancel` |
| `:subscribe-to-task` | `SubscribeToTask` | `POST` (or `GET`) `/tasks/{id}:subscribe` |
| `:create-push-config` | `CreateTaskPushNotificationConfig` | `POST /tasks/{taskId}/pushNotificationConfigs` |
| `:get-push-config` | `GetTaskPushNotificationConfig` | `GET /tasks/{taskId}/pushNotificationConfigs/{id}` |
| `:list-push-configs` | `ListTaskPushNotificationConfigs` | `GET /tasks/{taskId}/pushNotificationConfigs` |
| `:delete-push-config` | `DeleteTaskPushNotificationConfig` | `DELETE /tasks/{taskId}/pushNotificationConfigs/{id}` |
| `:get-extended-agent-card` | `GetExtendedAgentCard` | `GET /extendedAgentCard` |

Every HTTP+JSON route also accepts a leading `/{tenant}` segment.

| Function | Contract |
|---|---|
| `handle` | Run an operation with a request context `{:owner :authenticated? :extensions :version}` |
| `call` | Run an operation as an anonymous caller (tests, in-process use) |
| `stream-next` | Next event of a streaming result: `[:event stream-response]`, `:done`, or `:timeout` |
| `stream-close!` | Close a stream early; an undecided provisional task is discarded |

A blocking `SendMessage` waits for a terminal or interrupted state; set
`"returnImmediately"` in the request configuration to return at once. Streams
start with the task snapshot and close at a terminal state (and also at an
interrupted state for `SendStreamingMessage`).

## Executors

Namespaces: `im.ttalk.agent.a2a.executor`, `im.ttalk.agent.a2a.executor.agent`,
`im.ttalk.agent.a2a.task`

An executor decides what happens when a message arrives. It runs on the task's
virtual thread and receives a context map with `:task`, `:task-id`,
`:context-id`, `:message`, `:history`, `:extensions`, `:tenant`, `:owner`, and
`:metadata`.

| Result | Effect |
|---|---|
| `[:ok content]` | Content (text, Part, Parts, or Artifact) becomes an artifact; task completes |
| `[:message content]` | Reply with a single Message and keep no task (see below) |
| `[:input-required q]` / `[:auth-required x]` | Interrupted state; the client continues with the same `taskId` |
| `[:rejected r]` / `[:error r]` | Rejected / failed |
| anything else | The executor manages the task state itself |

A plain function is an executor because `executor/Executor` is extended to
`clojure.lang.Fn`. Any record implementing `execute` is one too:

```clojure
(require '[im.ttalk.agent.a2a.executor :as executor]
         '[im.ttalk.agent.a2a.task :as task])

(defrecord Shout []
  executor/Executor
  (execute [_ {:keys [message task]}]
    (task/working! task "thinking")
    [:ok (clojure.string/upper-case (convert/message-text message))]))
```

Use `task/working!`, `task/add-artifact!`, and `task/append-artifact!` inside an
executor to stream progress and artifact chunks.

**Message-only replies.** For blocking and streaming sends, a new task starts as
a provisional task: it is not registered, stored, or announced. Status changes
without a message are absorbed. The first externally visible action (a status
with a message, an interrupted or terminal state, an artifact, a blocking
timeout, an executor that ends without a result, or a crash) commits it. If the
executor returns `[:message ...]` before that, the client receives a Message and
nothing is stored. With `returnImmediately`, a push configuration in the request,
or a continued task, the task is committed from the start, and `[:message ...]`
completes it with that message.

### clj-agent executor

```clojure
(require '[im.ttalk.agent.a2a.executor.agent :as a2a-agent]
         '[im.ttalk.agent.chat-client :as chat-client]
         '[im.ttalk.agent.filter.memory :as mf]
         '[im.ttalk.agent.memory :as memory])

(def mem (memory/in-memory-store))
(def cc (chat-client/build-chat-client
          {:chat-model chat-model :tools [] :filters [(mf/memory-filter mem)]}))

(a2a/server {:card card :executor (a2a-agent/executor cc {:memory-store mem})})
```

The A2A `contextId` is the conversation id, so turns in one context share memory.
A paused tool approval becomes `[:input-required ...]`; the client answers with
`approve` or `reject` (or a data part `{"approve": true}`) on the same task, and
the loop resumes. Options: `:reply :message` for question-answer agents,
`:stream? true` to stream tokens into an artifact, `:invoke-opts` passed to the
tool loop, `:decision`, `:pause-text`, and `:pause-store`.

Paused runs are saved as clj-agent pause snapshots (`im.ttalk.agent.pause`) under
the key `a2a-task:<taskId>`. The default store is in-process. With
`(pause/sqlite-pause-store path)` and the SQLite task store, a paused task can be
continued after a process restart: send `approve` or `reject` with the same
`taskId` to the new process. Snapshots carry the transcript, so a non-persistent
ChatMemory still resumes with the right history. Environment-failure pauses
(`:on-env-error :pause`) are handled too: `approve` retries the failed call, any
other answer hands the error to the model.

```clojure
(require '[im.ttalk.agent.pause :as pause])

(a2a-agent/executor cc {:memory-store mem
                        :pause-store (pause/sqlite-pause-store "agent.db")})
```

## Task storage

Namespaces: `im.ttalk.agent.a2a.store`, `im.ttalk.agent.a2a.store.sqlite`

```clojure
(require '[im.ttalk.agent.a2a.store :as store]
         '[im.ttalk.agent.a2a.store.sqlite :as a2a-sqlite])

(store/in-memory-store {:ttl-ms 86400000 :max-tasks 10000})
(a2a-sqlite/sqlite-store "agent.db")
```

A task object writes its whole record to the store on every change (single
writer). Finished or idle task objects retire from memory; later reads use the
store, and continue/cancel/subscribe rebuild the object from the record. A record
left in `SUBMITTED` or `WORKING` without a live object (for example after a
restart) is marked `FAILED` when rebuilt. With the SQLite adapter, interrupted
tasks survive a process restart and can be continued. The SQLite adapter can
share a database file with `im.ttalk.agent.memory.sqlite`.

| Protocol method | Contract |
|---|---|
| `put-task!` / `get-task` / `delete-task!` | Whole-record writes and reads; deleting a task deletes its push configurations |
| `list-tasks` | Filter by owner, tenant, context id, state, and `since`; newest status first; returns `{:tasks :total}` |
| `put-push-config!` / `get-push-config` / `list-push-configs` / `delete-push-config!` | Push configurations, listed in creation order |
| `close!` | Release resources |

`store/record->json` and `store/json->record` convert records for serializing
stores.

## Agent Card

Namespaces: `im.ttalk.agent.a2a.card`, `im.ttalk.agent.a2a.card-sign`

```clojure
(require '[im.ttalk.agent.a2a.card :as card]
         '[im.ttalk.agent.a2a.card-sign :as card-sign])

(card/generate {:name "Echo" :description "Echoes" :url "https://agent.example.com/a2a"})
(card-sign/verify signed-card {"2026-12" public-key})
```

Card configuration keys: `:name`, `:description`, `:url` or `:interfaces`
(`{:url :binding :tenant :protocol-version}`), `:version`, `:provider`,
`:skills`, `:default-input-modes`, `:default-output-modes`, `:extensions`
(`{:uri :description :required? :params}`), `:security-schemes`,
`:security-requirements`, `:documentation-url`, `:icon-url`, and `:sign`
(`{:key :kid :alg}`). Capabilities are filled from the server options.

Signatures use JWS over a JCS (RFC 8785) canonical payload with ES256, RS256, or
EdDSA. Keys may be `java.security` keys, PKCS#8/SPKI PEM text, or JWK maps.

| Function | Contract |
|---|---|
| `card/generate` | Build a card, signing it when `:sign` is given |
| `card/decode` | Validate a remote card |
| `card/select-interface` | First interface whose binding and version the client supports |
| `card/etag` | Strong ETag used by the card endpoint |
| `card-sign/sign` | Add a signature (existing signatures are kept for key rotation) |
| `card-sign/verify` / `card-sign/verify-result` | Verify that at least one signature checks out |

## HTTP endpoint

Namespace: `im.ttalk.agent.a2a.endpoint`

Framework-neutral functions, the A2A counterpart of the MCP server's
`handle-message`. A request is
`{:method "POST" :path "/tasks/t1" :query {"k" ["v"]} :headers {"a2a-version" "1.0"} :body "..."}`;
the response is `{:status :headers :body}` or, for streams,
`{:status 200 :headers ... :stream s :frame f}`, where the host writes one SSE
`data:` line per event from `ops/stream-next`.

| Function | Contract |
|---|---|
| `handle-jsonrpc` | JSON-RPC endpoint, including batches (streaming methods are rejected inside a batch) |
| `handle-rest` | HTTP+JSON endpoint; `:path` is the path below the mount point |
| `agent-card` | Card endpoint with `ETag` / `If-None-Match` |

Preflight order: version, extensions (a card extension marked `required?` that
the client did not declare yields -32008; active extensions are echoed in the
`A2A-Extensions` response header), then `:authenticate`. Ring hosting is
`im.ttalk.agent.server.a2a` in the [Server API](server.md).

## Client

Namespaces: `im.ttalk.agent.a2a.client`, `im.ttalk.agent.a2a.tools`

```clojure
(require '[im.ttalk.agent.a2a.client :as client])

(def c (client/connect "https://agent.example.com" {:api-key "secret"}))
(client/send-message c (client/text-message "hi"))
(client/send-streaming-message c (client/text-message "hi") {:on-event prn})
(client/client "https://host/a2a/rest" {:binding :http-json})
```

| Function | Contract |
|---|---|
| `discover` / `get-agent-card` | Fetch and validate the card at `/.well-known/agent-card.json` |
| `connect` | Discover (or take a card map) and pick the first mutually supported interface |
| `client` | Point at an endpoint directly (`:binding :jsonrpc` or `:http-json`) |
| `send-message` | Blocking send; options `:context-id :task-id :history-length :return-immediately? :accepted-output-modes :push-config :metadata` |
| `send-streaming-message` / `subscribe-to-task` | `:on-event` receives each StreamResponse (return `:stop` to disconnect); returns the aggregated task or message |
| `get-task` `list-tasks` `cancel-task` | Task operations |
| `create-push-config` `get-push-config` `list-push-configs` `delete-push-config` | Push configuration operations |
| `get-extended-agent-card` | Authenticated card |
| `call` | Any non-streaming operation by keyword |
| `remote-error` | The remote error map `{:type :message :metadata}` from a thrown exception |

Client options: `:http-transport`, `:headers`, `:api-key` (sent as a bearer
token), `:extensions`, `:timeout-ms`, `:tenant`, and `:bindings` for `connect`.
A remote A2A error throws an ex-info whose `errors/kind` is `:remote-error`;
transport failures have kind `:transport-error`.

A remote agent can be an ordinary inline tool for clj-agent:

```clojure
(require '[im.ttalk.agent.a2a.tools :as a2a-tools])

(a2a-tools/remote-agent-tool c {})
;; => {:name "ask_<agent>" :description ... :input_schema ... :handler ...}
```

Conj the map into `:tools`. Arguments are `message` and optional `context_id` /
`task_id`; a remote follow-up question is returned to the model with the task id.

## Protocol data and errors

Namespaces: `im.ttalk.agent.a2a.types`, `im.ttalk.agent.a2a.convert`,
`im.ttalk.agent.a2a.errors`, `im.ttalk.agent.a2a.jsonrpc`,
`im.ttalk.agent.a2a.rest`, `im.ttalk.agent.a2a.push`

- `types`: task states as keywords (`:submitted` ... `:rejected`) mapped to
  `TASK_STATE_*`, roles mapped to `ROLE_*`, ISO 8601 millisecond timestamps.
- `convert`: input validation that narrows wire JSON to the specified fields,
  output encoders (`encode-task`, `stream-response`, ...), and builders
  (`text-message`, `text-part`, `data-part`, `new-artifact`, `message-text`).
- `errors`: protocol errors `{:type :message :metadata}` rendered as JSON-RPC
  errors with `google.rpc.ErrorInfo` details or as `google.rpc.Status` bodies, and
  library errors classified by `errors/kind`.
- `jsonrpc` and `rest`: method names and HTTP+JSON routing.
- `push`: webhook delivery of StreamResponse events, in order per configuration,
  with retries and an SSRF guard (loopback, private, and link-local targets are
  rejected unless `:allow-private-webhooks?`).

| Error | JSON-RPC | HTTP |
|---|---|---|
| `:task-not-found` | -32001 | 404 |
| `:task-not-cancelable` | -32002 | 400 |
| `:push-notification-not-supported` | -32003 | 400 |
| `:unsupported-operation` | -32004 | 400 |
| `:content-type-not-supported` | -32005 | 400 |
| `:invalid-agent-response` | -32006 | 500 |
| `:extended-agent-card-not-configured` | -32007 | 400 |
| `:extension-support-required` | -32008 | 400 |
| `:version-not-supported` | -32009 | 400 |
| `:unauthenticated` | -32010 | 401 |
