# XH Provider API Types and Connection Identity

> Contract status: `proposed`; implementation status: `partial`; Profile: `protocol`.
> Canonical owner: CP Provider owner; active writer: none; checked 2026-10-13.
> Consumers: CP Provider/Models/Lease, Agent model catalog, UI ProviderHub, downstream.

## Registry

- Built-in API Types are keyed by immutable `apiTypeId + version`.
- Each Type carries `operation=chat|embedding` with method/path/request/response/stream metadata.
- Registry definitions are read-only, validated and immutable in memory.
- ProviderCatalog declares supported Type pairs and one default pair.
- A supported pair can override Provider-level Base URL/model discovery defaults.
- Defaults initialize configuration; they do not alone prove protocol compatibility or ban legitimate custom endpoints.
- Each ProviderConnection stores exactly one Type/version.
- Models inherit operation and Type; models do not override them.

## API Request Template Boundary

- A template may change only the **request body**: `bodySource` plus variable bindings (`${xh.*}`).
- The **response and streaming shapes are fixed by the registry Type** (`shape`) and MUST NOT be changeable through a template.
- A template that implies a different response or stream shape is invalid.
- An `apiTypeId` rename replaces the id outright: no alias, no compatibility branch.
- An id that is not in the registry has no shape; every caller MUST fail closed instead of inferring a family.

### Division of responsibility

- An `apiType` decides exactly three things: the **response shape**, the **streaming shape**, and the **auth scheme**.
- The auth scheme covers which header carries the credential and whether a version header is required.
- These are registry facts; a connection inherits them from its `apiTypeId + version` and cannot override them.
- A template decides exactly one thing: the **request body**.
- `bodySource` plus `${xh.*}` bindings may restructure, rename or drop request fields.
- A template MUST NOT imply a different response or streaming shape; the system MUST reject one that does.
- The type catalog is a **build-time asset** shipped with the release.
- Users customise by copying a catalogue type into a personal template (「复制为我的模板」).
- No instance-level or UI surface creates a new `apiType`.
- `requestShape` is displayed as registry text, never as an editable field or a schema the UI parses.

## Connection Identity

- Public writes support the USER and WORKSPACE owner scopes.
- The database identity is `(ownerType,ownerId,providerId,connectionKey)`; the concrete connection identity is its UUID.
- `connectionKey` is an immutable 1..64-character lowercase ASCII slug matching `[a-z0-9]+(?:-[a-z0-9]+)*`.
- Invalid or null writes return 400; duplicate scope/provider/key and rename return their stable 409 codes.
- Create requires a key. PATCH omission preserves it; the same value is accepted; explicit null does not clear it.
- Model identity is `connectionId + modelId`.
- The public Models envelope stays `{models,providers,configRevision}`, with maps keyed by connectionId.
- providerId is grouping metadata, not a unique key or selectable connection identity.
- Descriptors and controlled grants propagate connection key, revision, Type/version and operation.
- UI sends the real providerId and concrete connectionId separately when binding a model.

## Credential Boundary

- Credentials are encrypted at rest and write-only on ordinary Connection APIs.
- Presence/status may be returned, but no suffix or derived credential fragment is returned or written to new audits.
- `provider_connections.credential_id` is an owner-neutral reference into the credential domain; the connection row has no ciphertext.
- Provider lease/verify/export read the token only through the credential domain, gated by `credential_use` (owner match or explicit grant).
- They fail closed when the reference is missing or unusable.
- One-use internal leases may return a credential only to authorized Agent request memory.
- Opaque leases and decrypted grants are not logged or forwarded to the browser.
- The standalone credential manager (`spec/security/credential-management.md`) is the SSOT for connection keys; MCP OAuth remains separate.

## Phase Ownership

- CP owns Registry/Catalog/Connection persistence and multi-key CRUD/discovery; Type is assigned server-side.
- Generic Type selection, connection overlay and Session binding are extended; Chat templates/selectors/senders require `operation=chat`.
- The Embedding path adds the dedicated Embedding Type plus a per-request profile/lease/RAG storage consumer; ChatRun retrieval consumes that profile.
- No extension replaces the canonical Registry.
- Authentication/authorization belongs to Security; HTTP fields/errors stay in OpenAPI/inventory.

## Development Cutover and Evidence

- Conflicting development Provider/lease/pin data may be reset by an explicit scoped manifest after a recoverable backup.
- Unrelated data and production are not implicitly authorized reset targets.
- Existing Flyway history is never rewritten; fresh install and reset-upgrade must reach the same schema.
- Passing unit tests alone does not establish backup recovery, concurrent HTTP conflicts or complete browser acceptance.
- Implementation remains partial until template, Type mutation, Session binding, native wire and browser acceptance evidence close their gates.

## API Request Template and Chat Admission

- Templates are immutable published versions, scoped to instance, user or workspace, and bound to one Type/version.
- Drafts retain raw JSON source, including invalid source; publication requires Type validation.
- Effective template resolution order: Model override → Connection default → built-in Type template.
- Session creation and every model binding update resolve once and pin the selected version; metadata-only edits preserve the pin.
- The three pin fields are either all present or all NULL; NULL requires explicit rebind before Chat admission.
- Connection Type changes require:
  - impact inspection
  - explicit confirmation
  - a compatible default
  - revision CAS
- Only incompatible overrides are cleared.
- Session binding writes and lease redemption serialize against Connection updates.
- Admission locks and rereads the Session before resolving its Connection and published template.
- The Run snapshots exact template source, identity, Type, and Connection revision/key/scope.
- Missing pins, Type mismatch and non-chat operation fail closed.
- Template interpolation operates only on JSON string values; it rejects duplicate keys, malformed xh tokens and key variables, and preserves other namespaces literally.
- Model and tools are registered read-only slots; credentials come solely from ephemeral lease redemption.
- Conflicting literal runtime fields are rejected.
- A Run renders its authored base body once.
- Tool continuations copy that body and append only this Run's native assistant/tool/reasoning records at the end of messages/input.
- History includes only earlier Runs; authored field and message order is preserved.
- Successful one-use redemption acquires the ephemeral grant.
- An already acquired grant may complete its Run after a Connection update; subsequent redemption must pass the revision check.
- Credentials and rendered bodies are not persisted or logged.
- Chat uses the selected Type's direct sender/parser.
- There is no fallback provider or context-builder path, and a failed HTTP step is never automatically replayed.
- Summary and discovery retain their separate boundaries.
- Cross-Run native history uses the existing `assistant.responded.payload.message` with the optional atomic `apiTypeId/apiTypeVersion/nativeRecords` triple.
- Native records exclude admitted user input and replace the same Run's projected ai/tool history using existing correlation/sequence.
- Replay (full/incremental), restart and fork preserve the carrier; prune/compaction remove it atomically with replaced history.
- Different Type carriers fail closed.
- Tool argument/result bounds remain in force; signatures/encrypted reasoning remain exact.
- The serialized Type/nativeRecords carrier must fit the resolved `context-policy.pruneWindowChars`; oversize fails safely before publication.
- No new table, sequence, credential or rendered-body persistence.

## Dynamic retrieval slot

`xh.rag_context` is a read-only string. Only an unescaped token in the authored snapshot triggers retrieval; `$${xh.rag_context}` remains literal.

CP publication and Agent dispatch enforce the same placement rules:

| Chat Type | Allowed data positions |
|---|---|
| `openai-chat-completions` | `messages[i].content` strings for `user`, `assistant`, or `tool` roles |
| `anthropic-messages` | `messages[i].content[j].text` in text blocks, or string `.content` in tool-result blocks, for `user` or `assistant` messages |
| `openai-responses` | `input[i].content` strings |

Forbidden positions:

- object keys
- system/developer messages
- top-level `system`/`instructions`
- model and tools

Retrieval data never replaces authorized Agent instructions or the stable ContextEpoch. One Run obtains its own embedding grant.

Each provider step renders the data slot from the original template before adding the native continuation.

Empty successful retrieval renders `""`; unavailable or failed retrieval fails before Chat provider dispatch with a stable Run error.

## Tool capability per Type

- `supportedApiTypes[].capability.tools` in `provider-catalog/providers.json` is the single decision source for tool dispatch.
- A missing value means unsupported (runtime WARN).
- Provider-level `supports.tools` is an any-route rollup; `supports.toolsPartial` is `any && !all` (mixed state).
- Example: a mixed pair set (`true` + `false`) → `supports.tools=true`, `toolsPartial=true`.
- **Catalog revision `v2`:** the current `GET /api/v1/provider-catalog` `catalogRevision` is `v2`.
- `v2` adds `supportedApiTypes[].capability` (own schema `SupportedApiTypeEntry`; the shared `ApiTypePair` used by `defaultApiType` is unchanged) plus provider-level `supports.toolsPartial`.
- No `v1` field changes meaning.
- Consumers MUST treat an unknown revision as newer-but-opaque and MUST NOT infer capability from `supports.tools` alone.
- Normative gate behaviour lives in `spec/capability-gate.md`.
- A Type declared unsupported must fail closed **before** provider dispatch.
- Non-empty rendered `tools` rejects with the stable `LLM_TOOL_ROUTE_UNSUPPORTED` terminal code: zero provider HTTP, zero transport attempt, zero `tools/call`.
- An empty `tools` request is unaffected.
- **Maintenance contract:** whoever edits catalog capability data owns it.
- Every change to `capability.tools` / `supports.tools` / `supports.toolsPartial` / `catalogRevision` must ship with an evidence pointer.
- Register that pointer in `packages/control-plane/src/main/resources/provider-catalog/README.md`.
- The JSON stays strict JSON: never add comments or `_comment` fields.
- The catalog README holds the current pointers, one row per provider/pair with its evidence.
- **Body semantics:** the rendered request body stays text-only until the renderer post-transform (`spec/capability-gate.md` §2a).
- When CP dispatches `images[]` for the run and the Type is in the Agent's `VISION_RENDERERS`, only the current turn's last `user` message is rewritten into `text` + `image_url` parts.
- Every other message and field is forwarded unchanged.
- **Flip triggers:** one of the following occurs:
  - vendor or model claims tool support
  - a new Type or version is registered
  - tool-related provider-400 reports appear
  - the quarterly review is due
- Evidence must first distinguish "provider ignored tools" from "model chose not to call".
- Any real call is capped at one, requires written user approval, and is not retried; it is not used to decide whether the Type supports tools.
- Only then may the entry flip to `true`, as a data-only change with an updated evidence pointer and a `catalogRevision` semantics review.
- Never mix the flip with logic changes.
- Model-level capability stays a provider-400 → `LLM_REQUEST_REJECTED` fallback, separate from Type capability.

## 决策

### no-compatibility-layers

- `apiTypeId` 改名直接替换 id，不留别名与兼容分支。
- 边界：适用于 `apiTypeId` 与 `apiTypeId + version` 的读写面；未登记 id 一律 fail-closed，不推断协议族。
- 反例：为旧 id 保留别名或双活分支。

### type-owns-shape-template-owns-body

- `apiType` 只决定响应形状、流形状与认证方案；模板只决定请求体。
- 边界：连接从 `apiTypeId + version` 继承前三者且不可覆盖；Type 目录是随发布交付的构建期资产。
- 反例：模板改变响应/流形状，或 UI 把 `requestShape` 当可编辑 schema 解析。

