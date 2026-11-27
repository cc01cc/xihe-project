# Provider catalog — capability data & evidence pointers

This directory holds the classpath provider catalog (`providers.json`) consumed by
`ProviderCatalogService` and served as `GET /api/v1/provider-catalog`
(`catalogRevision = v3`).

**`providers.json` is strict JSON.** It carries no comments and no `_comment`
fields; this README is the only annotation channel. Do not add schema fields just
to attach an explanation — the runtime schema is contract-tested.

## Tool capability semantics (PLAN-0591)

- `supportedApiTypes[].capability.tools` is the **single** decision source for tool
  dispatch. Missing value ⇒ unsupported (runtime WARN with providerId/apiTypeId).
- Provider-level `supports.tools` is an any-route rollup; `supports.toolsPartial`
  is `any && !all` (mixed state) and is display-only.
- A Type declared unsupported must fail closed **before** provider dispatch:
  non-empty rendered `tools` ⇒ stable `LLM_TOOL_ROUTE_UNSUPPORTED`, zero provider
  HTTP, zero transport attempt, zero `tools/call`. Empty `tools` is unaffected.
- Mixed-state example (pinned by `ProviderCatalogControllerTest#exposesV2RevisionAndPerApiTypeCapability`):
  `openai` = `openai-chat-completions@1:true` + `openai-responses@1:false`
  ⇒ `supports.tools = true`, `supports.toolsPartial = true`.
  `dashscope-qwen` is the second mixed case (`openai-chat-completions@1:true` + `dashscope-multimodal-embedding@1:false`).
- `xiaomi` **was** the mixed example until 2026-11-27. It is now all-true
  (`openai-responses@1:true` + `openai-chat-completions@1:true`) ⇒ `supports.toolsPartial = false`;
  the flip carries a real-capture evidence pointer in the table below.

## Vision capability semantics (PLAN-0605)

- `supportedApiTypes[].capability.vision` is the **single** decision source for image
  input on that route. Missing value ⇒ unsupported (runtime WARN).
- Provider-level `supports.vision` is a **declaration** (vendor docs), not a grant;
  `supports.visionPartial` is `any && !all` over verified per-pair values.
- A pair is `true` only with an evidence pointer. Unverified pairs stay `false` and
  are labelled 「待证」 even when `supports.vision=true` for the provider — the loader
  emits a WARN in that case (`ProviderCatalogService#validate`).
- A route declared unsupported (or with no renderer in this build) must fail closed
  **before** dispatch: any image content part ⇒ stable `LLM_VISION_ROUTE_UNSUPPORTED`,
  zero provider HTTP, zero transport attempt. Renderers are enumerated in
  `packages/agent/src/xihe_agent/llm/api_sender.py` (`VISION_RENDERERS`; first batch:
  `openai-chat-completions`).

| provider / apiType | `capability.vision` | Evidence pointer | Evidence state |
|---|---|---|---|
| `dashscope-qwen` / `openai-chat-completions@1` | `true` | PLAN-0591 `evidence/m4-real-lane.md` §3b: `qwen3.8-omni-flash` direct `/chat/completions` with a data-URL PNG returned 200 + an image description; product-path chat `succeeded` (53-char assistant text) | verified 2026-10-31 |
| `dashscope-qwen` / `dashscope-multimodal-embedding@1` | `false` | embedding route (`operation=embedding`), never a chat image target | confirmed by design |
| `openai` / `anthropic` / `google-gemini` / `zhipu` / `openrouter` / `xai` (chat pair each) | `false` | none — `supports.vision=true` is vendor declaration only | 「待证」; flip requires a real capture per the review triggers below |
| `xiaomi` (2 pairs) 及其余 14 providers | `false` | provider `supports.vision=false` / no evidence | confirmed unsupported |

## Maintenance contract (PLAN-0591 T4.3 decision C)

Whoever edits capability data owns it. Every change to `capability.tools`,
`supports.tools`, `supports.toolsPartial`, `capability.vision`, `supports.visionPartial` or `catalogRevision` must come with an
evidence pointer recorded in the table below; a change without one is not
mergeable, and vendor marketing or model names are never evidence.

| provider / apiType | `capability.tools` | Evidence pointer | Evidence state |
|---|---|---|---|
| `xiaomi` / `openai-responses@1` | `true` | `internal/A03-xihe/evidence/2026-11-26-responses-tools-evidence/` (task-1204): `POST https://api.xiaomimimo.com/v1/responses`, `model=mimo-v2.6-flash`, one `function` tool `get_weather` + `tool_choice=auto` ⇒ HTTP 200 in 1963 ms, `output` = `[reasoning, function_call]`, `function_call.name=get_weather`, `arguments={"city": "杭州"}`, `usage={input:113, output:37, total:150}`; request/response originals (key never present) in `request.json` / `response-redacted.json` | verified 2026-11-27 (real capture via `XIHE_XIAOMI_API_KEY`); supersedes the earlier `false` state, whose zero-egress evidence remains valid for the pre-fix contract |
| `xiaomi` / `openai-chat-completions@1` | `true` | PLAN-0372 D5-B frozen evidence: `packages/ui/e2e/real/real-tool-roundtrip.spec.ts` (write_file round-trip over the OpenAI-compatible MiMo connection) | confirmed (0372, 2026-09-19) |
| single-apiType providers | inherited from provider-level `supports.tools` | `plans/PLAN-0591-XH-provider-tool-capability/evidence/m0-capability-matrix.md` (per-provider initial values) | provisional (`待定`) — no apiType-level evidence yet |
| `dashscope-qwen` / `dashscope-multimodal-embedding@1` | `false` | non-chat route by definition (`operation=embedding`); see `spec/protocol/provider-api-types.md` | confirmed |
| `opencode-go` / `openai-chat-completions@1` | `false` | No vendor tool-use evidence. `internal/A03-xihe/evidence/2026-11-24-firstrun-llm-defaults/README.md` §2.2: official base URLs are `https://opencode.ai/inference/go` + `/openai/v1/chat/completions` (docs, 2026-11-24); `POST …/openai/v1/chat/completions` without a key returns 400 `MissingSessionID`, i.e. Go **requires** the `x-opencode-session` header (§2.2) | provisional (`待定`) |

## OpenCode Go transport constraint (task-944, 2026-11-24)

Go is an OpenAI-compatible **gateway**, but it refuses unrouted requests: `POST
https://opencode.ai/inference/go/openai/v1/chat/completions` answers `400
MissingSessionID` unless the caller sends `x-opencode-session`. XH's request
templates forbid client-supplied transport fields (`headers` is a
`RUNTIME_FIELD_CONFLICT`, `ApiRequestValidator.java:87-90`), so the instance
connection seeded for Go is a **credential-first placeholder**: it is created
`UNVERIFIED` with no key and the UI shows 「未配置」. Real chat through Go needs
the session header added by the transport layer — tracked as a blocker in the
task-944 receipt, not implemented here.

## Review / flip triggers

Any of: vendor or model documentation claims tool support; a new apiType or
version is registered; tool-related provider-400 reports arrive; the quarterly
review is due.

Before flipping an entry to `true`:

1. Run the E2/E3 experiments from `plans/PLAN-0591-XH-provider-tool-capability/evidence/m0-hypotheses.md`
   so "provider ignored tools" is separated from "model chose not to call".
2. Any real provider call is capped at **one**, requires written user approval, no
   retry, and must not be used to decide H1/H2.
3. Flip as a **data-only** change plus an updated pointer row in this README and a
   `catalogRevision` semantics review — never mixed with logic changes.

Model-level capability (one model of a Type lacking tools) is explicitly out of
scope: it falls back to provider 400 → `LLM_REQUEST_REJECTED`, tracked separately.

