# Harness History Import API Delta

Status: proposed backend contract slice for task-1819/task-1839.
Scope: minimal generic slice only; the versioned-domain target is defined in
`spec/files/harness-history-import.md` and is not implemented here.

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
`ATTACHMENT_FILE_IGNORED`, `ATTACHMENT_QUOTA_EXCEEDED`,
`EVENT_BLOB_UNAVAILABLE`, `EVENT_BLOB_QUOTA_EXCEEDED`, `EVENT_BLOB_FAILED`,
`EVENT_BLOB_DISCARD_FAILED`, and `ATTACHMENT_QUOTA_CHECK_FAILED`.
Issue entries never contain message body,
attachment bytes, credentials, or absolute source paths.

Adapter availability is explicit:

- `codex`, `pi`, `kilo`, `mimo`, `opencode`, and `dsh` become available only
  when their configured local roots/databases contain the expected storage;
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
- A durable import job/status endpoint. The current route is MVC async: the request
  thread validates the caller, and the scan runs on a bounded virtual-thread worker
  with a 60s budget. Cross-process recovery is still deferred.
- History browse, search/read tool faces, OCR, semantic retrieval, sharing, and GC.

## Versioned domain delta (planned, not implemented)

The current `ImportReport` is source-agnostic and does not expose format or
projection versions. The target contract adds these fields in the same response:

| Field | Level | Meaning |
| --- | --- | --- |
| `harnessKind` | report | Source product, for example `dsh` |
| `formatFamily` | report/session | Source storage family, for example `dsh.session` |
| `formatVersion` | report/session | Detected source major/minor, for example `v4` |
| `detectionConfidence` | report/session | `high`, `low`, or `unverified` |
| `adapterVersion` | report/session | Parser/adapter build identity |
| `normalizedSchemaVersion` | report/session | Projection table family version |
| `completeness` | session | `full`, `partial`, or `metadata_only` |

Planned routes, not present in the minimal slice:

- `GET /api/v1/harness/sources` returns registered sources and detected versions.
- `GET /api/v1/harness/sources/{sourceId}/sessions` returns session-level
  completeness, detected version, and raw snapshot availability.
- `POST /api/v1/harness/sessions/{sessionId}/replay` rebuilds projections from
  the stored raw snapshot without reading the user source directory.

Planned failure codes:

| Status | Code | Meaning |
| --- | --- | --- |
| 422 | `HARNESS_FORMAT_UNSUPPORTED` | Detected major version has no registered domain |
| 422 | `HARNESS_FORMAT_UNVERIFIED` | Detection confidence is too low to import |
| 409 | `HARNESS_RAW_MISSING` | Replay requested but no raw snapshot is available |
| 409 | `HARNESS_REPLAY_MISMATCH` | Replay output differs from the recorded projection |

`HARNESS_FORMAT_UNSUPPORTED` and `HARNESS_FORMAT_UNVERIFIED` MUST be fail-closed:
the importer records detection evidence but writes no projection rows.
