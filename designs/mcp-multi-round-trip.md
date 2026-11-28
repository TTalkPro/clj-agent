# MCP 2026 Multi Round-Trip Requests

> Status: ✅ Implemented in `tasks/M-02.md`.
> Scope: client call sites and server result helpers in `modules/clj-agent-mcp`.

## Problem

The old implementation returns `resultType: input_required` verbatim and asks every
caller to implement MRTR. That forces each host to know the wire shape and violates the
protocol's useful invariant that a client can complete supported requests in-band.

## Design

### Server author API

Tool, resource, and prompt handlers may return a value produced by:

```clojure
(mcp.server/input-required
  {:requests {"approval" (mcp.server/elicitation-request {...})
              "answer"   (mcp.server/sampling-request {...})}
   :state "signed-opaque-state"})
```

The helper validates the resulting map:

- at least one of `requests` or `state` exists;
- request keys are strings;
- each request has a method in the allowed set (`elicitation/create`,
  `sampling/createMessage`, `roots/list`) and a params map;
- `state` is a string.

The helper returns an ordinary map. The dispatcher recognizes it and emits
`resultType: input_required`; legacy clients receive the same map through the existing
result encoder. This module deliberately does **not** sign `requestState`; state minting
and verification belong to the application.

### Client fulfillment API

Client options gain:

- `:input-required {:auto-fulfill true :max-rounds 3 :handler (fn [{:keys [requests state round]}] responses)}`

For the three methods allowed by the specification (`tools/call`, `resources/read`,
`prompts/get`), the client:

1. detects `input_required`;
2. calls `handler` once per round with the raw requests and exact state;
3. validates that the handler returns a map;
4. retries with a new JSON-RPC id;
5. copies `requestState` byte-for-byte;
6. places responses at the top-level `inputResponses` key;
7. never caches a retry result;
8. returns the input-required result unchanged when `auto-fulfill` is false, no handler
   is configured, or the round cap is exhausted.

Responses are returned exactly as produced. This module does not validate the response
against each request schema; schema validation belongs to the host that interacted with
the user or model.

## Explicitly not in this design

- No signed state codec. The server-side helper documents that caller-supplied state is
  attacker-controlled.
- No automatic elicitation UI, model sampling, or roots selection.
- No server-to-client push channel.

## Acceptance

- Helpers reject malformed input at construction/handler time.
- A loopback client/server round trip completes an elicitation MRTR without exposing
  JSON-RPC details to application code.
- Manual mode returns the first input-required result.

