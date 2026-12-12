# Provider catalog — capability data

This directory holds the classpath provider catalog (`providers.json`) consumed by
`ProviderCatalogService` and served as `GET /api/v1/provider-catalog`
(`catalogRevision = v3`).

**`providers.json` is strict JSON.** It carries no comments and no `_comment`
fields; this README is the only annotation channel. Do not add schema fields just
to attach an explanation — the runtime schema is contract-tested.

## Tool capability semantics

- `supportedApiTypes[].capability.tools` is the **single** decision source for tool
  dispatch. Missing value ⇒ unsupported (runtime WARN with providerId/apiTypeId).
- Provider-level `supports.tools` is an any-route rollup; `supports.toolsPartial`
  is `any && !all` (mixed state) and is display-only.
- A Type declared unsupported must fail closed **before** provider dispatch:
  non-empty rendered `tools` ⇒ stable `LLM_TOOL_ROUTE_UNSUPPORTED`, zero provider
  HTTP, zero transport attempt, zero `tools/call`. Empty `tools` is unaffected.
- Mixed-state examples (pinned by `ProviderCatalogControllerTest#exposesV2RevisionAndPerApiTypeCapability`):
  - `openai`: `openai-chat-completions@1:true` + `openai-responses@1:false`
    ⇒ `supports.tools = true`, `supports.toolsPartial = true`.
  - `dashscope-qwen`: `openai-chat-completions@1:true` + `dashscope-multimodal-embedding@1:false`.
- `xiaomi` is all-true (`openai-responses@1:true` + `openai-chat-completions@1:true`)
  ⇒ `supports.toolsPartial = false`.

## Vision capability semantics

- `supportedApiTypes[].capability.vision` is the **single** decision source for image
  input on that route. Missing value ⇒ unsupported (runtime WARN).
- Provider-level `supports.vision` is a **declaration** (vendor docs), not a grant;
  `supports.visionPartial` is `any && !all` over verified per-pair values.
- A pair is `true` only with a real capture. Unverified pairs stay `false` and are
  labelled 「待证」 even when `supports.vision=true` for the provider — the loader
  emits a WARN in that case (`ProviderCatalogService#validate`).
- A route declared unsupported (or with no renderer in this build) must fail closed
  **before** dispatch: any image content part ⇒ stable `LLM_VISION_ROUTE_UNSUPPORTED`,
  zero provider HTTP, zero transport attempt. Renderers are enumerated in
  `packages/agent/src/xihe_agent/llm/api_sender.py` (`VISION_RENDERERS`; first batch:
  `openai-chat-completions`).

| provider / apiType | `capability.vision` | Basis |
|---|---|---|
| `dashscope-qwen` / `openai-chat-completions@1` | `true` | real provider capture with a data-URL PNG; product-path chat succeeded |
| `dashscope-qwen` / `dashscope-multimodal-embedding@1` | `false` | embedding route, never a chat image target |
| `openai` / `anthropic` / `google-gemini` / `zhipu` / `openrouter` / `xai` (chat pair each) | `false` | vendor declaration only; 「待证」 until a real capture |
| `xiaomi` (2 pairs) and the other 14 providers | `false` | provider `supports.vision=false` or no evidence |

## Maintenance contract

Whoever edits capability data owns it. Every change to `capability.tools`,
`supports.tools`, `supports.toolsPartial`, `capability.vision`, `supports.visionPartial`
or `catalogRevision` must state its basis in the change description: a real capture,
a vendor document, or an explicit provisional decision. A change without a basis is
not mergeable; vendor marketing or model names are never evidence.

Do not commit private capture paths or raw request/response dumps. Keep the public
catalog and this README free of provider secrets.

| provider / apiType | `capability.tools` | Basis |
|---|---|---|
| `xiaomi` / `openai-responses@1` | `true` | real provider capture: one `function` tool with `tool_choice=auto`, HTTP 200, `output` contains a `function_call` |
| `xiaomi` / `openai-chat-completions@1` | `true` | `packages/ui/e2e/real/real-tool-roundtrip.spec.ts` write_file round-trip over the OpenAI-compatible connection |
| single-apiType providers | inherited from provider-level `supports.tools` | provisional; no apiType-level evidence yet |
| `dashscope-qwen` / `dashscope-multimodal-embedding@1` | `false` | non-chat route by definition (`operation=embedding`); see `spec/protocol/provider-api-types.md` |
| `opencode-go` / `openai-chat-completions@1` | `false` | no vendor tool-use evidence; see the transport constraint below |

## OpenCode Go transport constraint

Go is an OpenAI-compatible **gateway**, but it refuses unrouted requests: `POST
https://opencode.ai/inference/go/openai/v1/chat/completions` answers `400
MissingSessionID` unless the caller sends `x-opencode-session`.

XH's request templates forbid client-supplied transport fields (`headers` is a
`RUNTIME_FIELD_CONFLICT`, `ApiRequestValidator.java:87-90`). The instance connection
seeded for Go is therefore a **credential-first placeholder**: it is created
`UNVERIFIED` with no key and the UI shows 「未配置」. Real chat through Go needs the
session header added by the transport layer; that is not implemented here.

## Review / flip triggers

Any of: vendor or model documentation claims tool support; a new apiType or version
is registered; tool-related provider-400 reports arrive; the quarterly review is due.

Before flipping an entry to `true`:

1. Separate "provider ignored tools" from "model chose not to call" with a controlled
   experiment.
2. Any real provider call is capped at **one**, requires written user approval, no
   retry, and must not be used to decide the experiment.
3. Flip as a **data-only** change plus an updated basis row in this README and a
   `catalogRevision` semantics review — never mixed with logic changes.

Model-level capability (one model of a Type lacking tools) is explicitly out of
scope: it falls back to provider 400 → `LLM_REQUEST_REJECTED`, tracked separately.
