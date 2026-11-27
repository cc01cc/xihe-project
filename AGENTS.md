# xihe — 通用 Agent 运行时平台

> 四模块 Hub-Module 架构：多 Agent 编排、工具调用、沙盒执行、权限控制。
>
> XH 治理面入口仅内部工作区可见，公开仓不提供。

## Scope

| 包 | 描述 | 语言 |
|----|------|------|
| `packages/ui/` | 前端界面 (Vue 3 + Vite) | TypeScript |
| `packages/control-plane/` | 路由 + 认证 + MCP 反向代理 | Java 25 / Spring Boot 4 |
| `packages/agent/` | LLM 编排 + 工具调用 + RAG | Python 3.14 / LangChain |
| `packages/runtime/` | 文件系统 + 沙盒 + 进程管理 | Rust 1.97.1 / rmcp 3.7.0 (edition 2024) |

## Tech Stack

各包技术栈与版本以 package manifest/toolchain 为准；全局架构和模块边界见 `DEV-001` 与对应模块 DEV 文档。

## Setup

- 工具链与依赖安装、前置条件 → **DEV-002 §2「环境与安装」**（`mise install` / `mise run setup`）。
- **长驻服务（cp/agent/runtime/ui/watch）只能走 `dev-stack.mjs` 受管起停**。
  `dev-stack start --stack <n>` 把 stdout/stderr 重定向进 `.xihe-stacks/<n>/logs/*.{out,err}.log` 并 detach 进程树，`status`/`stop` 才有据可依。
  直调 `node scripts/stack-run.mjs <target>` 只适合**终端前台**调试——它按设计不自己开日志文件，且进程随调用方退出被回收。
  被一次性调用方（后台 job／agent 工具调用／`| tee`）经管道捕获时会打 WARNING 点名正确命令。
  症状是「日志停在启动前 + pid 记录在而进程已死 + 租约仍 `started`」。 <!-- task-64 D-1715 -->
- 日常起栈 `dev:host`、并行栈 `dev:stack --stack <n>`、`--stack` 两义陷阱。
  `dev:host` 之后 `orphan` + `lease-pid-dead` 属正常（`dev-stack.mjs acquire --stack <n>` 认领即 `healthy`）。
  → **DEV-002 §3「模式 A：dev:host」** 与 **§4.10「`dev-stack` 状态与租约契约」**。
- **docker 冻结（产品面 / 测试面 / 默认值三面一起冻）**：工作区 docker 后端不可用，默认 `direct_attach`。
  `managed_import` ⇒ 409、既有 docker 工作区 ⇒ 503 且 fail-closed 不回退宿主。
  **禁止误启** `dev:full` / `dev:backend` / `test:e2e:compose` / `test:e2e` / `image:workspace:build`。
  依据 → **DEV-018「docker 后端冻结范围」**。
- Runtime target 缓存：`XH_CARGO_TARGET_ROOT` 定家族位置、worktree 保持独立 target、本机值在 gitignored `mise.local.toml` → **DEV-002 §6「Rust 构建缓存策略」**。
- 重置与清理：`dev:reset` 默认 dry-run；`reset-admin` 临时密码不得入库；**`mise run clean` 是永久删除入口（不进回收站）** → **DEV-002 §4「全栈调试」**。

## Commands

- 单文件/包级命令见对应包指南；里程碑与收尾跑 `mise run validate`，仅按改动边界加集成/E2E profile（DEV-020/021/022/023）。
  契约面必须过 `mise run check:openapi`；`mise run check:types` 每个 verify 窗必跑（validate 的 typecheck 只覆盖 UI）。 <!-- BL-162 -->
- **两套 lint 口径不是一回事**：包级 `pnpm run lint`（cwd `packages/ui`）只覆盖 UI 包； <!-- BL-630 -->
  仓根 `scripts/**` 归 `mise run lint:scripts` ⇒ 收尾跑 `mise run lint`。
  门清单唯一来源是 `gates.registry.json`，**门数以 `node scripts/lint-run.mjs --list` 为准**，不在文档里抄数。
  `oxlint` 按 cwd 发现配置：在 `packages/ui` 里跑仓根脚本会报 `options.typeAware` 错误，别读成「没有门」。
- UI 单测增量 `mise run test:ui:changed`（收尾默认），全量留里程碑。

## Gates

### 门的分档：validate 门段
`check:openapi:lint` 在 validate 门段（errors-only、基线 0），exit 1 ⇒ validate 恒红，不是 report-only；
`test:cp:baseline` / `test:runtime:lib:gate` / `ignored` 三档不接 validate。
validate 是 keep-going 聚合器：门段并行、test 串行、逐门报退出；存量红点按基线归卡，不阻塞收尾。

### 门的分档：config-schema 与 migration-immutability
两者默认阻断且都在 `mise run lint`；后者无 env 开关，只能成对 `--allow-published-edit <V号> --reason` 关门。

### 门的分档：三个 report-only
`check:e2e-bypass` / `check:ui-copy` / `check:i18n-fixture-copies`（+ `check:dev-i18n-drift`）恒 exit 0，
显式 `--enforce` 才阻断，不接聚合；连续两窗 findings=0 再议转阻断。 <!-- task-172 -->

### 门的分档：其余阻断门与运维判据
既定四门、`check:gate-executors`、四模块长度门（元门 `check:length-gates`）、`ledger:validate`、
`test:cp:migration`、`test:cp:baseline`、栈运维判据 —— 逐条口径见 `DEV-002` §5；XH 治理面细则仅内部工作区可见。 <!-- task-923 -->
新增门必须同批接执行面：mise task + `LINT_GATES` 成员 + UI `pnpm run lint --gate`；只交门本体不接线即假绿。

## Architecture

四模块 Hub-Module。全局架构见 [`DEV-001`](docs/i18n/zh-Hans/DEV-001-system-architecture.md)。
模块实现见：

- Agent：[`DEV-013`](docs/i18n/zh-Hans/DEV-013-agent-architecture.md)
- CP：[`DEV-014`](docs/i18n/zh-Hans/DEV-014-control-plane-architecture.md)
- Runtime：[`DEV-015`](docs/i18n/zh-Hans/DEV-015-runtime-architecture.md)
- MCP：[`DEV-016`](docs/i18n/zh-Hans/DEV-016-mcp-architecture.md)

API wire 以 `docs/api/openapi.yaml` / `inventory.md` 为准。SPEC 是目标契约入口，`proposed` 不代表已经实现。

- 配置边界见 [`DEV-003`](docs/i18n/zh-Hans/DEV-003-config-management.md)：bootstrap/deployment env 与
  ConfigService 业务配置不是同一层；凭证只走受控加密通道，secret 不入库不入日志；env/DB 冲突必须显式呈现。
- 沙盒后端与生命周期契约见 [`DEV-031`](docs/i18n/zh-Hans/DEV-031-sandbox-backend-contract.md)：
  未知 Workspace、后端不可用或超时必须显式失败，MXC/Docker 故障不得回退到宿主执行；
  `windows-host/unrestricted` 只能由用户显式选择；Runtime 实现字段不得透传到 API（DEV-031 §5）。
- Workspace/Session、ChatRun、Workspace Job 与 MCP invocation 不变量见
  [`DEV-017`](docs/i18n/zh-Hans/DEV-017-session-architecture.md)、DEV-014 与对应 SPEC；跨协议变更按门禁同步。
- **CP 包结构：两套并存，新代码按「能力切片优先」落**。
  新增类型优先落所属能力包；技术层包只收跨能力复用的 `entity`/`repository`，控制器不再强制进 `controller/`。
  正确性由 `CpArchitectureRules` 注解规则 + `CpModuleAssignment` 类名前缀矩阵兜住（按注解/类名分类）。
  现状包数与控制器分布是快照，以 `packages/control-plane/AGENTS.md` 与 `evidence/` 当期读数为准；
  `spec/architecture/module-boundaries.md` 冻结的是四模块顶层边界，不扩到 CP 子包。
- **`architectureprobe` 单文件包必须留在 `CpApplication` 扫描面之外**（否则负向探针会成为运行时 bean），
  位置与四条断言见 `CpArchitectureProbeFixtures.java` 与 `CpArchitectureRuleProbeTest.java`。

## SPEC Contract Layer

- `spec/README.md` 是项目契约入口，`proposed` 不得当运行事实。
  Security 是认证/主体/角色/scope/授权正文的唯一 owner。
  一个根 SPEC 同时只由一个 active PLAN 承接，XH PLAN 声明 Spec Impact 并同批同步 DEV/OpenAPI/测试（细则 `spec/README.md`、`writing-guide.md`、DEV-030）。
- **API 契约治理**：`docs/api/openapi.yaml` 是人工维护的唯一 SSOT，改接口顺序固定（yaml → 代码 → 门）。 <!-- D-800 -->
  **四道门各管一轴、禁止混用**，`RouteContractParityTest` 两侧 `unexpected` 必须为 0。
  ⇒ 四门清单 / springdoc 对账 / 分组快照 / `proposed` 口径全在 **DEV-034 §8–§9**（双语）。
- **配置域与 env**：`{domain}` 权威是 `ConfigService.DOMAINS`（14 域，schema 文件集合不是权威）。
  ⇒ 新增域流程见 **DEV-014「配置域权威与新增域流程」**（单语）。
  `XIHE_*` 变量登记 ⇒ `xc-cross-cutting-checklist` §env 变量登记。

## Code Style and Cross-Boundary Rules

- 命名遵循语言惯例；领域术语见 [`DEV-032`](docs/i18n/zh-Hans/DEV-032-terminology.md)。`catch` 必须记录、转换或重抛异常（`exception-audit`）。
- UI 组件与交互规则见 [`DEV-010`](docs/i18n/zh-Hans/DEV-010-ui-architecture.md)、[`DEV-011`](docs/i18n/zh-Hans/DEV-011-ui-checklist.md) 和 `packages/ui/AGENTS.md`。
  Chat/Session 细节见 DEV-013/014/017。
- Service 层保留纯函数边界：配置由所属调用方解析并注入；要改变 ConfigClient 依赖方向时，先核对该模块的当前 DEV/调用者。
- 配置 key 变更须同步 schema、导入模板、UI 表单和 store 域白名单；env/DB 冲突必须显式呈现，禁止静默合并，详见 DEV-003。
- 文件操作不得静默失败或绕过 `apply_patch` best-effort rollback；仍须经过正常授权/审批 gate。
- **权限面先定能力原子**：可见性 / 投递受众 / 操作面在 `PermissionAtomCatalog` 能力层求值，**禁止** `isInstanceAdmin()` 之类角色名特判。
  新增面须同批定义默认授予集（`instance:admin` 属固定权限集，默认显式列入）与命中来源审计，名单结果落快照。
  细则见 workspace `.agents/skills/plan-mode` §权限面设计。
- 跨协议改动涉及 route、SSE/AgentEvent、durable record、OpenAPI、Flyway、env 或多个模块时，按 `../.agents/skills/xc-cross-cutting-checklist/SKILL.md` 先定契约、同批同步消费者并验证真实链路。

## Environment and Secrets

- Bootstrap/deployment env 与运行时业务配置是不同配置面；loader、优先级和覆盖透明度以 DEV-003 与各模块实现为准。
- `.env*` 入库文件只能放非敏感占位值；真实凭证用受保护的本机/部署注入，不写入 git、脚本或日志。模块间认证与密钥解析顺序见 DEV-024；MCP 逻辑入口无会话，见 DEV-016。
- **`XIHE_SEED_ADMIN`（登记，2026-11-19）**：是否在首跑建 `admin@xihe.local`。 <!-- task-60 -->
  产品默认 **false**（`application.properties` 的 `${XIHE_SEED_ADMIN:false}`，全新安装走 `/onboarding`，④）。 <!-- task-172 D-1532 -->
  host/e2e 车道由 `scripts/dev-stack.mjs` 与 `scripts/stack-run.mjs` 显式置 `true`。
  即 `application-e2e.properties` 的 `cp.bootstrap.seed-admin=${XIHE_SEED_ADMIN:true}`；运维自己导出的值优先。
  **不登记会让 `check:mise-env` 恒红 ⇒ `mise run validate` 恒红**（本行就是那次清账）。
- Config import、dev admin password 和 host/Compose 导入差异见 DEV-002/003；不得因配置未导入而绕过认证或写入明文 secret。

## Testing

- 跨服务契约按受影响边界跑真实集成链路；全量验证只在里程碑或 PLAN 收尾执行。
- UI/浏览器消费者必须做真实 Playwright 验证；Sandbox/direct-attach/WorkspaceStorage 用隔离 DB/root 的 host profile，每次 teardown，不可达依赖必须失败而非静默通过。
- **默认不跑 ≠ 已覆盖**：docker 冻结 `@Tag("docker-frozen")` 6 条、LiveChain 两类、Agent `integration` marker 默认排除；计数以 **DEV-018** / **DEV-020** / **DEV-021** 为准。
- **改 `packages/ui/e2e/fixtures/` 模式机必先跑 `mise run test:e2e:fixtures`**（并入 `validate`，UI 单测后、E2E 前；不起栈、秒级）—— 夹具坏了在真栈上表现为「工具莫名不出现」（DEV-020 §3.7）。
- Compose E2E 不证明 Runtime-created Sandbox 行为；Mock/Compose/Host profile 串行防 OOM（DEV-020/021/022/023）。
- Route/SSE/Flyway/tool-surface 变更须同批更新 OpenAPI/inventory 与受影响包文档（`xc-cross-cutting-checklist`）。

## Telemetry and Logging

禁止记录原始 token、凭证、私钥或不可信请求正文；保留脱敏和 secret 扫描门禁。日志与 request ID 规则见 [`DEV-004`](docs/i18n/zh-Hans/DEV-004-logging.md)。

## Runtime and MCP Boundaries

- E2E readiness、host/Compose profile、隔离数据根、teardown 和失败证据见 DEV-002/020/021。
  端口默认值的**事实源在本仓库** `scripts/lib/stack-ports.mjs`（PLAN-0612）。
  one 侧 `config/ports.mjs` 为编排镜像，改一侧须同批改另一侧并由 `check:ports` 校验。
- Agent 仅经 CP logical MCP endpoint 访问工具；CP 管 OAuth 凭证/策略，Runtime host connector 校验出网 allowlist/私网。协议、retry 和 endpoint 见 DEV-014/016 与 OpenAPI/inventory。
- 用户直连 MCP mutation 与 Agent-mediated approval 是不同授权路径；变更前先在 DEV-014/016 核对 actor 和 gate owner。Fake OAuth/MCP 单独通过不等于真实链路完成。

## Known Issues

[`DEV-018`](docs/i18n/zh-Hans/DEV-018-known-issues.md) 是 XH 当前 Known Issues/技术债入口；其未关闭条目按具体模块 DEV/承接 PLAN 核对，不能仅根据此指南或旧 PLAN 快照推断当前状态。

- 用户反馈文本中的 Vue `t()` placeholder 不得包含 `{...}`；UI 测试和封装规则见 `packages/ui/AGENTS.md`。
- MCP 逻辑入口无协议会话：CP 不签发也不接受 `mcp-session-id`，入站一律 403 `MCP_SESSION_INVALID`（DEV-016/DEV-024）。
- Chat 若显式要求 workspace tools 才初始化 MCP；纯 Chat 不因携带 workspaceId 自动发现工具，MCP context 不得跨 Workspace 复用（DEV-013）。
- 工作区运行资源释放（PLAN-0391）的锁内 active-Job 门只覆盖 host/MXC（Job engine）。
  docker 模式下 Runtime 侧不感知容器 job，且 `cleanupFailed` 暂恒为 false。
  服务容器化已冻结；**工作区 Docker 后端同样已冻结，见 [DEV-018](docs/i18n/zh-Hans/DEV-018-known-issues.md)「docker 后端冻结范围」**。
  详见 DEV-018。

## Plan and Release Rules

- 遵循 workspace `plan-mode`（收尾验收见其 `references/plan-completion/`）。
  PLAN 工作包统一放在 workspace 根 `plans/`，本仓不另设。
  XH Spec Impact 与 DEV/OpenAPI 同批同步按 `spec/README.md`、DEV-030 执行。
  PLAN 是目录工作包，不是单文件 `PLAN-XXX.md`。
- **XH PLAN 隔离实施复用固定 worktree 池**，`worktree-lifecycle` skill 为唯一 SSOT。
  池槽判定与槽表均以 `.agents/skills/worktree-lifecycle` 为准；**本仓当前未维护本地池表**，需要时按该 skill 建立并登记。
  一个 lane 领一个**已存在**的槽位。
  开工/休息态与「常驻模块分支槽 vs 任务槽」的判定顺序**以该 skill 为准，本行不复述**。
  **禁止 `git worktree add` 新建**（仅池内全忙 + 用户明确授权时可建，且**必须同批登记池表**；本机实测 470 s 与空残留事故见 `DEV-002` §8.2）。
  **禁止**用 Kilo / Agent Manager 的 worktree 模式代劳（工作区硬规则见 `../AGENTS.md` §Git 操作约束）。
- 本指南不授权 package 发布、版本 bump、commit 或 push；任何 release 动作先核对当前项目依据并遵循 workspace permissions。
- **在 DSH 上跑 Lead 工作流**（三角色 / 派工四步 / 卡面模板 / chief-1 提交 / 巡检与假绿形态）见 [`DEV-036`](docs/i18n/zh-Hans/DEV-036-lead-workflow-on-dsh.md)；本文只给指针，判据正文在该篇。
- **开发期数据无迁移包袱**：XH 尚未上线，本地/隔离栈的开发数据属可丢弃物。 <!-- D-215 -->
  ⇒ schema 变更可**直接清库重建**，**不写回填脚本、不做双读/双写/灰度开关、不保留「新旧快照并存」兼容分支**。
  也不把「存量行数对照」当验收判据；三条边界与清库前声明要求见 `DEV-002` §8.3。
- **MVP 前禁止兼容层（同口径扩到标识符面）**：旧 apiType id、旧枚举值、旧字段名、旧路径一律**直接替换并删除**，**不做 deprecated 别名、不保留双活分支、不写数据迁移**。 <!-- D-1953 D-215 -->
- 凡「为了向后兼容」新增的分支、别名、双写、迁移脚本，MVP 前一律视为负债不得合入；卡面或代码出现「别名 / 双活 / deprecated 保留 / 迁移存量」即停手报 LEAD。

## Skills

项目特有 skill（按需 Read `.agents/skills/<name>/SKILL.md`）：

- `ai-chat-ui-design`：AI 聊天界面设计（MessageScroller 流式/自动滚动）
- `dev-host-verification`：host readiness / M1 / E2E profile 与可恢复清理
- `team-roles`：常驻团队角色化（DSH 专用；角色分层/命名=角色名/并行上限/测量值班/交接联动）
- `xh-settings-ui-design`：设置区 UI 判据（层×域两层模型 / 内容列 1152px / 计数与徽标量纲 / 字段级编辑闭环 / vendor 优先；写改设置区页或 settings mock 前读）

## Permissions

- **Allowed**：在已批准 PLAN 范围内修改本项目文档、源码和配置；本规则不豁免 workspace 授权与验证流程。
- **Require Approval**：架构级变更（新增模块/通信协议）、破坏式 API 变更、生产部署。

### 提交信息（机读门禁；细则见 `DEV-002` §8.1 与 `scripts/check-commit-msg.mjs`）

- 首行 `<type>(<scope>): <摘要>`。
  `type` ∈ feat|fix|docs|test|chore|refactor|perf|build|ci|style|revert。
  `scope` 如 `cp`/`agent`/`ui`/`runtime`/`l2`/`docs`/`spec`。
  非 merge 必须在首行或 body 引用 `PLAN-####` / `BL-###` / `D-###`。
- **摘要显示宽度 ≤72 列（CJK 记 2 列，约 ≤36 汉字），merge ≤100 列**；首行不带 emoji、不以句号结尾、不以「更新/修改/调整/优化/处理/完善/整理」开头。超过就说明细节该进 body。
- 校验：`mise run check:commit-msg`（**已阻断**，`mise run validate` 的依赖）。 <!-- D-216 -->
  或 `node scripts/check-commit-msg.mjs --file .git/COMMIT_EDITMSG`（hook）/ `--range a..b --enforce`（阻断）。
  可选 hook：`git config core.hooksPath scripts/hooks`。
- **提交原语侧的格式门（守卫⑮ `E_OXFMT_DRIFT`）**：经 `xh-commit.mjs` 提交且 `--path` 含 <!-- task-47 -->
  `packages/ui/` 文件时，只对**该子集**跑 `oxfmt --list-different`（不改写、不查全仓）。
  仓判据是目标树 `packages/ui` 下有 `.oxfmtrc.json(c)`，**不看目录名**；缺配置或 `node_modules` ⇒ skip + NOTE； <!-- task-65 -->
  逃生口 `--no-oxfmt-check --reason` 成对留痕，禁用 env 关。
  **仓根 `scripts/` 不被任何 formatter 管**（2 空格/单引号手写风格），别拿默认 oxfmt 去格式化它（会重排成 4 空格）。
- **合并前必跑 UI 单测**：`cd packages/ui && pnpm exec vitest run`。
  耗时、文件数与用例数**不写死在这里**，以 `mise run test:ui` 的当期输出为准。
  `validate` 的 `test` 依赖 `test:ui`，但 `validate` 极少真跑 ⇒ 红点会被当存量基线长期放过。 <!-- BL-357 -->
  文案判据不必等全量：`mise run lint` 已含 `check:ui-copy` 快档（report-only）。
- **合并分支前先校验分支自身**：`node scripts/check-commit-msg.mjs --range develop..<branch> --enforce`（门禁只看 develop 历史，分支内的超宽/缺引用要到合并后才暴露；白名单规则见 `DEV-002` §8.1）。

## 测试与验证基座

正文以 SSOT 为准；下列文档仅内部工作区可见，公开仓不提供。

- **验证分级**：L0 受影响子集（默认）/ L1 波次（里程碑）/ L2 全量（三触发点：卡面验收、跨层契约合并前、归档/发布前）；host E2E 与浏览器全套恒归 L2。
- **候选与窗口**：`l2-window-protocol.md` §19–§20（八步、I1–I5、窗口冻结 §20.6）。
- **测试超时**：`test-timeout-budget.md`（10/30/120 s；>10 s 须 `timeout-exempt`；`mise run lint:e2e`）。
- **测试成本根因**：`test-suite-cost.md` §1–§7；复用设计 `test-context-reuse-design.md`。
- **dev 热循环/lane 同步**：`dev-hot-loop.md`（§11 有效；§1–§10 已废弃，看 §0 判定表）。 <!-- D-818 -->
- **团队角色/并行度**：`team-roster.md`（工位表 + `infra-N`/`verify`/`research-N`/`lead`）；不设编译位上限。 <!-- D-936 -->
