# MCP 2026 cacheable results

> Status: ✅ Implemented in M-04（2026-11-28）.
> Scope: server result decoration and client response cache.

## Problem

Discovery emits conservative cache fields, but the other cacheable operations do not,
and clients fetch every page/resource again even when the server advertised freshness.

## Design

### Server side

Server options gain:

```clojure
:cache-hints {:default {:ttl-ms 60000 :cache-scope :private}
              :ops {:tools/list {:ttl-ms 300000 :cache-scope :public}
                    :resources/read {:ttl-ms 10000 :cache-scope :private}}
              :resources {"mem://note" {:ttl-ms 1000 :cache-scope :private}}}
```

Resolution is most specific first: resource URI, operation, default, then conservative
zero/private. The same policy applies to discovery, the three list operations, resource
template list, and resource read. Negative or unknown scopes are rejected at server
construction. Legacy responses do not receive hints.

### Client side

The client stores complete response maps, including hints, in an in-memory atom keyed by:

`[server identity, protocol era/version, method, normalized params, cache partition]`

- Cacheable verbs are the six operations named by the specification.
- Positive TTL means fresh; zero/negative/missing means do not use.
- `public` entries can be shared by server identity; `private` entries are additionally
  partitioned by `:cache-partition`, defaulting to the client object identity.
- The default store is one in-memory atom per client. Hosts may pass the same atom as
  `:response-cache-store` to several clients; only then can a `public` entry physically
  be reused across those clients. The key still namespaces every entry by server identity.
- Call options accept `:cache-mode :use | :refresh | :bypass`; `use` is the default.
- MRTR retries never read or write cache.
- Notification invalidation hooks remove matching list entries and resource reads. Before
  M-03 is connected to a concrete publisher, public helper functions make the rule
  testable.

The cache stores the raw result map. `list-all` caches each page independently and
follows the page's own `nextCursor`; if a cached page returns the same next cursor
repeatedly, the existing page cap stops it.

## Explicitly not in this design

- No distributed cache adapter in this revision; the store functions are small enough to
  replace later without a protocol concept.
- No stale-on-error policy.
- No public proxy cache.

## Acceptance

- Modern cacheable results always carry both hints; legacy results never do.
- Client avoids network I/O while fresh, respects refresh/bypass, and partitions private
  entries.
- Retries carrying MRTR fields are never cached.

