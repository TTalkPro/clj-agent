# MCP API

Module: `im.ttalk/clj-agent-mcp`

Source: [`modules/clj-agent-mcp/src`](../../../modules/clj-agent-mcp/src)

## Client

Namespace: `im.ttalk.agent.mcp.client`

```clojure
(require '[im.ttalk.agent.mcp.client :as client]
         '[im.ttalk.agent.mcp.transport :as transport])

(def c (client/client {:transport (transport/http-transport {:url "https://example.com/mcp"})}))
(client/connect! c)
(client/list-tools c)
(client/call-tool c "search" {"query" "clojure"})
```

| Function | Contract |
|---|---|
| `client` | Create a client; no network call yet |
| `connect!` | Negotiate protocol capabilities; idempotent |
| `list-tools` | Return the server's raw tool descriptors |
| `call-tool` | Call a tool and return its MCP result |
| `read-resource` | Read an MCP resource |
| `get-prompt` | Read an MCP prompt template |
| `instructions` | Server usage guidance suitable for a system prompt |
| `request!` | Send a named protocol request |

Transports are in `im.ttalk.agent.mcp.transport`: Streamable HTTP and stdio. A
plain `(fn [message] response)` is also a valid transport for tests.

## Server

Namespace: `im.ttalk.agent.mcp.server`

```clojure
(def s (mcp/server {:name "my-server"
                    :version "1.0"
                    :tools [weather-tool]
                    :instructions "Use tools only when needed."}))
```

`handle-message` is a pure one-message-in/one-response-out function and is the
preferred entry point for HTTP hosts. `stdio-server!` runs the stdio transport and
blocks until stdin closes. The server reports only capabilities it can actually
serve. A ready-made Ring endpoint (with server push) lives in
`im.ttalk/clj-agent-server-core` — see [Server API](server.md).

### Server push (0.10)

Namespace: `im.ttalk.agent.mcp.notifier`

```clojure
(require '[im.ttalk.agent.mcp.notifier :as notifier]
         '[im.ttalk.agent.mcp.server :as srv])

(def hub (notifier/notifier))
(def s (srv/server {:name "my-server" :version "1.0" :tools [weather-tool] :notifier hub}))

(notifier/tools-changed! hub)   ; tell every open listener; returns how many got it
(notifier/close-all! hub)       ; end every stream gracefully
```

| Function | Contract |
|---|---|
| `notifier` | Create a broadcast hub (mutable, outlives per-request server values) |
| `tools-changed!` / `prompts-changed!` / `resources-changed!` / `resource-updated!` / `notify!` | Deliver a notification to the listeners that want it |
| `listener-count` / `close-all!` | Count open listeners; end them all gracefully |

With `:notifier` the server accepts `subscriptions/listen` filters for what it has
(tools always; prompts / resources when present) and reports `listChanged` in its
capabilities. Modern listeners receive only the kinds they subscribed to; legacy
listeners (HTTP GET push stream, stdio after `initialize`) receive everything.

`serve-subscription!` streams incrementally: `(srv/serve-subscription! sub write! {:closed cf})`
registers the event source before writing the acknowledgment, writes each event as it
arrives, and stops when `cf` completes or `write!` returns `false`. `stdio-server!`
serves listen streams on virtual threads so the read loop keeps running.

### Tool errors and logging

| Option | Contract |
|---|---|
| `:on-tool-error` | `(fn [{:keys [tool args exception ctx]}] ...)`: a string becomes an `isError` text result, a map is returned as the `CallToolResult` (with `isError` added), `nil` keeps the default |
| `:log` | `nil` = timbre (default), `false` = silent, `(fn [level message data])` = host-defined |
| `:expose-error-messages?` | Include exception messages in the default error result (default `false`: class name only) |

`(srv/call-tool-result m)` marks a handler's return value as a complete
`CallToolResult` that is passed through unchanged. Legacy `ping` answers `{}`;
modern `ping` stays `-32601` (removed in 2026-07-28).

Protocol constants and envelopes are isolated in
`im.ttalk.agent.mcp.protocol`. It supports the modern per-request protocol era and
the legacy `initialize` handshake era.

## Tool bridging

Namespace: `im.ttalk.agent.mcp.tools`

| Function | Purpose |
|---|---|
| `connect-servers` | Connect to servers and list converted tools |
| `->inline-tool` | Convert one MCP tool descriptor to an inline tool map |
| `with-tools` | Merge converted MCP tools into an agent configuration |
| `result-text` | Render an MCP result for the LLM history |
| `app-tools` | Identify tools advertising MCP Apps UI resources |

MCP tools become ordinary inline tools from the agent loop's perspective, while
retaining annotations needed for approval and UI integration.

### Server pool

| Function | Purpose |
|---|---|
| `server-pool` | Pool of servers with `:cooldown-ms` (default 30 s) and `:client-scope` (`:shared`, `:per-call`, or `(fn [spec] client)`) |
| `refresh!` / `pool-tools` | Connect servers that are new or past their cool-down; return the tools of reachable servers |
| `available?` / `available-tool-names` | Whether a pooled tool is usable now. Tools outside the pool always count as available |
| `pool-status` / `close-pool!` | Inspect servers; close shared clients |

When a call fails at the transport level (not a JSON-RPC error), its server is put
on cool-down. During the cool-down its tools fail fast without touching the network.
Pair the pool with core's `tool-availability-filter`, and those tools drop out of the
tool list for the current round instead of failing the request.
