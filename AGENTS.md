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
- **起服务两种模式**：日常 `mise run dev:host`（前台跑 cp/agent/runtime/ui，推荐）；并行/需脱机常驻才 `mise run dev:stack --stack <n>`（`dev-stack.mjs` 受管、写租约、活过终端）。
- 别用一次性管道/后台 job 直调 `stack-run.mjs` 期望服务活下来（不开日志、随调用方退出回收）；租约/`--stack` 两义/`orphan`+`lease-pid-dead` 见 `DEV-002 §3–§4.10`。（D-1715）
- **docker 冻结（产品/测试/默认值三面）**：默认 `direct_attach`，`managed_import`⇒409、docker 工作区⇒503 且 fail-closed 不回退宿主；
  **禁启** `dev:full`/`dev:backend`/`test:e2e:compose`/`test:e2e`/`image:workspace:build`；依据 `DEV-018`。
- Runtime target：`XH_CARGO_TARGET_ROOT` 定家族位置、worktree 独立、本机值在 gitignored `mise.local.toml` → `DEV-002 §6`。
- 重置/清理：`dev:reset` 默认 dry-run、`reset-admin` 临时密码不入库、**`mise run clean` 永久删除（不进回收站）** → `DEV-002 §4`。
- 收尾跑 `mise run validate`，按改动边界加 profile（`DEV-020/021/022/023`）；契约面必过 `check:openapi`；`check:types` 每 verify 窗必跑（validate 的 typecheck 只覆盖 UI）。
- 两套 lint：包级 `pnpm run lint`（cwd `packages/ui`）只覆盖 UI；仓根 `scripts/**` 走 `mise run lint:scripts`，收尾跑 `mise run lint`。
- `oxlint` 按 cwd 发现配置：在 `packages/ui` 跑仓根脚本会报 `options.typeAware`，别读成「没门」。
- 本段只列跨包易错点（UI 双 lint、根 `scripts/`）；CP / agent / runtime 的 build/test/lint（mvn / cargo+clippy / ruff+pytest）在各自 package `AGENTS.md` 与 DEV 里。
- UI 单测增量 `test:ui:changed`（收尾默认），全量留里程碑。

## 门（Gates）

- **门清单唯一来源 `gates.registry.json`**，门数以 `node scripts/lint-run.mjs --list` 为准，不在文档抄数。
- **阻断 vs 报告-only**：`validate` 是 keep-going 聚合器（门段并行、test 串行、逐门报退出，存量红按基线归卡不阻塞）。
- `check:openapi:lint` 在 validate 门段（errors-only、基线 0）；`test:cp:baseline`/`test:runtime:lib:gate`/`ignored` 三档不接 validate。
- `config-schema`/`migration-immutability` 默认阻断且在 `lint`；后者无 env 开关，只能 `--allow-published-edit <V号> --reason` 成对关门。
- 三个 report-only：`check:e2e-bypass`/`check:ui-copy`/`check:i18n-fixture-copies`（+`check:dev-i18n-drift`）恒 exit 0，`--enforce` 才阻断；连续两窗 findings=0 再议转阻断。
- 其余阻断门与运维判据（既定四门、`check:gate-executors`、`check:length-gates`、`test:cp:migration`、`test:cp:baseline`、栈运维）见 `DEV-002 §5`；XH 治理面细则仅内部可见。
- **新增门必须同批接线**：mise task + `LINT_GATES` 成员 + UI `pnpm run lint --gate`；只交本体不接线即假绿。

## 测试与验证（Testing）

- **验证分级**：L0 受影响子集（默认）/ L1 波次（里程碑）/ L2 全量（三触发点：卡面验收、跨层契约合并前、归档发布前）；host E2E 与浏览器全套恒归 L2。
- **测试冻结**：开发期可临时冻结 UI 文案/快照/选择器类用例、解冻后统一回填；**编译/类型/lint 永不冻结**。
- UI/浏览器消费者必须真实 Playwright；Sandbox/direct-attach/WorkspaceStorage 用隔离 DB/root 的 host profile，每次 teardown，不可达依赖必须失败不静默。
- **默认不跑 ≠ 已覆盖**：docker `@Tag("docker-frozen")`、LiveChain 两类、Agent `integration` marker 默认排除；计数以 `DEV-018/020/021` 为准。
- 改 `packages/ui/e2e/fixtures/` 模式机必先跑 `test:e2e:fixtures`（并入 validate、不起栈、秒级）；夹具坏了真栈表现为「工具不出现」（`DEV-020 §3.7`）。
- Compose E2E 不证明 Runtime-created Sandbox；Mock/Compose/Host profile 串行防 OOM（`DEV-020/021/022/023`）。
- Route/SSE/Flyway/tool-surface 变更同批更新 OpenAPI/inventory 与受影响包文档。
- 测试基础设施细则（L2 窗口协议 / 超时预算 / 成本根因 / 热循环 / 角色并行度）属内部编排档，公开仓不提供。

## 架构与模块（Architecture）

- 四模块 Hub-Module：全局 `DEV-001`；Agent `DEV-013`、CP `DEV-014`、Runtime `DEV-015`、MCP `DEV-016`。
- 配置边界 `DEV-003`：bootstrap/deploy env 与 ConfigService 业务配置不同层；凭证只走受控加密通道，secret 不入库不入日志；env/DB 冲突显式呈现。
- 沙盒后端/生命周期 `DEV-031`：未知 Workspace、后端不可用或超时显式失败，MXC/Docker 故障不回退宿主；`windows-host/unrestricted` 仅用户显式选择；Runtime 实现字段不透传 API。
- Workspace/Session/ChatRun/Workspace Job/MCP invocation 不变量 → `DEV-017`、`DEV-014` 与对应 SPEC；跨协议按门禁同步。
- **CP 包结构**：两套并存，新代码「能力切片优先」；新类型落能力包，技术层只收跨能力 `entity`/`repository`，控制器不强进 `controller/`；
  正确性由 `CpArchitectureRules` + `CpModuleAssignment` 兜住；包数快照以 `packages/control-plane/AGENTS.md` 与 `evidence/` 为准；`spec/architecture/module-boundaries.md` 只冻四模块顶层。
- **`architectureprobe` 单文件包必须在 `CpApplication` 扫描面之外**（否则负向探针成 runtime bean）；见 `CpArchitectureProbeFixtures` / `CpArchitectureRuleProbeTest`。

## 契约与 API（SPEC & API）

- `spec/README.md` 是契约入口；Security 是认证/主体/角色/scope/授权正文唯一 owner；一个根 SPEC 同时只由一个 active PLAN 承接，XH PLAN 声明 Spec Impact 并同批同步 DEV/OpenAPI/测试（`DEV-030`）。
- **API 契约治理**：`openapi.yaml` 人工唯一 SSOT，改接口顺序 yaml→代码→门；四门各管一轴禁混用，`RouteContractParityTest` 两侧 `unexpected` 必须为 0；
  四门清单/springdoc 对账/分组快照/`proposed` 口径见 `DEV-034 §8–§9`。（D-800）
- **配置域与 env**：`{domain}` 权威 `ConfigService.DOMAINS`（schema 文件集合不是权威）；新增域流程 `DEV-014`；新增 `XIHE_*` 变量须登记。

## 代码与安全（Code & Safety）

- 命名遵循语言惯例，术语 `DEV-032`；`catch` 必须记录/转换/重抛（`exception-audit`）。
- UI 组件/交互 `DEV-010`/`DEV-011` + `packages/ui/AGENTS.md`；Chat/Session 见 `DEV-013/014/017`。
- Service 层保留纯函数边界：配置由调用方解析注入；改 ConfigClient 方向先核对该模块 DEV/调用者。
- 配置 key 变更同批同步 schema、导入模板、UI 表单、store 域白名单；env/DB 冲突显式不静默（`DEV-003`）。
- 文件操作不得静默失败或绕过 `apply_patch` best-effort rollback；仍走授权/审批 gate。
- **权限面先定能力原子**：可见性/投递受众/操作面在 `PermissionAtomCatalog` 求值，**禁** `isInstanceAdmin()` 类角色名特判；
  新面同批定义默认授予集（`instance:admin` 固定集显式列入）+ 命中来源审计、名单落快照。
- 跨协议改动（route/SSE/AgentEvent/durable record/OpenAPI/Flyway/env/多模块）：先定契约、同批同步消费者、验真实链路。
- **日志**：禁记录原始 token/凭证/私钥/不可信正文；保留脱敏 + secret 扫描门；日志与 request ID 见 `DEV-004`。
- **env/secret**：`.env*` 入库只放非敏感占位；真实凭证受保护本机/部署注入，不入 git/脚本/日志；模块间认证/密钥 `DEV-024`，MCP 逻辑入口无会话 `DEV-016`。
- **`XIHE_SEED_ADMIN`**（登记 2026-11-19）：首跑是否建 `admin@xihe.local`；产品默认 false（`${XIHE_SEED_ADMIN:false}`，新装走 `/onboarding`），host/e2e 车道置 true；
  不登记 ⇒ `check:mise-env`/`validate` 恒红。（D-1532）
- Config import / dev admin password / host/Compose 导入差异见 `DEV-002/003`；不得因未导入而绕过认证或写明文 secret。

## 运行·MCP·端口（Runtime/MCP/Ports）

- E2E readiness/host/Compose profile/隔离数据根/teardown/失败证据见 `DEV-002/020/021`。
- 端口默认事实源在本仓 `scripts/lib/stack-ports.mjs`；one 侧 `config/ports.mjs` 是镜像，改一侧同批改另一侧并由 `check:ports` 校验。（PLAN-0612）
- Agent 仅经 CP logical MCP endpoint 访问工具；CP 管 OAuth 凭证/策略，Runtime host connector 校验出网 allowlist/私网；协议/retry/endpoint 见 `DEV-014/016` + OpenAPI/inventory。
- 用户直连 MCP mutation 与 Agent-mediated approval 是不同授权路径；改前在 `DEV-014/016` 核对 actor 与 gate owner；Fake OAuth/MCP 单独通过 ≠ 真实链路完成。

## 已知问题与发布（Known Issues & Release）

- `DEV-018` 是 Known Issues/技术债入口；未关闭项按模块 DEV/承接 PLAN 核对，不按旧快照推断。
- Vue `t()` 占位不得含 `{...}`；UI 测试/封装见 `packages/ui/AGENTS.md`。
- MCP 逻辑入口无协议会话：CP 不签发/不接受 `mcp-session-id`，入站 403 `MCP_SESSION_INVALID`（`DEV-016/024`）。
- Chat 仅显式要 workspace tools 才初始化 MCP；纯 Chat 不因 workspaceId 自动发现；MCP context 不跨 Workspace 复用（`DEV-013`）。
- 工作区运行资源释放（PLAN-0391）锁内 active-Job 门仅 host/MXC；docker 模式 Runtime 不感知容器 job、`cleanupFailed` 恒 false；服务容器化与工作区 Docker 后端均冻结（`DEV-018`）。
- 变更治理遵循 workspace 项目规则；Spec Impact 与 DEV/OpenAPI/测试同批同步按 `spec/README.md`、`DEV-030`。
- 本仓默认单 checkout（`develop`）实施，不新建 `git worktree`。
- 本指南不授权 package 发布/版本 bump/commit/push；release 前核对项目依据与 workspace permissions。
- DSH Lead 工作流（三角色/派工四步/卡面模板/chief-1 提交/巡检假绿）见 `DEV-036`。
- **开发期无迁移包袱**（D-215）：XH 未上线，本地/隔离开发数据可弃 ⇒ schema 直接清库重建，不写回填/双读双写/灰度/新旧快照兼容；不以存量行数对照作验收；边界与清库前声明见 `DEV-002 §8.3`。
- **MVP 前禁兼容层**（D-1953）：旧 apiType id/枚举/字段名/路径直接替换删除，不做 deprecated 别名/双活分支/迁移；出现「别名/双活/deprecated 保留/迁移存量」即停手报 LEAD。

## Skills

项目特有 skill（按需 Read `.agents/skills/<name>/SKILL.md`）：

- `ai-chat-ui-design`：AI 聊天界面设计（MessageScroller 流式/自动滚动）
- `dev-host-verification`：host readiness / M1 / E2E profile 与可恢复清理
- `team-roles`：常驻团队角色化（DSH 专用；角色分层/命名=角色名/并行上限/测量值班/交接联动）
- `xh-settings-ui-design`：设置区 UI 判据（层×域两层模型 / 内容列 1152px / 计数与徽标量纲 / 字段级编辑闭环 / vendor 优先）

## 权限与提交门（Permissions & Commit Gate）

- **Allowed**：在已批准 PLAN 范围内改本项目文档/源码/配置；不豁免 workspace 授权与验证流程。
- **Require Approval**：架构级变更（新增模块/通信协议）、破坏式 API、生产部署。
- **提交首行** `<type>(<scope>): <摘要>`；`type` ∈ feat|fix|docs|test|chore|refactor|perf|build|ci|style|revert；`scope` 如 cp/agent/ui/runtime/l2/docs/spec；
  非 merge 须在首行或 body 引用 `PLAN-####`/`BL-###`/`D-###`。
- **摘要显示宽 ≤72 列（CJK 记 2，约 ≤36 汉字），merge ≤100**；无 emoji、不以句号结尾、不以「更新/修改/调整/优化/处理/完善/整理」开头；超宽细节进 body。
- 校验：`mise run check:commit-msg`（已阻断，validate 依赖）或用 `check-commit-msg.mjs --file/--range --enforce`；可选 hook `git config core.hooksPath scripts/hooks`。（D-216）
- **提交唯一入口 `xh-commit.mjs`**（逐文件 `--path`、`--expect`、`--message-file`，禁接管道、禁目录级暂存）。
- 守卫⑮ `E_OXFMT_DRIFT`：`xh-commit` 提交含 `packages/ui/` 文件时只对该子集跑 `oxfmt --list-different`（不改写、不查全仓）；
  判据是 `packages/ui` 下有 `.oxfmtrc.json(c)` 不看目录名，缺配置/`node_modules` ⇒ skip+NOTE；
  逃生口 `--no-oxfmt-check --reason` 成对留痕；仓根 `scripts/` 不归 formatter（2 空格/单引号手写）。
- **合并前必跑 UI 单测** `cd packages/ui && pnpm exec vitest run`（耗时/用例数不写死，以 `mise run test:ui` 为准；validate 极少真跑 ⇒ 红点易被当基线放过）。
- **合并分支前校验分支自身**：`check-commit-msg.mjs --range develop..<branch> --enforce`（门只看 develop 历史，分支内超宽/缺引用要到合并后才暴露；白名单见 `DEV-002 §8.1`）。
