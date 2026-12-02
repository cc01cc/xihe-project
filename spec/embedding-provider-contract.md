# XH Embedding Provider Contract

> Contract status: `proposed`; implementation status: `partial`; Profile: `protocol`.
> Canonical owner: CP Provider owner; active writer: task-1728/1729; checked 2026-12-01.
> Consumers: CP RAG data plane, CP embedding dispatch, UI KnowledgeBase/EmbeddingSettings, downstream PLAN-0416.

This file freezes embedding profile resolution and the CP-owned RAG data plane. Wire truth stays in
`spec/protocol/http/openapi.yaml` / `docs/api/inventory.md`; this file records the contract shape and its invariants.

## API Type and Connection

- One API Type pair carries `operation=embedding`: `dashscope-multimodal-embedding@1`, pinned to host `dashscope.aliyuncs.com` by the type contract (CP rejects a custom host for this type) and `modelDiscovery=manual`.
- The model identity is fixed for V1: `tongyi-embedding-vision-flash-2026-03-06`, dimension `768`. CP serves this contract; clients must not re-declare it.
- Connection identity, ownership and credential rules follow `provider-api-types.md` (one immutable `connectionKey` per owner/provider; credentials encrypted, write-only, never in the profile).

## Profile Resolution

- Layer value: the `embedding` config domain stores the whole-unit profile `{"profile":"<json {providerId, connectionKey, model}>"}`; fields never merge across layers and a partial profile is rejected (400). Absent or empty PUT clears the layer so resolution inherits.
- Resolution order: `workspace` → `user` → `instance` (each whole-unit); the resolved connection must be READY, enabled and embedding-typed, visible to the caller.
- `GET /api/v1/config/embedding/effective` is a read-only view: `{contract{modelId, dimension}, profile, profileScope, resolved, code?}`. A missing profile or a conflicting connection returns `resolved:null` with a stable `code` instead of failing. A client-supplied `workspaceId` must pass the caller's membership check.
- `POST /api/v1/config/embedding/test` takes an empty body, resolves the authenticated caller's profile, issues a CP-internal one-use lease and probes through `LlmDispatcher`; the response is sanitized (`status/model/dimension/requestId`; no credential or vector).

## Public RAG Routes (CP)

CP derives owner and profile from the authenticated context; clients never send profile or credential.

| Route | Method | Request | Notes |
|---|---|---|---|
| `/api/v1/rag/stats` | `GET` | none | Partition-scoped counts; returns `{totalDocuments, documents (bounded)}` |
| `/api/v1/rag/ingest` | `POST` | multipart `file`, optional `chunkSize`/`chunkOverlap` | Single-transaction ingest into the caller's partition |
| `/api/v1/rag/search` | `POST` | JSON `{query, topK?, minScore?}` | Partition-scoped retrieval; negative lookups never cross scopes |
| `/api/v1/rag/documents/{docId}` | `DELETE` | none | Partition-scoped delete; an unknown or foreign docId returns `404 RAG_DOCUMENT_NOT_FOUND` |

CP resolves the profile and owns every `document_chunks` operation. Missing/ambiguous profile returns
`409 EMBEDDING_PROFILE_REQUIRED` (or the stable conflict code); embedding-provider failures map to sanitized `502`
problems with the request id. A missing workspace context is `409 WORKSPACE_CONTEXT_REQUIRED`, and a
foreign or unknown document delete is `404 RAG_DOCUMENT_NOT_FOUND`.

## CP-owned Embedding Dispatch

CP resolves the profile, issues a CP-internal one-use lease, builds the pinned provider request and
dispatches it through `LlmDispatcher`. The provider key and lease remain inside CP; the Agent is not
called for embedding or model discovery.

The Agent exposes no embedding or model-discovery route. It does not receive `XIHE_PG_DSN`,
does not connect to PostgreSQL, and does not create, read or query `document_chunks`.

For Chat, CP performs retrieval before dispatch and sends the already-rendered `rag_context`
string in the Agent request. The Agent only consumes that value; it has no embedding profile,
credential lease, vector query or provider call.

## Partitioning

- Every stored row is keyed by the full identity tuple `(workspaceId, connectionOwnerType, connectionOwnerId, providerConnectionId, apiTypeId, apiTypeVersion, modelId, dimension)`; the fresh store is fixed at 768 dimensions.
- Retrieval pushes the tuple filter to PostgreSQL (WHERE before ORDER BY/LIMIT); an owner or connection outside the resolved tuple is never visible, and legacy rows without a complete tuple are not adopted by any scope.
- Re-ingest under a changed profile/connection writes a new partition; the previous partition stays addressable only for its own tuple.
- `document_chunks` enables and forces row-level security. Every CP transaction sets
  `app.workspace_id` before its first RAG statement; a missing setting exposes no rows and rejects writes.

## Credential Boundary

- Leases carry hashed tokens plus the bound user/workspace/connection/provider/model/revision; redemption re-validates that binding inside CP and returns the decrypted credential only to the CP dispatcher.
- No credential, credential fragment, vector payload or provider payload appears in responses, logs or durable records.
