# Provider Platform Delta

Status: proposed implementation slice for task-1833.

This file records only deltas not yet projected into `spec/protocol/http/openapi.yaml`.
The existing Provider connection, credential lease and public API contracts remain authoritative
until the OpenAPI and UI types are regenerated in a separate contract batch.

## Endpoint Profile

- Every provider request resolves through `ProviderEndpointProfile` before transport.
- Resolution freezes the accepted DNS addresses; the transport must not resolve the host again.
- Redirects are not followed. A 3xx response is a terminal provider response, not a new request.
- Public endpoints require HTTPS and an explicit `cp.egress.allowed-hosts` entry.
- Catalog `defaultBaseUrl` values are data only; they do not bypass the explicit allowlist.
- Allowlist entries may be a host, `host:port`, origin, wildcard host, or wildcard host with port.
- A host-only rule permits any port. A `host:port` or origin rule matches that authority only.
- Loopback remains disabled by default. `cp.egress.allow-loopback=true` and a matching
  `host:port` allowlist entry are both required.
- Private and shared address space remains disabled by default.
- `cp.egress.allow-private=true` is required in addition to an allowlist entry for a private endpoint.
- Link-local, cloud metadata (`169.254.169.254`, `100.100.100.200`, `fd00:ec2::254`),
  loopback-on-public-DNS, multicast and unspecified addresses are never released by the private grant.
- Plain HTTP remains limited to explicitly enabled loopback development.

## Capability Profile

- A connection resolves to one named profile:
  `openai-chat-basic`, `openai-chat-tools`, `openai-responses-basic`,
  `openai-responses-tools`, `anthropic-messages-basic`,
  `anthropic-messages-tools`, `openai-embeddings`, `dashscope-embeddings` or `unsupported`.
- Catalog capability is the default decision source. Missing capability is false.
- A connection override must carry evidence. Enabling tools on a non-chat wire shape is rejected.
- Effective capability includes the connection override and is exposed on the connection view.
- Credential leases carry the effective tools/vision decision, so admission and transport use the same
  value as the UI projection.
- Provider names, including `magpie`, do not select capabilities in core code.

## Model Discovery

- `auto` probes the model catalogue first and falls back to the configured manual list when discovery
  is absent or invalid.
- `remote-models`, `curated` and `manual` retain their existing meanings.
- The model-list URL is consulted for `auto` and `remote-models`, never for `manual`.
- Verification uses the same discovery intent as model listing. A 401 or 403 remains an authentication
  failure and does not fall back to manual models.
- Discovered metadata preserves `id`, display name, context window, maximum output tokens, reasoning
  evidence and input modalities when the provider supplies them.
- No tool or vision capability is inferred from a model name or a provider brand. The existing
  `chat`/`image` display heuristic remains until the model-metadata contract batch.

## Transport Headers

- Connection-level transport headers are static and non-sensitive.
- `Authorization`, proxy authorization, cookies, API-key headers and hop-by-hop headers are reserved.
- Authorization is injected only by the CP credential and same-origin check.
- Header names and values reject control characters.
- The same header builder is used by verification, model discovery and CP-side provider dispatch.
  Dispatch merges connection headers before auth headers, so a connection can never overwrite auth.

## Persistence

- `provider_connections.model_discovery` remains the single source for discovery intent. V244 extends
  its check constraint with `auto`; the profile document does not duplicate the mode.
- V244 adds one `provider_connection_profiles` row per connection for the versioned endpoint,
  capability evidence/overrides and transport-header document.
- Existing rows receive an explicit `V244_LEGACY` marker. Create, update and verify derive and persist
  the current profile; an unknown document version, unknown field or invalid value is rejected.
- Local/private endpoint modes require a non-empty authority allowlist. The runtime policy still has
  to grant loopback/private access; a stored profile cannot widen operator policy.
- Ordinary workspace writers still go through the existing connection ownership check. A profile is
  not a second mutation route for INSTANCE-shared connections.
- The effective capability and non-sensitive transport headers are returned on the connection view;
  OpenAPI and generated UI types remain a separate contract batch.

## Model Catalog Cache

- Remote model discovery is cached per connection revision and a fingerprint of endpoint, discovery
  mode, manual list, user and workspace.
- The cache TTL is 60 seconds. An internal `refresh=true` call bypasses the cache; the public API and
  OpenAPI projection remain deferred.
- Manual fallback results are cached under the same key, so an absent `/models` endpoint does not
  produce a request storm.

## Verification Probe

- `manual` requires a non-empty manual model list and performs no network request.
- `remote-models` and `curated` use the model-list probe.
- `auto` uses the model-list probe and may fall back to a non-empty manual list on absence or invalid
  catalogue shape.
- `magpie` is a catalog data preset only (`auto` discovery, optional gateway key, default local URL
  documented as data). No core branch keys on the provider name.

## Deferred Contract Work

- Add OpenAPI schemas and Provider UI fields for the persisted profile document and refresh action.
- Add a chat probe when a model id is explicitly available but `/models` is absent.
- Verify against live Magpie, Ollama, LM Studio, vLLM, LocalAI and OpenRouter deployments.
