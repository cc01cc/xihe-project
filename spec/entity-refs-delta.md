# Tool Result entityRefs Contract Delta

Status: backend contract slice for task-1806.

This file is the delta for the existing tool-result observation contract.
It does not modify `spec/protocol/http/openapi.yaml` or generated UI types.

## Wire Shape

```json
{
  "entityRefs": [
    {
      "kind": "task",
      "id": "22222222-2222-2222-2222-222222222222",
      "workspaceId": "11111111-1111-1111-1111-111111111111",
      "label": "Fix login"
    }
  ]
}
```

| Field | Required | Rule |
| --- | --- | --- |
| `kind` | yes | one of `task`, `decision`, `calendar`, `session`, `run` |
| `id` | yes | opaque stable entity id, not a URL or path |
| `workspaceId` | no | workspace needed for a task/decision route |
| `label` | no | display hint only; never authorization or routing truth |

The array is bounded to 20 entries and de-duplicated by `(kind, id, workspaceId)`.
Unknown kinds are omitted, leaving the original tool text as the fallback.
An absent or malformed optional field does not fail the tool result.

## Safety Rules

- `id` and `workspaceId` use `[A-Za-z0-9][A-Za-z0-9._-]{0,127}`.
- Absolute paths, relative paths, URLs, schemes, control characters and empty ids are rejected.
- `label` is bounded to 200 characters and drops path, URL and credential-shaped values.
- `entityRefs` never carries arguments, previews, credentials, routes, endpoints or mutable URLs.
- `entityRefs` is navigation metadata, not an authorization oracle.
- The existing `refs` field is untouched.
- Numeric `refs` (for example a browser snapshot count) stays numeric.

## Producer Rules

CP-owned result shapes that are currently understood:

- team task: flat `TeamTaskView` or `{ "tasks": [...] }` with `taskId` and `subject`;
  the flat view also yields its `teamRootSessionId` when present;
- spawn: `sessionId`, `runId` and `workspaceId`;
- decision: decision view with `id`, `workspaceId` and `title`;
- calendar: event view with `id`/`calendarEventId`/`eventId`, `workspaceId` and `title`;
- explicit `entityRefs` supplied by a future CP-owned tool.

The CP reference normalizer is
`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/tool/ToolResultEntityRefs.java`.
It returns a copy with `entityRefs` appended and never mutates or rewrites the source map.

Agent normalization happens before the bounded presentation projection:

- JSON-object tool text is enriched with `entityRefs` at the front;
- the durable `tool.result` event carries top-level `entityRefs`;
- the public `tool_result` SSE frame carries top-level `entityRefs`;
- `ToolMessage.additional_kwargs` carries refs for checkpoint-safe results.

JSON enrichment keeps the field inside the bounded preview so a refreshed client can still
recover it from the stored result text while CP persistence catches up.

## CP Persistence

The backend persistence path is wired end to end:

- `McpProxyDispatch` adds normalized `entityRefs` to CP-owned `spawn_agent` and `team_task_*`
  `structuredContent`;
- `ContextEventPayloadSafety.sanitizeToolResult` re-normalizes the explicit top-level array before
  durable `tool.result` storage and drops refs from credential, scratchpad and skill result paths;
- `ToolCallSnapshotService` copies the safe array into each bounded `Message.toolCalls` card;
- `MessageReadService.putToolCalls` re-validates the array before returning the public DTO;
- `Message.toolCalls` remains a JSON text projection, so no table migration is needed for this
  additive field.

Numeric result fields such as `refs` remain inside the bounded `result` text. The live SSE frame,
durable `tool.result`, and refreshed message `toolCalls` therefore carry the same normalized shape.

## OpenAPI Delta

Do not edit `openapi.yaml` in the backend slice.

Contract owner delta:

- add `ToolEntityRef` with required `kind` and `id`;
- add optional `entityRefs` to `SessionMessage.toolCalls.items`;
- add `maxItems: 20` and `additionalProperties: false` for `ToolEntityRef`;
- regenerate UI types from the edited YAML.

No generic `/entities/{id}` route is implied. The client derives routes from `kind` + ids.

## UI Delta

The UI owner should:

- add `entityRefs?: WireToolEntityRef[]` to `ToolCall` and map it from `tool_result`;
- render only known kinds through `EntityLink` / `EntityPeekTrigger`;
- keep a real `href` on each link so right-click/new-tab works;
- show the plain label when a kind is unknown or routing data is incomplete;
- require `workspaceId` for task and decision links;
- link sessions directly;
- link a run only when the current card has a parent-session context;
- if top-level refs are absent after refresh, use the JSON `toolCall.result` fallback;
- never construct an internal API path or open a URL from `entityRefs`.

Recommended display order is `task`, `decision`, `calendar`, `session`, `run`, preserving
producer order within each kind. Snapshots should show the entity preview, not an iframe or
external page.
