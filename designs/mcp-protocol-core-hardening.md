# MCP 2026 core hardening

> Status: ✅ Implemented in `tasks/M-01.md`.
> Scope: `modules/clj-agent-mcp`. Spec: MCP `2026-07-28` core, SEP-2575 / SEP-2567 / SEP-2596.

## Problem

The existing module already speaks the 2026 envelope, but several core invariants are
still permissive:

- a modern request without a protocol version is reported as `-32022` instead of a
  malformed envelope;
- `ping` is dispatched on modern connections even though it was removed;
- required HTTP headers are only checked when present, not when missing;
- capabilities have no first-class extension map, so optional capabilities cannot be
  advertised consistently;
- error responses cannot carry the per-result server identity required by the modern
  result contract.

## Design

1. Modern envelope validation runs in one order: `clientCapabilities` must be a map,
   `protocolVersion` must be a non-empty string, then the version must be supported.
   Malformed metadata is `-32602`; an otherwise valid envelope with an unknown version
   is `-32022` and includes `supported`.
2. `ping` is a legacy-only dispatch branch. Modern inbound `ping` returns
   `-32601`; a modern client sending `ping` throws locally before transport I/O.
3. `check-headers` distinguishes mismatch from absence:
   - modern **requests** require `MCP-Protocol-Version`, `Mcp-Method`, and `Mcp-Name`
     when the method maps to a routing name;
   - notifications are exempt from the presence rule because this protocol revision
     defines no client-to-server notification POST binding;
   - any present header must match the envelope exactly.
4. Server options gain `:extensions`, a map from extension id to settings. The same map
   appears under `capabilities.extensions` in discovery and legacy initialize. Empty
   settings are advertised as `{}`. Extension settings are declarations only; this task
   does not add runtime execution hooks.
5. Modern error envelopes stay JSON-RPC errors. Modern successful responses always have
   `resultType` and `_meta.io.modelcontextprotocol/serverInfo`; handlers may override the
   server identity `_meta`, but not `resultType`.

## Explicitly not in this design

- No OAuth, DPoP, Workload Identity Federation, or enterprise authorization extension.
- No Tasks, Skills, Apps, Events, or Server Cards runtime.
- No new public error taxonomy beyond `mcp-error?` and the existing JSON-RPC code.

## Acceptance

- Unit tests pin malformed version, modern ping, strict headers, extension
  advertisement, and server identity.
- Modern client/server round trips remain green; legacy initialize remains unchanged.

