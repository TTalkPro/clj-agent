# MCP 2026 standard and custom headers

> Status: ✅ Implemented in M-05（2026-11-28）.
> Scope: protocol encoding, HTTP transport, server header validation.

## Problem

The module sends routing headers but does not implement `x-mcp-header` parameter
mirroring, Base64 sentinel encoding, invalid tool filtering, or custom-header server
validation.

## Design

### Header-safe values

`protocol/header-value` converts strings, integers, and booleans:

- booleans become lowercase `true` / `false`;
- integers become decimal strings;
- plain ASCII values are sent directly unless they have leading/trailing whitespace,
  a control character, a non-ASCII character, or match the Base64 sentinel;
- unsafe values become `=?base64?<UTF-8 Base64>?=`;
- nil means omit.

`protocol/decode-header-value` reverses only a strict sentinel. Invalid header values are
validation errors, not silently decoded values.

### Schema extraction

`protocol/header-params` walks only statically reachable `properties` paths. It rejects
annotations through `$ref`, composition, conditionals, arrays, or non-primitive/number
types, duplicate header names, empty names, and non-token names. A bad tool definition is
excluded rather than making the whole list fail.

### Client behavior

The HTTP transport accepts `:tool-schema` in send options. `client/call-tool` passes the
raw tool definition remembered from `tools/list`. On HTTP, the transport extracts the
annotated paths from arguments and appends `Mcp-Param-*` headers. stdio and function
transports ignore them. If a tool definition was unavailable, the client sends no custom
headers; a `-32020` retry should refresh `tools/list`.

### Server validation

`check-headers` gains custom-header checking:

- resolve the named tool's schema;
- for each annotated path with a non-nil body value, require a header;
- decode Base64 sentinel values;
- compare strings exactly, booleans exactly, and integers numerically;
- reject present headers with no corresponding annotation or body value;
- reject malformed sentinel or non-ASCII/control values.

The function still returns a JSON-RPC error response; the web layer remains responsible
for turning it into HTTP 400.

## Acceptance

- Plain, Base64, sentinel-collision, boolean, integer, and nested object cases are
  pinned.
- Invalid schemas are excluded from client list results with warnings.
- Loopback transport captures headers; server validation accepts matching and rejects
  missing/mismatched/undeclared headers.

