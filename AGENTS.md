# xihe — 通用 Agent 运行时平台

四模块 Hub-Module：多 Agent 编排、工具调用、沙盒执行、权限控制。

## 读法（How to read）

- 本文件是**规则索引**：单行一义，细节见文中 `DEV-xxx` 或 `skill` 指针。
- `DEV-xxx` 正文在 `docs/i18n/zh-Hans/`（双语 `docs/i18n/en/`）；`spec/` 是目标契约，不等于已实现。
- 冷启动顺序：本文 → 各 package `AGENTS.md`。本仓只放公开可用的规则与 `DEV-xxx` 指针。

## 模块与栈（Scope & Stack）

| 包 | 描述 | 语言 / 栈 |
| --- | --- | --- |
| `packages/ui/` | 前端 | Vue 3 / Vite / TypeScript |
| `packages/control-plane/` | 路由 + 认证 + MCP 反向代理 | Java / Spring Boot |
| `packages/agent/` | LLM 编排 + 工具调用 + RAG | Python / LangChain |
| `packages/runtime/` | 文件系统 + 沙盒 + 进程管理 | Rust / rmcp |

- 精确版本以各包 manifest 与 toolchain 为准（不在此手写小版本号）；模块边界见 `DEV-001` 与各模块 DEV。

## 上手与命令（Setup & Commands）

- 安装/前置 → `DEV-002 §2`（`mise install` / `mise run setup`）；重置/清理见 `DEV-002 §4`（`mise run clean` 永久删除）。
- 日常起服务用 `mise run dev`，脱机常驻才用 `dev:stack`；不直调 `stack-run.mjs` 期望服务常驻（租约见 `DEV-002 §3–§4.10`）。
- docker 冻结：默认 `direct_attach`；`managed_import` 与 docker 工作区均 fail-closed；禁启 `dev:full`、`dev:backend`、Compose E2E 与 `image:workspace:build`。
- Runtime target 见 `DEV-002 §6`（worktree 用独立 target）；UI 包级 lint 与根 `scripts/**` lint 分开执行；UI 单测增量 `test:ui:changed`，全量留里程碑。
- 收尾跑 `mise run validate`；契约面必过 `check:openapi`。

## 门（Gates）

- 门清单唯一源 `packages/xhkit/gates.registry.json`；门数、档位与 report-only 名单用 `xhkit gate list --json` 现查，**不在规则文件抄写**。
- `lint` = 语言/类型门（改代码就能红）；`validate` = 注册门全集 keep-going 聚合器（门段并行、test 串行，交卡前跑）。
- `check:openapi` 含 Redocly lint（errors-only、基线 0）、模块化源 `spec/protocol/http/src/` bundle 一致性与 SSE schema 校验；`check:migrations` 与 `check:ports` 默认阻断；其余见 `DEV-002 §5`。
- 新增门必须同批接线（登记 registry → 接入聚合器），只交本体不接线即假绿；`aggregate:false` 门不进 `validate`；门被拒且无合法替代路径时先补替代路径，禁 `--enforce` 绕过。

## 测试与验证（Testing）

- 验证分级：L0 默认受影响子集；L1 里程碑；L2 全量三触发点（卡面判据全绿 / 跨层契约合并前 / 发布或归档前）。
- 测试冻结仅限 UI 文案、快照与选择器；编译、类型、lint 永不冻结；默认不跑不等于已覆盖（计数见 `DEV-018/020/021`）。
- UI/浏览器消费者必须真实 Playwright（host profile 隔离并 teardown）；改 `packages/ui/e2e/fixtures/` 前先跑 `test:e2e:fixtures`；Compose E2E 不证明 Sandbox，Mock/Compose/Host 串行防 OOM。

## 架构与模块（Architecture）

- 四模块 Hub-Module：全局 `DEV-001`；Agent `DEV-013`、CP `DEV-014`、Runtime `DEV-015`、MCP `DEV-016`；Chat/Session/Job 不变量见 `DEV-014/017`。
- 配置边界 `DEV-003`：bootstrap/deploy env 与 ConfigService 业务配置不同层；凭证走受控加密通道，secret 不入库不入日志；env/DB 冲突显式呈现不静默。
- 沙盒后端 `DEV-031`：未知 Workspace、后端不可用或超时显式失败，MXC/Docker 故障不回退宿主；`windows-host/unrestricted` 仅用户显式选择；Runtime 实现字段不透传 API。
- **CP 包结构**：新代码「能力切片优先」，技术层只收跨能力 `entity`/`repository`，由 `CpArchitectureRules` + `CpModuleAssignment` 兜底；`architectureprobe` 单文件包必须在 `CpApplication` 扫描面之外。

## 契约与 API（SPEC & API）

- `spec/README.md` 是契约入口；Security 是认证/主体/角色/scope/授权唯一 owner。
- **跨协议同批同步**：凡涉及 route/SSE/AgentEvent/durable record/OpenAPI/Flyway/env/tool-surface/Spec Impact 的改动，先定契约并同批同步 OpenAPI、消费者、受影响 DEV 与测试，验真实链路。
- **OpenAPI 治理**：`spec/protocol/http/src/` 为源，`openapi.yaml` 为 bundle；改动顺序 `src/`→`--bundle`→代码→门；`RouteContractParityTest` 两侧 `unexpected` 为 0（细则见 `DEV-034 §8–§9`）。
- **配置域与 env**：`{domain}` 权威是 `ConfigService.DOMAINS`；配置 key 变更同批同步 schema、导入模板、UI 表单与 store 域白名单；新增 `XIHE_*` 变量须登记（`DEV-003/014`）。

## 代码与安全（Code & Safety）

- 命名遵循语言惯例，术语见 `DEV-032`；`catch` 必须记录、转换或重抛（`exception-audit`）。
- UI 审查统一走根池 `ui-review`；XH UI 细节见 `DEV-010/011`、`spec/ui/` 与 `packages/ui/AGENTS.md`。
- Service 层保留纯函数边界（配置由调用方注入）；文件操作不得静默失败或绕过 `apply_patch` rollback 与审批 gate。
- **权限面先定能力原子**：可见性/受众/操作面在 `PermissionAtomCatalog` 求值，**禁** `isInstanceAdmin()` 类角色名特判；新面同批定义默认授予集与命中来源审计。
- **日志与 secret**：禁记录原始 token/凭证/私钥/不可信正文（保留脱敏 + secret 扫描门，`DEV-004`）；`.env*` 入库只放非敏感占位，真实凭证本机/部署注入（`DEV-002/003/024`）。

## 运行·MCP·端口（Runtime / MCP / Ports）

- E2E readiness、profile、隔离数据根、teardown 与失败证据见 `DEV-002/020/021`；工作区资源释放门仅覆盖 host/MXC（docker Runtime 不感知容器 job）。
- 端口唯一事实源在 `packages/xhkit/src/lib/stack-ports.mts`，任何镜像副本同批修改并过 `check:ports`。
- Agent 仅经 CP logical MCP endpoint 访问工具；MCP 逻辑入口无协议会话（入站 403 `MCP_SESSION_INVALID`，`DEV-016/024`）；Chat 仅在显式需要 workspace tools 时初始化 MCP（`DEV-013`）。
- CP 管 OAuth 凭证/策略，Runtime host connector 校验出网 allowlist/私网；用户直连 MCP mutation 与 Agent-mediated approval 是不同授权路径，Fake OAuth/MCP 通过 ≠ 真实链路完成（`DEV-014/016`）。

## 已知问题与发布边界（Known Issues & Release）

- `DEV-018` 是 Known Issues 与技术债入口；本仓默认单 checkout（`develop`），不新建 worktree；本指南不授权发布、版本 bump 或 push。
- 开发期/MVP 前无迁移包袱：直接清库重建，不引入别名、双活、deprecated 或迁移存量；确需兼容层时先停手评审。

## Skills

项目特有 skill（按需读 `.agents/skills/<name>/SKILL.md`）：

- `ai-chat-ui-design`：AI 聊天界面设计（MessageScroller 流式/自动滚动）
- `dev-host-verification`：host readiness / M1 / E2E profile 与可恢复清理
- `xh-settings-ui-design`：设置区 UI 判据（层×域两层模型 / 内容列 1152px / 计数与徽标量纲 / 字段级编辑闭环 / vendor 优先）

## 权限与提交（Permissions & Commit）

- **Allowed**：按当前任务范围改本项目文档、源码与配置；本地 commit 遵循仓库 Git 规则。
- **Require Approval**：架构级变更（新增模块或通信协议）、破坏式 API、生产部署、发布、推送与版本 bump。
- **提交规范**：首行 `<type>(<scope>): <摘要>`，正文只写必要背景；提交前跑受影响门与测试，全量门留任务验收。
