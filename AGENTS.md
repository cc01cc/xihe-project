# xihe — 通用 Agent 运行时平台

四模块 Hub-Module：多 Agent 编排、工具调用、沙盒执行、权限控制。XH 治理面入口仅内部工作区可见，公开仓不提供。

## 读法（How to read）

- 这是**规则索引**：之后每条 = 一条硬规则（单行一义），细节一律看文中 `DEV-xxx` / `skill` 指针。
- `DEV-xxx` 正文在 `docs/i18n/zh-Hans/`（双语 `docs/i18n/en/`）；`spec/` 是目标契约，不等于已实现。
- 冷启动顺序：本文 → 各 package `AGENTS.md`。本仓只放公开可用的规则与 `DEV-xxx` 指针，**不引用 internal 文档**。

## 模块与栈（Scope & Stack）

| 包 | 描述 | 语言 |
|----|------|------|
| `packages/ui/` | 前端（Vue 3 + Vite） | TypeScript |
| `packages/control-plane/` | 路由 + 认证 + MCP 反向代理 | Java 25 / Spring Boot 4 |
| `packages/agent/` | LLM 编排 + 工具调用 + RAG | Python 3.14 / LangChain |
| `packages/runtime/` | 文件系统 + 沙盒 + 进程管理 | Rust 1.97.1 / rmcp 3.7.0 |

- 栈版本以 manifest/toolchain 为准；模块边界见 `DEV-001` 与各模块 DEV。

## 上手与命令（Setup & Commands）

- 安装/前置 → `DEV-002 §2`（`mise install` / `mise run setup`）。
- 日常起服务用 `mise run dev`；脱机常驻才用 `dev:stack`。
- 不直调 `stack-run.mjs` 期望服务常驻；租约细节见 `DEV-002 §3–§4.10`。
- docker 冻结：默认 `direct_attach`；`managed_import` 与 docker 工作区均 fail-closed。
- 禁启 `dev:full`、`dev:backend`、Compose E2E 与 `image:workspace:build`。
- Runtime target 见 `DEV-002 §6`；worktree 使用独立 target。
- 重置/清理见 `DEV-002 §4`；`mise run clean` 永久删除。
- 收尾跑 `mise run validate`；契约面必过 `check:openapi`。
- UI 包级 lint 与根 `scripts/**` lint 分开执行。
- UI 单测增量 `test:ui:changed`；全量留里程碑。

## 门（Gates）

- 任务卡记录、窗口、lane、lock、queue、gate、ledger 用 one 根 `onekit a03 <domain>`；旧 `internal/A03-xihe/scripts/*.mjs` 已退役，需要时从 git 历史找回。
- 门清单唯一源 `packages/devkit-core/gates.registry.json`；逐门命令用 `xhkit gate list --json`。门数、聚合关系、档位与 report-only 名单见下方生成块，**不在正文抄写**。
<!-- gate-ledger:begin -->
> **本块由 `node scripts/gen-gate-ledger.mjs --write` 生成，勿手改。** 机器可导出的门事实只在这里出现一次；块外只写人类判断。

**注册门 19 条**（源 `packages/devkit-core/gates.registry.json`；逐门命令见 `xhkit gate list --json`）。

| 入口 | 覆盖门 | 说明 |
|---|---|---|
| `mise run lint` | lint:ui / lint:agent / lint:cp / lint:runtime / lint:scripts | 语言与类型门 |
| `mise run validate` | 14 条注册门（`gate run --all`） | `aggregate:false` 的 5 条不参与 |
| 不进 validate | `check:docs` / `check:ui-hygiene` / `lint:e2e` / `check:arch-ci` / `check:api-types-drift` | 逐条卡面判据才跑 |

**聚合器子门**（并入父门，不可用 `xhkit gate run <子门名>` 单跑）：

| 父门 | 子门 | 档 |
|---|---|---|
| `check:docs` | `api-docs` | enforce |
| `check:docs` | `doc-links` | enforce |
| `check:docs` | `md-tables` | enforce |
| `check:docs` | `md-emphasis` | enforce |
| `check:docs` | `terms` | enforce |
| `check:docs` | `md-width` | enforce |
| `check:docs` | `doc-count-claims` | enforce |
| `check:ui-hygiene` | `ui-hygiene-chain` | enforce（扫描） |
| `check:ui-hygiene` | `ui-copy` | enforce（扫描） |
| `check:ui-hygiene` | `i18n-scan` | enforce（扫描） |
| `check:ui-hygiene` | `a11y-name-snapshot` | enforce（扫描） |
| `check:ui-hygiene` | `atom-evaluated` | enforce（扫描） |
| `lint:e2e` | `timeout-budget` | enforce |
| `lint:e2e` | `block-comments` | enforce |
| `lint:e2e` | `fixture-diagnostics` | enforce |
| `lint:e2e` | `spec-lane` | enforce |
| `lint:e2e` | `e2e-evidence-path` | enforce |
| `lint:e2e` | `e2e-agent-names` | enforce |
| `lint:e2e` | `visual-await` | enforce |
| `check:arch-ci` | `commit-msg` | enforce |
| `check:arch-ci` | `spring-ctor` | enforce |
| `check:arch-ci` | `spawn-hide` | enforce |
| `check:arch-ci` | `test-budget` | enforce |
| `check:arch-ci` | `agent-import-boundary` | enforce |
| `check:arch-ci` | `deps-cooldown` | report-only |
| `check:arch-ci` | `swallowed-error` | report-only |

**report-only 子门**（默认 exit 0，仅 `--enforce` 阻断）：`deps-cooldown` / `swallowed-error`。
<!-- gate-ledger:end -->
- `validate` 是 keep-going 聚合器；门段并行、test 串行。
- `check:openapi` 已集成 Redocly lint（errors-only、基线 0）、模块化源 `spec/protocol/http/src/` bundle 一致性校验与 SSE schema 同步校验。
- `config-schema` 与 `migration-immutability` 默认阻断；后者只能成对关门。
- 其余阻断门与运维判据见 `DEV-002 §5`。
- 新增门必须同批接线；只交本体不接线即假绿。

## 测试与验证（Testing）

- 验证分级：L0 默认；L1 里程碑；L2 三触发点。
- 测试冻结仅限 UI 文案、快照与选择器；编译、类型、lint 永不冻结。
- UI/浏览器消费者必须真实 Playwright；host profile 隔离并 teardown。
- 默认不跑不等于已覆盖；计数以 `DEV-018/020/021` 为准。
- 改 `packages/ui/e2e/fixtures/` 前先跑 `test:e2e:fixtures`。
- Compose E2E 不证明 Sandbox；Mock/Compose/Host 串行防 OOM。
- Route/SSE/Flyway/tool-surface 变更同批同步契约文档。

## 架构与模块（Architecture）

- 四模块 Hub-Module：全局 `DEV-001`；Agent `DEV-013`、CP `DEV-014`、Runtime `DEV-015`、MCP `DEV-016`。
- 配置边界 `DEV-003`：bootstrap/deploy env 与 ConfigService 业务配置不同层；凭证只走受控加密通道，secret 不入库不入日志；env/DB 冲突显式呈现。
- 沙盒后端/生命周期 `DEV-031`：未知 Workspace、后端不可用或超时显式失败，MXC/Docker 故障不回退宿主；`windows-host/unrestricted` 仅用户显式选择；Runtime 实现字段不透传 API。
- Workspace/Session/ChatRun/Workspace Job/MCP invocation 不变量 → `DEV-017`、`DEV-014` 与对应 SPEC；跨协议按门禁同步。
- **CP 包结构**：两套并存，新代码「能力切片优先」；新类型落能力包，技术层只收跨能力 `entity`/`repository`，控制器不强进 `controller/`；
  正确性由 `CpArchitectureRules` + `CpModuleAssignment` 兜住；包数快照以 `packages/control-plane/AGENTS.md` 当前清单为准；`spec/architecture/module-boundaries.md` 只冻四模块顶层。
- **`architectureprobe` 单文件包必须在 `CpApplication` 扫描面之外**（否则负向探针成 runtime bean）；见 `CpArchitectureProbeFixtures` / `CpArchitectureRuleProbeTest`。

## 契约与 API（SPEC & API）

- `spec/README.md` 是契约入口；Security 是认证/主体/角色/scope/授权正文唯一 owner；接口变更同步 OpenAPI、受影响 DEV 与测试。
- **API 契约治理**：`spec/protocol/http/src/` 为模块化 OpenAPI 源，`spec/protocol/http/openapi.yaml` 为 bundle 产物；
  改接口顺序 `src/`→`--bundle`→代码→门；`RouteContractParityTest` 两侧 `unexpected` 必须为 0；
  四门清单/springdoc 对账/分组快照/`proposed` 口径见 `DEV-034 §8–§9`。（D-800）
- **配置域与 env**：`{domain}` 权威 `ConfigService.DOMAINS`（schema 文件集合不是权威）；新增域流程 `DEV-014`；新增 `XIHE_*` 变量须登记。

## 代码与安全（Code & Safety）

- 命名遵循语言惯例，术语见 `DEV-032`。
- `catch` 必须记录、转换或重抛（`exception-audit`）。
- UI 审查入口 `ui-review`（根池）：六维、交互模态、无障碍、布局、动效、证据分级与 audit playbook。
- XH UI delta 见 `DEV-011` 与 `spec/ui/`；UI 组件/交互仍看 `DEV-010`/`packages/ui/AGENTS.md`。
- Chat/Session 边界见 `DEV-013/014/017`。
- Service 层保留纯函数边界：配置由调用方解析注入；改 ConfigClient 方向先核对该模块 DEV/调用者。
- 配置 key 变更同批同步 schema、导入模板、UI 表单、store 域白名单；env/DB 冲突显式不静默（`DEV-003`）。
- 文件操作不得静默失败或绕过 `apply_patch` best-effort rollback；仍走授权/审批 gate。
- **权限面先定能力原子**：可见性/投递受众/操作面在 `PermissionAtomCatalog` 求值，**禁** `isInstanceAdmin()` 类角色名特判；
  新面同批定义默认授予集（`instance:admin` 固定集显式列入）+ 命中来源审计、名单落快照。
- 跨协议改动（route/SSE/AgentEvent/durable record/OpenAPI/Flyway/env/多模块）：先定契约、同批同步消费者、验真实链路。
- **日志**：禁记录原始 token/凭证/私钥/不可信正文；保留脱敏 + secret 扫描门；日志与 request ID 见 `DEV-004`。
- **env/secret**：`.env*` 入库只放非敏感占位；真实凭证受保护本机/部署注入，不入 git/脚本/日志；模块间认证/密钥 `DEV-024`，MCP 逻辑入口无会话 `DEV-016`。
- **`XIHE_SEED_ADMIN`**（登记 2026-11-19）：首跑是否建 `admin@xihe.local`；产品默认 false（`${XIHE_SEED_ADMIN:false}`，新装走 `/onboarding`），host/e2e 车道置 true。（D-1532）
- Config import / dev admin password / host/Compose 导入差异见 `DEV-002/003`；不得因未导入而绕过认证或写明文 secret。

## 运行·MCP·端口（Runtime/MCP/Ports）

- E2E readiness/host/Compose profile/隔离数据根/teardown/失败证据见 `DEV-002/020/021`。
- 端口默认事实源在本仓 `packages/xhkit/src/lib/stack-ports.mts`；one 侧 `scripts/ports.mjs` 是镜像，改一侧同批改另一侧并由 `check:ports` 校验。
- Agent 仅经 CP logical MCP endpoint 访问工具；CP 管 OAuth 凭证/策略，Runtime host connector 校验出网 allowlist/私网；协议/retry/endpoint 见 `DEV-014/016` + OpenAPI/inventory。
- 用户直连 MCP mutation 与 Agent-mediated approval 是不同授权路径；改前在 `DEV-014/016` 核对 actor 与 gate owner；Fake OAuth/MCP 单独通过 ≠ 真实链路完成。

## 已知问题与发布（Known Issues & Release）

- `DEV-018` 是 Known Issues 与技术债入口；按模块 DEV 核对。
- Vue `t()` 占位不得含 `{...}`；UI 测试见 `packages/ui/AGENTS.md`。
- MCP 逻辑入口无协议会话；入站 403 `MCP_SESSION_INVALID`（`DEV-016/024`）。
- Chat 仅在显式要 workspace tools 时初始化 MCP（`DEV-013`）。
- 工作区资源释放门仅覆盖 host/MXC；docker Runtime 不感知容器 job。
- 变更治理遵循 workspace 规则；Spec Impact 与 DEV/OpenAPI/测试同批同步。
- 本仓默认单 checkout（`develop`），不新建 worktree。
- 本指南不授权发布、版本 bump 或 push；本地 commit 按 one 规则执行。
- 开发期无迁移包袱（D-215）：直接清库重建，不写兼容层。
- MVP 前禁兼容层（D-1953）：出现别名、双活或迁移存量即停手报 LEAD。

## Skills

项目特有 skill（按需 Read `.agents/skills/<name>/SKILL.md`）：

- `ai-chat-ui-design`：AI 聊天界面设计（MessageScroller 流式/自动滚动）
- `dev-host-verification`：host readiness / M1 / E2E profile 与可恢复清理
- `xh-settings-ui-design`：设置区 UI 判据（层×域两层模型 / 内容列 1152px / 计数与徽标量纲 / 字段级编辑闭环 / vendor 优先）

## 权限与提交（Permissions & Commit）

- **Allowed**：按当前 TASK 范围改本项目文档/源码/配置。
- 执行子智能体只通过 Lead 的 `multi_agent_v1` 接收任务；禁止 `create_thread`、`create_goal`、继续向下分派或直接向用户沟通；Lead 是唯一用户沟通与 Goal 管理入口。
- **Require Approval**：架构级变更（新增模块/通信协议）、破坏式 API、生产部署。
- **提交首行** 用简短的 `<type>(<scope>): <摘要>`；正文只写必要背景。
- XH 提交使用 one 根 `packages/onekit` 的 `onekit commit`。
- 修改该 CLI 时按改动面跑包内 `build`、`typecheck` 与相关测试；全量门只在任务验收时跑。
