# Harness History Import API Delta

Status: proposed backend contract slice for task-1819.

This file records the public route delta that is implemented by CP but has not yet been
projected into `spec/protocol/http/openapi.yaml` or generated UI types.

## Endpoint

`POST /api/v1/harness/imports`

The route uses the request's authenticated principal and workspace context. The client
cannot choose another owner or workspace.

Query parameters:

| Name | Required | Rule |
| --- | --- | --- |
| `sourceKind` | no | Adapter id. Required only when more than one adapter is configured. |
| `dryRun` | no | `false` by default. `true` lists and previews without writing any row. |

The endpoint requires `action:WRITE_WORKSPACE_CONTENT` in the current workspace.

## Response

`200 application/json` returns `ImportReport`:

```json
{
  "dryRun": false,
  "sourceKind": "codex",
  "listed": 1,
  "imported": 1,
  "skipped": 0,
  "failed": 0,
  "eventCount": 12,
  "chunkCount": 18,
  "attachmentCount": 2,
  "issues": [
    {
      "sourceSessionId": "source-session-1",
      "sourceEventId": "event-7",
      "code": "EVENT_CONTENT_LIMIT",
      "detail": "content exceeds 2000000"
    }
  ],
  "outcomes": [
    {
      "sourceSessionId": "source-session-1",
      "status": "IMPORTED",
      "eventCount": 12,
      "chunkCount": 18,
      "attachmentCount": 2,
      "errorCode": null,
      "errorDetail": null
    }
  ]
}
```

`SessionOutcome.status` is one of `IMPORTED`, `WOULD_IMPORT`, `SKIPPED`,
`WOULD_SKIP`, or `FAILED`.

`ImportIssue.code` values currently include `SOURCE_LIST_FAILED`,
`SESSION_SCAN_LIMIT`, `SESSION_IMPORT_FAILED`, `EVENT_INVALID`,
`EVENT_CONTENT_LIMIT`, `EVENT_SCAN_LIMIT`, `ATTACHMENT_INVALID`,
`ATTACHMENT_SCAN_LIMIT`, `ATTACHMENT_FILE_REJECTED`, and
`ATTACHMENT_FILE_IGNORED`. Issue entries never contain message body,
attachment bytes, credentials, or absolute source paths.

Adapter availability is explicit:

- `codex` and `pi` are available when their configured local roots contain
  the expected `sessions/` directory;
- requested known but unavailable kinds return `404 HARNESS_SOURCE_UNAVAILABLE`
  with the registry reason in the Problem Details message;
- no available adapter returns `501 HARNESS_ADAPTER_UNAVAILABLE`.

Errors use the existing Problem Details shape:

| Status | Code | Meaning |
| --- | --- | --- |
| 400 | `WORKSPACE_CONTEXT_REQUIRED`, `INVALID_WORKSPACE_ID` | Missing or malformed request workspace |
| 403 | `FORBIDDEN` | Caller lacks the workspace write atom |
| 404 | `HARNESS_SOURCE_UNAVAILABLE` | Requested adapter is not configured |
| 501 | `HARNESS_ADAPTER_UNAVAILABLE` | No harness adapter is installed |

## Deferred

- OpenAPI projection and generated TypeScript types.
- A background import job/status endpoint; this slice returns the synchronous report.
- History browse, search/read tool faces, OCR, semantic retrieval, sharing, and GC.
