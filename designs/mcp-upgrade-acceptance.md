# MCP 2026 upgrade acceptance

> Status: ✅ Implemented in M-06（2026-11-28）.
> Scope: examples, module README, root task record, and final gates.

## Problem

The first MCP implementation documented its missing features as permanent omissions.
After M-01 through M-05, the README and examples would misrepresent the module.

## Design

1. Update `modules/clj-agent-mcp/README.md` around capabilities rather than history:
   MRTR, subscriptions seam, cache policy, header mirroring, and strict 2026 checks.
2. Keep one explicit compatibility section: modern is opt-in on the client; the server
   continues to accept legacy initialize.
3. Update the MCP HTTP example to call `check-headers` with the modern required headers
   and document HTTP 400 for `-32020`.
4. Keep the standalone live test optional, but update its assertions for required headers
   and modern cache hints.
5. Add a docs check entry only if the checker requires registering a changed README path;
   otherwise the existing module registration remains unchanged.
6. Run `clojure -M:test` for `clj-agent-mcp`, then the full `bb check` gate.

## Explicitly not in this design

- No new Tasks/Apps/Events extension implementation.
- No OAuth flow.
- No framework adapter inside `clj-agent-mcp`.

## Acceptance

- README examples resolve real public symbols and are covered by the docs checker.
- Full repository gates pass.

