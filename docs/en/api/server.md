# HTTP Server API

Module: `im.ttalk/clj-agent-server-core`, `im.ttalk/clj-agent-server`, `im.ttalk/clj-agent-server-jetty`

Source: [`modules/clj-agent-server-core/src`](../../../modules/clj-agent-server-core/src),
[`modules/clj-agent-server/src`](../../../modules/clj-agent-server/src)

The server modules are written to the Ring SPEC. They produce handlers and streaming
response bodies; they do not depend on a particular HTTP server implementation.

| Module | Contents | Depends on |
|---|---|---|
| `clj-agent-server-core` | routing, guard, origin, SSE, strings, MCP endpoint, http-kit / Undertow shims | `clj-agent-mcp`, ring-core |
| `clj-agent-server` | AG-UI and A2A routes | `clj-agent-server-core`, `clj-agent-agui`, `clj-agent-a2a` |
| `clj-agent-server-jetty` | Jetty 12 host | `clj-agent-server-core` |

Namespace names did not change when `clj-agent-server-core` was split out (0.10):
projects that depend on `clj-agent-server` still get every namespace. A host that only
serves MCP needs `clj-agent-server-core` and `clj-agent-server-jetty`.

## MCP endpoint with push

Namespace: `im.ttalk.agent.server.mcp` (module `clj-agent-server-core`)

```clojure
(require '[im.ttalk.agent.mcp.notifier :as notifier]
         '[im.ttalk.agent.mcp.server :as srv]
         '[im.ttalk.agent.server.jetty :as jetty]
         '[im.ttalk.agent.server.mcp :as mcp-http]
         '[im.ttalk.agent.server.origin :as origin])

(def hub (notifier/notifier))
(defn server-for [_req] (srv/server {:name "editor" :version "1.0" :tools (current-tools) :notifier hub}))

(def host (jetty/start (mcp-http/routes "/mcp" server-for {:origin-allowed (origin/origin-loopback)})
                       {:host "127.0.0.1" :port 0
                        :guard {:token token :loopback-host-only? true}}))
(notifier/tools-changed! hub)
```

| Request | Response |
|---|---|
| `POST` JSON-RPC | JSON; notifications 202; validation errors 400 |
| `POST subscriptions/listen` (modern) | 200 `text/event-stream`: acknowledgment, events as they happen, graceful close; heartbeat comment every `:heartbeat-ms` (default 15000) |
| `GET` with `Accept: text/event-stream` (legacy, 2025-11-25 and older) | SSE push stream when the server has a `:notifier`; 406 without SSE in `Accept`; 405 without a hub or with a modern version header |
| `OPTIONS` | preflight 204 |

`server` may be a server value or `(fn [req] server)` (built per request). A dropped
client is noticed on the next write (the heartbeat), and Jetty shutdown ends every
stream; both unregister the listener from the hub.

### Trimmed runtimes (jlink)

The MCP endpoint on Jetty needs only `java.base,java.sql` (measured on JDK 25;
`java.base` alone fails on `java.sql.Timestamp`). The list is in
`scripts/jlink-modules.txt`; `bb jlink-check` builds a runtime from it and runs
`scripts/jlink_smoke.clj` inside. Add `java.net.http` if the host also uses the MCP
client or clj-http, and `jdk.httpserver` if it uses `com.sun.net.httpserver`.

## Route assembly

Namespaces: `im.ttalk.agent.server.agui`, `im.ttalk.agent.server.mcp`,
`im.ttalk.agent.server.a2a`, `im.ttalk.agent.server.routing`

```clojure
(require '[im.ttalk.agent.server.agui :as agui]
         '[im.ttalk.agent.server.mcp :as mcp-http]
         '[im.ttalk.agent.server.routing :as routing])

(def handler
  (routing/router
    (into (agui/routes "/api/agent" host)
          (mcp-http/routes "/mcp" mcp-server))))
```

AG-UI endpoints include:

```text
GET    {prefix}/info
POST   {prefix}/agent/:id/run
POST   {prefix}/agent/:id/connect
POST   {prefix}/agent/:id/stop/:threadId
GET    {prefix}/threads
GET    {prefix}/threads/:id/messages
GET    {prefix}/threads/:id/events
GET    {prefix}/threads/:id/state
PATCH  {prefix}/threads/:id
POST   {prefix}/threads/:id/archive
DELETE {prefix}/threads/:id
```

These thread endpoints require a configured `:thread-store`. The handler returns
501 for a store that does not implement a requested capability slot.

MCP over Streamable HTTP uses `POST {prefix}`; route support is provided by
`im.ttalk.agent.server.mcp`.

A2A 1.0 routes come from `im.ttalk.agent.server.a2a`, which hosts the pure
functions of `im.ttalk.agent.a2a.endpoint` (see [A2A API](a2a.md)):

```clojure
(require '[im.ttalk.agent.a2a.server :as a2a]
         '[im.ttalk.agent.server.a2a :as a2a-http])

(def a2a-server (a2a/server {:card {:name "echo" :description "Echo agent"
                                    :url "http://127.0.0.1:3000/a2a"}
                             :executor (fn [_ctx] [:ok "hi"])}))
(a2a-http/routes a2a-server {})
```

```text
GET    /.well-known/agent-card.json   Agent Card (ETag / 304)
POST   /a2a                           JSON-RPC (batches; streaming methods answer with SSE)
*      /a2a/rest/...                  HTTP+JSON binding
```

Paths are configurable (`:card-path`, `:jsonrpc-path`, `:rest-path`; `nil` turns a
binding off). Other options: `:heartbeat-ms`, `:max-body-bytes`, and the same
Origin policy as the MCP endpoint (`:origin-allowed`, `:credentials?`,
`:allow-headers`): requests with a disallowed Origin get 403, server-to-server
calls without an Origin pass.

## Host and security

`im.ttalk.agent.server.agui.host` owns run pumps, replay rings, heartbeat shutdown,
and cancellation hooks. CORS is deny-by-default when an Origin is present; use
`im.ttalk.agent.server.origin/origin-allow` (also available as
`im.ttalk.agent.server.agui.http/origin-allow`) to configure explicit origins, or
`origin-loopback` to admit only `http(s)://` loopback origins.

`im.ttalk.agent.server.guard` supplies local-loopback Host checking and token
authentication through headers, bearer tokens, or query parameters. Bind non-loopback
interfaces only with an explicit security plan.

## Ring adapters

The default host is `im.ttalk.agent.server.jetty`:

```clojure
(require '[im.ttalk.agent.server.jetty :as jetty])

(def server (jetty/start handler {:port 3000}))
(jetty/base-address server)
(jetty/stop! server)
```

Jetty supports Ring SPEC streaming natively. Adapter-side shims for http-kit and
Undertow are available in `im.ttalk.agent.server.adapter.http-kit` and
`.adapter.undertow` because those servers do not implement the SPEC streaming body
protocol.
