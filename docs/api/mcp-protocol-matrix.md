# MCP Protocol Matrix

## Request path

| Operation | Public endpoint | Internal transport | Auth |
|---|---|---|---|
| `initialize` / `tools/list` / `tools/call` | `/api/v1/mcp` | `/internal/v1/runtime/workspaces/{workspaceId}/mcp` | User Bearer |
| Server stream (`GET`) | `/api/v1/mcp` | Not forwarded | User Bearer |
| Disconnect (`DELETE`) | `/api/v1/mcp` | Not forwarded | User Bearer |
| Remote MCP call | Not browser-visible | `/internal/v1/runtime/remote-mcp/{workspaceId}/{serverId}/call` | Service Bearer |
| OAuth token broker | Not part of the MCP logical API | `/internal/v1/oauth/token` | Service Bearer |

## Wire rules

- JSON-RPC fields pass through unchanged.
- `Mcp-Session-Id` is rejected with `403 MCP_SESSION_INVALID`; the logical MCP face is stateless.
- `GET /api/v1/mcp` returns `405 MCP_STREAM_NOT_SUPPORTED`.
- `DELETE /api/v1/mcp` returns `405 MCP_SESSION_NOT_SUPPORTED`.
- The remote call keeps the MCP JSON-RPC envelope.
- The OAuth broker keeps standard snake_case fields.
- MCP protocol names, JSON-RPC keys, `Last-Event-ID`, and OAuth wire fields are protocol-owned and are
  not camel-cased.

## Background process tools

| Tool | Backing operation | Result |
|---|---|---|
| `start_background_process` | Detached container exec plus job state under `/tmp/xihe-jobs/<jobId>/` | Opaque `jobId`; `{meta,pid,stdout,stderr,exit}` capped at 1 MiB, TTL 15 min |
| `list_background_process` / `get_background_process` | Oneshot exec reads job state | `404 job not found` after a container rebuild orphans the job |
| `cancel_background_process` | Oneshot exec `kill -- -PGID`, then `meta=cancelled` | `cancelled`; TTL cleanup runs as a periodic oneshot exec |
| `read_command_output` | Reads the retained output bundle under `/tmp/xihe-jobs/<artifact_id>/` | Paged `available/data/offset/nextOffset/sizeBytes/truncated`, or `available:false` plus a reason |

`read_command_output` defaults to `stream=stdout`, accepts `stream=stderr`, rejects unknown or
cross-workspace ids, and never returns an unbounded body.
