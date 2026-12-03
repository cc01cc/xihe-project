# XH SPEC

> 契约状态：`active`  
> 实现状态：`implemented`（本文件只代表 SPEC 治理入口，不代表所有领域契约已经完成）  
> Profile：`governance`  
> Owner：XH 项目维护者  
> 消费者：XH Agent、后续 PLAN、跨模块实现者、审查者  
> 来源：PLAN-0383

## 1. 目录角色

`spec/` 保存 XH 跨 PLAN、可长期复用、可以逐项核对的目标态契约：状态、不变式、边界、失败/降级语义、跨模块通信和消费者映射。
机器可读的 HTTP/事件/schema 契约也归本目录；`docs/` 只保留解释、教程、生成物和历史。

本目录不是：

- PLAN 任务状态、审查记录或原始 evidence；
- 开发者教程和运行命令集合；
- Flyway/SQL schema 或测试正文（HTTP 契约见 `protocol/http/`，持久化契约见 `persistence/`）；
- Roadmap 和未来方向清单。

具体领域规范必须由独立子 PLAN 冻结后再晋升。当前根目录先登记领域和治理规则，不创建未冻结的空白 active 契约。

## 2. 领域目录

```text
spec/
|-- README.md
|-- writing-guide.md
|-- architecture/       # 模块边界、通信、运行拓扑
|-- ui/                  # 交互状态、设计系统、可访问性
|-- agent/               # 执行模型、Context/工具、Agent 绑定、包内模块边界
|-- session/             # Chat Session、ChatRun、MCP session
|-- security/            # 认证、授权、审批、能力策略、审计
|-- workspace/           # 生命周期、Sandbox、Checkpoint、导入、事件
|-- configuration/       # env/config 生效链和凭证
|-- events/              # 语言无关事件 catalog、envelope、subscription、action 与 fixtures
|-- fixtures/            # 跨语言契约样例：被两侧测试共读的 JSON 样例表；**改 fixture = 改契约**（现有：`memory-token-estimate.json`；`xh-variables.json`；`auth-policy/`；`rag/`）
|-- persistence/         # 表所有权、迁移哈希、workspace scope、RLS 目标态与事务边界
|-- files/               # CP 不可变 blob、逻辑 file、typed binding 与 GC 语义
|-- protocol/            # HTTP、事件流、MCP、内部消息
|   `-- http/  # OpenAPI、Problem Details schema 与 HTTP 契约索引
`-- data/                # 领域对象、事件、读模型、账本边界
```

目录清单不等于领域契约已经实现。状态轴必须分开：

| 状态 | 允许值 | 含义 |
|---|---|---|
| 契约状态 | `proposed` / `active` / `superseded` | 规范是否已经接受 |
| 实现状态 | `implemented` / `partial` / `unimplemented` | 当前代码和运行态完成度 |
| 目录状态 | `not-started` | 该领域尚未开始实施，不是契约状态 |

## 3. 当前领域登记

| 领域 | 契约状态 | 实现状态 | Canonical owner | 消费者 | 所在仓库 | 承接关系 |
|---|---|---|---|---|---|---|
| architecture / communication | proposed | partial | 跨边界 owner | UI、CP、Agent、Runtime | A03-xihe | PLAN-0385；Session 派生状态 SSE extension 顺序承接至 PLAN-0408；Runtime 运行拓扑见 `architecture/runtime-topology.md` |
| ui interaction | proposed | partial | UI + 跨边界 owner | UI、CP、Agent、Session、Workspace | A03-xihe | PLAN-0388；PLAN-0384 仅负责 feature flow |
| architecture / UI feature boundaries | proposed | partial | UI owner | Workspace/Chat UI、Sidebar/Auth shell、router、tests | A03-xihe | PLAN-0472；Chat UI/ChatStore belongs to Workspace; Session/CP canonical unchanged |
| agent execution / Context | proposed | partial | Agent owner | Agent、CP、Runtime、UI、Security | A03-xihe | PLAN-0387；PLAN-0381/0382 局部规范状态见其文件级消费者/来源字段 |
| agent run guardrails（总览索引） | proposed | partial | Agent owner（索引 owner，不裁决跨域规则） | Agent、CP、Runtime、Security、UI、后续 XH PLAN | A03-xihe | PLAN-0429；只导航风险类别/执行层/实现状态，领域细则仍归各 owner SPEC |
| session boundaries | proposed | partial | CP/Session owner | UI、CP/Session、Agent、Context、Workspace、Runtime/MCP | A03-xihe | PLAN-0387；Chat Session、ChatRun 与 MCP session 分开；fork/branch actions 见 PLAN-0409；派生协作 Inbox 见 PLAN-0408；Ledger 根行由 PLAN-0467 退役 |
| session conversation thread (MVP) | active | partial | CP/Session owner | UI（后续）、CP thread API、PLAN-0647 | A03-xihe | PLAN-0646 MVP（2026-11-08）：V144 `conversation_threads` + `sessions.conversation_thread_id`（可空）；`user`/`agent` 两档可读、`workspace` fail-closed（V4/V5 延后）；clean-slate `NOT NULL/RESTRICT` 对 MVP 记为 `superseded` |
| session branch context isolation | active | partial | CP Context + Agent Context owners | CP Chat/EventStore/Context、Agent Context、UI | A03-xihe | PLAN-0410；V43 数据面已实现并承接 child `session.forked` seed consumer（T3.6），公开 branch selector、fork action 与浏览器验收由 PLAN-0409 消费；不覆盖 PLAN-0387 的 Session 生命周期 SPEC |
| authentication / authorization | proposed | partial | Security owner | Authentication：CP API、UI 登录、Agent/Runtime 内部客户端；Authorization：CP policy、Workspace API、MCP 工具门、UI 结果 | A03-xihe | PLAN-0386；PLAN-0526 本地模式例外；PLAN-0537 模块认证矩阵与 `mcp-session-id` 退役；principal/role/scope 归 Security |
| **authz atom contract（权限面原子契约）** | **active** | partial | **Security owner（CP `policy/`）** | CP `PermissionAtomCatalog`/`AuthzContext`/`RequesterAuthority`/`SystemAccessRoleCatalog`、Flyway 种子、UI `/me/permissions` | A03-xihe | **PLAN-0651**：`atom-contract.md`；冻结「面→action atom→默认授予集」、两域求值、唯一隐含、种子两段回填与审查判据（V1/V15）；P0 原子 M1 落地、P1 原子 M2 落地 |
| agent role/scope binding | proposed | partial | Agent owner | CP、Agent、Runtime、UI 审计 | A03-xihe | PLAN-0387；只写绑定、传播和消费，不复制授权模型 |
| agent principal / Workspace binding | active | partial | Agent binding owner（PLAN-0374；Security canonical 归 PLAN-0407） | CP authorization/session/MCP、Workspace Agent API、Agent、UI Agent 管理与 Session 选择 | A03-xihe | PLAN-0374 principal/Workspace binding、template CRUD/form 与 V5/V6/V7 已完成；fork 创建归 PLAN-0409/0410；Agent 铸造与多层审批后置 |
| capability / approval / audit | proposed | partial | Runtime/Security/CP owners | Capability：Runtime、CP、UI；Approval：CP、Agent、UI、Audit；Audit：CP、授权/审批调用方 | A03-xihe | PLAN-0386/0389；能力策略、审批、审计分别建模 |
| credential management | proposed | partial | Security（授权/审计）+ CP ConfigService（存储/密钥） | 0496 授权接入与 API、0497 交付通道、0498 UI、运维轮换 | A03-xihe | PLAN-0495；存储/生命周期/轮换已实现（M1–M3）；交付与用户 API 归 0496/0497，UI 归 0498；`security/credential-management.md` |
| workspace / sandbox / checkpoint | proposed | partial | Workspace/Runtime owners | CP、Runtime、UI、Agent | A03-xihe | PLAN-0389 |
| execution job / scope / durable continuation | proposed | partial | CP durable-record + Runtime Job owners | CP Job API/durable record、Runtime Job backend、UI、Agent | A03-xihe | PLAN-0390; backend adapters PLAN-0392–0395; Workspace release PLAN-0391 |
| workspace / task board（G6） | active | unimplemented | CP 任务板 owner（PLAN-0686） | CP 任务板 API/durable record、UI 任务板与 SSE 订阅方、Security（`WORKSPACE_TASK_READ`/`WORKSPACE_TASK_WRITE` 原子与默认集） | A03-xihe | PLAN-0686；`workspace/task-semantics.md`；契约随 M0 T0.3 冻结，实现与 V134 建表待落（需 PLAN-0689 V133 先行） |
| configuration / env | proposed | partial | CP ConfigService owner | CP、Agent、Runtime、UI、Audit | A03-xihe | PLAN-0389；以现行配置模型整合历史来源；env 危险默认清单见 `config-env-target.md` §6 |
| telemetry reporting | proposed | partial | XH owner（接收端契约归 A11/TLM） | UI logger、CP、A11/TLM 接收端 | A03-xihe | PLAN-0522、PLAN-0527；上游接收契约为 A11 PLAN-0521；`security/telemetry-reporting.md` |
| event contract | active | partial | CP 事件契约 owner | CP、Runtime、Agent、UI、Go/MoonBit conformance lanes | A03-xihe | `events/README.md`；固定 catalog、两通道投递、AsyncAPI 与 JSON Schema |
| persistence contract | active | partial | CP persistence owner | CP、Java/Go/MoonBit runners | A03-xihe | task-1758；manifest、118 表、224 迁移哈希、RLS 与 RAG fixtures |
| files / blob storage | active | partial | CP files owner | CP、harness、generated | A03-xihe | FILE-001 |
| protocol | proposed | partial | 对应协议 owners | UI、CP、Agent、Runtime | A03-xihe | PLAN-0385；HTTP 契约正文在 `protocol/http/`，inventory 与生成物留在 `docs/api/` |
| protocol / Provider API Type + Connection identity | proposed | partial | CP Provider owner | CP Provider/Models/Lease、UI ProviderHub | A03-xihe | PLAN-0438 completed at 692b89fb; PLAN-0439 active writer; downstream PLAN-0485/0416 consume by sequential handoff; `protocol/provider-api-types.md` |
| protocol / Embedding provider + CP RAG data plane | proposed | partial | CP Provider owner | CP RAG data plane、CP embedding dispatch、UI KnowledgeBase/EmbeddingSettings | A03-xihe | task-1728/1729/1736；profile/lease 留在 CP，Chat 只向 Agent 传 `rag_context`；见 `embedding-provider-contract.md` |
| Operation Ledger data model | superseded | retired | replaced by ChatRun/MCP/Workspace Job/Approval owners | historical consumers only | A03-xihe | PLAN-0467 / V56；参见 retired SPEC 与 migration/recovery evidence |

## 4. Agent 读取规则

Agent 处理 XH 任务时：

1. 先读取本文件，确认任务对应的领域和状态。
2. 只加载与当前任务相关的 active/proposed 规范，不默认加载整个目录。
3. 读取 `proposed` 规范时，必须同时读取实现状态、owner 和承接 PLAN；不得把目标态当成当前运行事实。
4. 发现 `AGENTS.md`、代码、OpenAPI、evidence 与规范冲突时，必须报告冲突并交由 PLAN/owner 解决，不能静默选择。
5. Agent 可以提出规范写回建议，但不得根据运行结果自动改写 active SPEC。

`AGENTS.md` 负责 Agent 的工作规则；本目录负责 XH 的领域契约。HTTP route/schema 以 OpenAPI 和 route inventory 为准，事件 wire schema 以对应事件 schema 为准。

## 4.1 当前领域草案

PLAN-0385 已建立第一批架构/通信/事件/账本草案。它们仍为 `proposed`，必须完成真实消费者、schema、错误/重试、幂等和 evidence 验证后才可转为 `active`。其中 Session 派生 child-terminal refresh hint 由 PLAN-0408 顺序承接 event-stream root SPEC 扩展；其余 0385 文件仍由原 owner 管理：

- [模块边界](architecture/module-boundaries.md)
- [模块通信](architecture/communication.md)
- [Runtime 运行拓扑](architecture/runtime-topology.md)
- [事件契约](events/README.md)
- [持久化契约](persistence/README.md)
- [HTTP Contract](protocol/http/README.md)
- [事件流](protocol/event-stream.md)
- [MCP 通信边界](protocol/mcp.md)
- [Provider API Types / Connection identity](protocol/provider-api-types.md) (PLAN-0439 handoff from PLAN-0438; proposed/partial)
- [Embedding provider / CP RAG data plane](embedding-provider-contract.md) (task-1728/1729; proposed/partial)
- [Operation Ledger (superseded by PLAN-0467)](data/operation-ledger.md)

PLAN-0472 建立 UI 内部 feature module boundaries proposed 草案；Chat UI/ChatStore 归 Workspace Chat 子能力，Session/CP canonical owner 保持；只定义 UI code owner、目录组织和 feature dependency direction，不改 route/API/SSE/wire contract：

- [UI Feature Boundaries](architecture/ui-feature-boundaries.md)

PLAN-0386 已建立 Security proposed 草案；当前 User/JWT/USER-ADMIN 实现与 DEV-032 的 independent Agent principal 目标仍存在 gap，未标记 active：

- [身份认证](security/authentication.md)
- [Principal、Workspace Scope 与资源归属](security/principal-workspace-scope.md)
- [授权模型](security/authorization.md)
- [执行能力边界](security/capability-boundary.md)
- [审批契约](security/approval.md)
- [安全审计](security/audit.md)

PLAN-0387 已建立 Agent/Session proposed 草案；它们只冻结执行、绑定传播、Context 消费和生命周期边界，不替代 Security、OpenAPI、Flyway 或 PLAN-0381/0382 未冻结字段：

- [Agent 执行模型](agent/execution.md)
- [Agent role/scope 绑定与传播](agent/role-scope-binding.md)
- [Agent Context 与 Tool 边界](agent/context-tool.md)
- [Chat Session 生命周期](session/chat-session.md)
- [ChatRun 与 Session Follow-up/Guidance 生命周期](session/chat-run-operation.md)
- [Runtime MCP Session 生命周期](session/mcp-session.md)

PLAN-0429 建立 Agent Run 护栏的跨域总览索引（风险类别、执行层、canonical owner 与实现状态导航；不复制领域细则、不新建策略裁决点，缺口盘点与 backlog 去向以 XH 台账为准）：

- [Agent Run 护栏总览](agent/run-guardrails.md)

PLAN-0528 冻结的 Run Guidance CP wire/durable 契约已实现（V77 `chat_run_guidance`；route/状态机/字段），并于 2026-10-22 并入 `session/chat-run-operation.md` 的 `## Run Guidance` 唯一 owner；`cp-guidance-contract.md` 保留为历史指针，不再承载正文：

- [CP Run Guidance 契约（历史指针）](cp-guidance-contract.md) (PLAN-0528；superseded by `session/chat-run-operation.md`)

PLAN-0408 建立 parent Session 派生 child terminal Inbox 的独立生命周期规范；不修改 PLAN-0387 的 Session 生命周期规范：

- [派生协作 Inbox 生命周期](session/derived-collaboration-inbox.md)

PLAN-0374 冻结 Agent principal 与 Workspace 绑定契约（V42 schema、Session admission、管理 API/UI 波次已实现；fork 创建归 PLAN-0409、`agent-templates` 写入授权归 T3.1b、模板/角色表单归 T3.3；Security principal/grant canonical 归 PLAN-0407）：

- [Agent principal 与 Workspace 绑定](agent/principal-workspace-binding.md)

PLAN-0473 冻结 Agent 包内模块结构规范（`api/` 域分组、`app_state` 共享单例、`agent_runner/tool_adapter` 与 `graph_builder` 框架细节归属、依赖方向与运行行为不变量；2026-10-10 实施完成并归档，`active/implemented`）：

- [Agent 模块边界与目录规范](agent/agent-module-boundaries.md)

PLAN-0409 冻结跨 Session fork 与同 Session branch actions；child fork seed 消费由 PLAN-0410 独占维护：

- [Session Fork 与 Branch Actions](session/fork-and-branch-actions.md)

PLAN-0410 拥有 Session branch-aware Context 契约、分支祖先路径、Run cursor、EventStore 投影读模型与 compaction/prune 隔离，并承接 child `session.forked` seed 的 CP/Agent 消费；用户可见 fork/branch API 与浏览器验收由 PLAN-0409 承接：

- [Session 分支上下文隔离](session/branch-context-isolation.md)

PLAN-0388 已建立 UI interaction/design/accessibility proposed 草案；它们只定义全局交互状态、设计系统和无障碍规则，不复制 OpenAPI/SSE schema 或 feature flow：

- [UI 交互模型](ui/interaction-model.md)
- [UI 设计系统与状态表现](ui/design-system.md)
- [UI 无障碍与键盘契约](ui/accessibility.md)

PLAN-0389 已建立 Workspace/Configuration proposed 草案；Workspace logical resource、execution binding、storage/checkpoint、import/events 和进程可见配置来源保持分层：

- [Workspace 生命周期与绑定](workspace/lifecycle.md)
- [Execution Job scope 与 durable continuation](workspace/execution-job.md)
- [Sandbox backend 与 capability](workspace/sandbox-backend.md)
- [Workspace Storage 与 Checkpoint slice](workspace/storage-checkpoint.md)
- [Workspace Import、Copy、Direct Attach 与 Reuse](workspace/import.md)
- [Workspace 文件事件](workspace/events.md)
- [配置 Effective Source 与进程可见性](configuration/env-effective.md)
- [Provider audit 配置](configuration/provider-audit.md)

PLAN-0495 建立凭据管理 proposed 草案（存储、生命周期与轮换；用户管理 API、交付通道与 UI 分别归 PLAN-0496/0497/0498）：

- [凭据管理](security/credential-management.md)

task-1715 建立入站 webhook 契约（endpoint 鉴权、重放/幂等、大小与速率、Action 边界）：

- [入站 Webhook](security/webhook.md)

PLAN-0522 建立前端遥测上报与中央中继 proposed 草案（本地 sink 与实例级中继边界；接收端契约与 wire 归 A11 PLAN-0521）：

- [遥测上报与中央中继](security/telemetry-reporting.md)

## 5. Spec Impact 与写回

每个 XH PLAN 必须声明 Spec Impact：

| 值 | 含义 |
|---|---|
| `none` | 已确认不影响根级 SPEC |
| `read` | 消费现有 SPEC，但不改变契约 |
| `create` | 创建新的根级 SPEC 或治理入口 |
| `update` | 更新现有契约 |
| `supersede` | 用新契约替代旧契约 |

契约、代码、DEV 摘要、OpenAPI/事件 schema 和测试必须在同一变更波次同步。一个根级 SPEC 文件同一时间只能由一个 active 承接体承接（XH：Lead 派发并含验收口径的 task 卡，或用户明确要求的 PLAN——2026-11-13 起 task 卡与 PLAN 同等资格；其他项目仍以 PLAN 为准）；非承接体只能在自己的 `spec/` 中提出草案。

`one/plans/` 与 `A03-xihe/` 是独立 Git 仓库。两边的提交、HEAD、工作区状态和 evidence 分别记录，不能用 one 的 PLAN 提交代表 A03 文档已落地。

## 6. 文档分工

| 位置 | 权威内容 |
|---|---|
| `spec/` | 跨 PLAN 的稳定领域契约 |
| `docs/i18n/*/DEV-*` | 架构解释、实现导航、运行命令、排错和示例 |
| `spec/protocol/http/openapi.yaml` | HTTP route、schema、错误响应 |
| SQL/Flyway/代码 | 各自的实现和持久化事实 |
| PLAN `spec/` | 当前变更的目标态草案和验收细节 |
| PLAN `evidence/` / `internal/` | 实测事实和历史资料 |

DEV 文档可以指向本目录，但不能复制另一份冲突的契约正文。归档 PLAN 保持只读；旧语义通过 supersede 和来源记录追溯。

## 7. 写作规则

中文为主，代码符号、route、event、字段名、状态值和协议关键字保留英文。详细语言、profile、Mermaid、ASCII、状态、证据和可读性规则见 [`writing-guide.md`](writing-guide.md)。

本目录 v1 采用 Agent/GitHub-only，不进入 A03 文档站渲染；DEV-030 和文档索引只提供导航。

## 8. 决策小节

跨 PLAN 的取舍写在所属领域 SPEC 文件里，不新建决策目录，也不引入新的决策编号。
每个 SPEC 文件至多一个 `## 决策` 节；没有决策的文件不写空节。

### 8.1 形态

每条决策是一个 `### <English slug>` 子标题，标题英文、正文中文：

```text
## 决策

### Tier removal

- 裁定：会话不再携带权限档位快照，能力改为每次 run 解析。
- 边界：只覆盖会话档位；工作区策略与实例角色不在此条。
- 反例：仍有代码从会话行读档位并据此放行，即判违规。
- 被否掉的替代方案：保留快照并加版本号。否，因为版本号只延迟而不消除双真相。
```

标题必须用英文 slug（小写、连字符分词，`### Tier removal` 生成 `#tier-removal`）。
理由：CJK 标题的锚点会被百分号编码（如 `#%E4%BC%9A%E8%AF%9D`），既不可手写也不可读。

### 8.2 每条固定四段

四段按下列顺序写，缺一段即视为未完成；段名就是列表条目前缀（`- 裁定：` 等）。

| 段 | 必答内容 | 不允许 |
|---|---|---|
| 裁定 | 一句话结论，可被单独引用 | 只描述现象、不给结论 |
| 边界 | 适用面与明确不适用的面 | 写「视情况而定」 |
| 反例 | 什么情况判违规，可被测试或审查复现 | 只写正例、不给反例 |
| 被否掉的替代方案 | 一句方案 + 一句否决理由 | 只写「已评估」 |

四段是判据，不是摘要。具体字段、route、schema 仍以 OpenAPI、Flyway 和事件 schema 为准。

### 8.3 锚点唯一且即契约

- 同一文件内 `###` 标题不得重复：重复会让渲染器生成 `#x-1` 这类不稳定锚点，外部引用随即漂移。
- 改决策小节标题 = 破坏性变更：必须同批改全部引用方，提交信息不得写成「纯文案调整」。
- 反例：只改标题不改引用，全仓留下指向不存在锚点的链接；这属破坏性变更漏改，不是笔误。

### 8.4 引用与退役

- 引用到具体决策时必须带锚点：`[Tier removal](../../spec/session/chat-session.md#tier-removal)`。
- `../../spec/<domain>/<file>.md` 是从 `spec/<domain>/` 出发回到 `spec/` 的写法；只指整篇文件才省略锚点。
- 退役沿用 `superseded_by: <路径>`（frontmatter 或节首），保留原标题与锚点，正文首行写去向。
- 退役不引入新编号，也不把旧标题改写成「已废弃」，否则所有外部锚点同时失效。

### 8.5 与其他规则的关系

- 决策小节不改变 §2 的双轴状态：契约状态与实现状态仍各自独立登记。
- 公开面（`spec/`、`docs/`、`AGENTS.md`）正文不写 `D-` / `task-` / `BL-` 编号；
  台账编号与「文件#锚点」的对应只保留在 `internal/` 的 crosswalk。
- `spec/protocol/http/openapi.yaml` 的 `description` 内仍有存量编号，其处置单独裁定，不在本规范范围内。
- 锚点可解析性由 `cd A03-xihe && mise run lint:links` 校验（已启用 `--resolve-anchors`）：
  锚点写错或改标题未改引用即红。
