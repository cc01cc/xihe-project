# Provider audit 配置

> 契约状态：`active`；实现状态：`partial`；Profile：`configuration`。
> Owner：CP ConfigService（声明、解析、审计）；Agent provider audit consumer（tier 消费）。
> 消费者：CP config、ChatRun provider request audit、Agent LLM transport、UI settings。
> 来源：task-103、task-1821；更新：2026-12-04。

## 配置声明

| key | type | default | allowed | layers | lockable | explicit-only |
|---|---|---|---|---|---|---|
| `agent-config.providerAudit` | `enum` | `full` | `full`, `metadata`, `off` | `instance`, `user`, `workspace-default`, `workspace` | yes | no |

- `full` preserves the existing audit depth: provider wire bodies may be retained by the audit store.
- `metadata` keeps hashes, byte counts, timing and other metadata, but no bodies.
- `off` suppresses body-shaped capture; absence of a body remains distinct from an empty body.
- Invalid writes MUST be rejected. A runtime value that cannot be normalized MUST NOT silently select a lower tier.

## 解析与冻结

- CP resolves the database chain `workspace > workspace-default > user > instance > declared default`.
- A Session freezes the resolved value in `sessions.config_snapshot`; a Run copies that Session document into `chat_runs.config_snapshot`.
- Agent resolves `agent-config.providerAudit` from the CP effective view for the Run identity and applies it to future provider dispatches.
- The Session snapshot and Agent effective view are two projections of the same declared value. They MUST agree in tests, but neither creates a second declaration source.

## 安全边界

- The configuration value is only the tier token. It MUST NOT contain provider prompts, responses, headers, credentials or body excerpts.
- The default MUST remain audit-preserving (`full`); omission MUST NOT reduce capture.
- Config writes retain the existing permission gate and `config_audit` trail. This key adds no new route or permission atom.
- Permission to read captured provider bodies is separate from permission to choose this tier.

## UI 交付 delta

The following UI/config-codegen files are outside task-1821's write scope and remain owned by the UI lane:

- `packages/ui/src/components/settings/ConfigLayerPanels.vue`: add a `providerAudit` select after `providerRequestFingerprintEnabled`.
- `packages/ui/src/i18n/messages/settings-preferences.ts`: add `fieldProviderAudit` and help copy in `zh-Hans` and `en`.
- `packages/ui/src/preview/mock/data/fieldLabels.ts`: add the same preview label/options.
- `packages/control-plane/src/main/resources/config-schemas/agent-config.json`: add the string enum property for UI codegen and structure display.

建议中文：`提供商审计捕获（full / metadata / off）`。

建议帮助：`full 可保留提示与返回正文，仅授权审计人员可读；metadata 只保留哈希与字节数；off 不捕获正文。默认 full。`

建议英文：`Provider audit capture (full / metadata / off)`.

建议帮助：`full may retain prompt and response bodies for authorized audit review; metadata keeps hashes and byte counts only; off captures no bodies. Default: full.`

## 验证映射

- CP: `ProviderAuditConfigIntegrationTest` covers declaration, four layers, Session snapshot, internal effective wire and audit token.
- Agent: `test_provider_fingerprint_dispatch.py` covers the single config-key constant and the three known tiers.
