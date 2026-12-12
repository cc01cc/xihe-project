# Harness History Import HTTP API

The route is defined in `spec/protocol/http/src/paths/harness.yaml` and
`spec/protocol/http/src/schemas/harness.yaml`.
This page records the route, report shape, issue codes, and runtime boundary.

## Endpoint

`POST /api/v1/harness/imports`

The route uses the request's authenticated principal and workspace context. The client
cannot choose another owner or workspace.

Query parameters:

| Name | Required | Rule |
| --- | --- | --- |
| `sourceKind` | no | Adapter id. Required when more than one adapter is configured; missing value returns `400 HARNESS_SOURCE_KIND_REQUIRED`. |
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
`WOULD_SKIP`, `METADATA_ONLY`, or `FAILED`.

Current `ImportIssue.code` values:

- Source: `SOURCE_LIST_FAILED`.
- Session: `SESSION_SCAN_LIMIT`, `SESSION_IMPORT_FAILED`, `IMPORT_TIME_BUDGET_EXCEEDED`, `HARNESS_FORMAT_UNSUPPORTED`.
- Event: `EVENT_INVALID`, `EVENT_CONTENT_LIMIT`, `EVENT_SCAN_LIMIT`, `EVENT_BLOB_UNAVAILABLE`, `EVENT_BLOB_QUOTA_EXCEEDED`, `EVENT_BLOB_FAILED`, `EVENT_BLOB_DISCARD_FAILED`.
- Attachment: `ATTACHMENT_INVALID`, `ATTACHMENT_SCAN_LIMIT`, `ATTACHMENT_FILE_REJECTED`, `ATTACHMENT_FILE_IGNORED`.
- Attachment materialization: `ATTACHMENT_CONTENT_UNAVAILABLE`, `ATTACHMENT_TOO_LARGE`, `ATTACHMENT_QUOTA_EXCEEDED`, `ATTACHMENT_QUOTA_CHECK_FAILED`, `ATTACHMENT_MATERIALIZE_FAILED`.

Issue entries never contain message body, attachment bytes, credentials, or absolute source paths.

Adapter availability is explicit:

- `codex`, `pi`, `kilo`, `mimo`, `opencode`, and `dsh` become available only
  when their configured local roots/databases contain the expected storage;
- requested known but unavailable kinds return `404 HARNESS_SOURCE_UNAVAILABLE`
  with the registry reason in the Problem Details message;
- no available adapter returns `501 HARNESS_ADAPTER_UNAVAILABLE`.

Errors use the existing Problem Details shape:

| Status | Code | Meaning |
| --- | --- | --- |
| 400 | `WORKSPACE_CONTEXT_REQUIRED`, `INVALID_WORKSPACE_ID`, `HARNESS_SOURCE_KIND_REQUIRED` | Missing or malformed request workspace, or missing `sourceKind` with multiple adapters |
| 401 | `AUTHORIZATION_REQUIRED` | No authenticated principal |
| 403 | `FORBIDDEN` | Caller lacks the workspace write atom |
| 404 | `HARNESS_SOURCE_UNAVAILABLE` | Requested adapter is not configured |
| 501 | `HARNESS_ADAPTER_UNAVAILABLE` | No harness adapter is installed |
| 503 | `HARNESS_IMPORT_BUSY` | Import executor is saturated |

## Runtime boundary

- The route is MVC async: the request thread validates the caller; the scan runs on a bounded virtual-thread executor with at most 2 concurrent runs and a 60s budget.
- Saturation returns `503 HARNESS_IMPORT_BUSY`.
- The route returns the completed report; it has no durable job/status endpoint and no cross-process recovery.
- Format detection, history browse/search/read, and replay are exposed by
  `/api/v1/harness/history*` and `POST /api/v1/harness/sessions/{sourceSessionId}/replay`;
  see `spec/files/harness-history-import.md`.
