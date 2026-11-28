# MCP 2026 subscriptions/listen

> Status: ✅ Implemented in `tasks/M-03.md`.
> Scope: protocol wire helpers, client stream reader, server subscription seam.

## Problem

`subscriptions/listen` is a long-lived POST response stream. The current HTTP transport
collapses an SSE body to its first JSON value and the server has no way to represent an
acknowledged subscription stream.

## Design

### Wire helpers

`protocol` owns exact method/key names and constructors for:

- `notifications/subscriptions/acknowledged`;
- the four filter names (`toolsListChanged`, `promptsListChanged`,
  `resourcesListChanged`, `resourceSubscriptions`);
- subscription id placement in `_meta`;
- graceful close result.

Filter normalization accepts keyword keys but emits the exact wire keys. Empty/absent
URIs are dropped and deduplicated.

### Server seam

`server/handle-message` does not own an event loop. A `subscriptions/listen` request
returns a server-namespaced `Subscription` record describing one subscription:

```clojure
{:subscription true
 :id ...
 :filter accepted
 :events (fn [] infinite-or-finite-sequence)
 :close-result ...}
```

The web layer decides whether to serialize this record directly or adapt it to its own
streaming primitives. A `serve-subscription!` helper is provided for tests and simple
owners: it writes the acknowledgment first, serializes events with their subscription id,
and writes the graceful-close response last. Server change sources are injectable via
`:subscriptions`; no global registry is added.

### Client seam

The HTTP transport gains a streaming listener that:

1. POSTs `subscriptions/listen` with `Accept: text/event-stream`;
2. reads SSE events incrementally;
3. parses each complete `data` frame;
4. invokes `:on-message`;
5. resolves after the graceful-close result;
6. returns a close function.

`client/listen!` normalizes filters, validates that the first subscription message is an
acknowledgment, attaches handlers, and returns subscription state. It works against the
loopback record's event source for tests.

## Explicitly not in this design

- No reconnect/resume policy. The revision removed SSE resume.
- No persistent subscription registry or multi-process fanout.
- No framework server integration beyond the generic helper.

## Acceptance

- Constructors use exact wire keys and subscription ids.
- Loopback listener receives ack/events/close in order and rejects a non-ack first frame.
- HTTP SSE listener test feeds multi-frame data without starting a socket server.

