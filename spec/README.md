# XH SPEC

> 契约状态：`active`  
> 实现状态：`implemented`（本文件只代表 SPEC 治理入口，不代表所有领域契约已经完成）  
> Profile：`governance`  
> Owner：XH 项目维护者  
> 消费者：XH Agent、跨模块实现者、审查者

## 1. 目录角色

`spec/` 保存 XH 长期稳定、可以逐项核对的目标态契约：状态、不变式、边界、失败与降级语义、跨模块通信和消费者映射。
机器可读的 HTTP/事件/schema 契约也归本目录；`docs/` 只保留解释、教程与生成物。

本目录不是：

- 任务状态、审查记录或原始证据；
- 开发者教程和运行命令集合；
- Flyway/SQL schema 或测试正文（HTTP 契约见 `protocol/http/`，持久化契约见 `persistence/`）；
- Roadmap 和未来方向清单。

领域规范冻结后才以 `active` 落盘；根目录只登记领域与治理规则，不创建未冻结的空白契约。

## 2. 目录与状态

### 2.1 目录结构

```text
spec/
|-- README.md            # 治理入口与领域登记
|-- AGENTS.md            # 目录内 Agent 规则
|-- writing-guide.md     # 撰写指南
|-- atom-contract.md     # 权限面原子契约
|-- capability-gate.md   # 工具能力门
|-- config-env-target.md # env 映射与危险默认清单
|-- embedding-provider-contract.md
|-- provider-platform-delta.md
|-- harness-history-delta.md
|-- entity-refs-delta.md
|-- architecture/        # 模块边界、通信、运行拓扑、MVP 实例状态
|-- ui/                  # 交互状态、设计系统、可访问性
|-- agent/               # 执行模型、Context/工具、Agent 绑定与包内模块边界
|-- session/             # Chat Session、ChatRun、MCP session、用户通道
|-- security/            # 认证、授权、审批、能力策略、审计、凭据
|-- workspace/           # 生命周期、Sandbox、Checkpoint、导入、事件
|-- configuration/       # env/config 生效链、provider audit
|-- events/              # 事件 catalog、envelope、subscription 与 fixtures
|-- persistence/         # 表所有权、RLS 目标态与事务边界
|-- files/               # 不可变 blob、逻辑 file 与 typed binding
|-- harness/             # 外部历史只读导入与浏览面
|-- protocol/            # HTTP、事件流、MCP、Provider API
|   `-- http/            # OpenAPI、Problem Details schema 与 HTTP 契约索引
|-- fixtures/            # 跨语言契约样例；改 fixture = 改契约
`-- conformance/         # 跨语言 conformance manifest 与 schema
```

`fixtures/` 现有 `auth-policy/`、`memory/`、`rag/` 与 `xh-variables.json`、`memory-token-estimate.json`、`skill-catalog-render.json`。

### 2.2 状态轴

两条状态轴必须分开写，禁止互相顶替：

| 轴 | 允许值 | 含义 |
|---|---|---|
| 契约状态 | `proposed` / `active` | 规范是否已被接受 |
| 实现状态 | `implemented` / `partial` / `unimplemented` | 代码与运行态完成度 |

- 每份领域契约在开头引用块登记两轴、Owner 与消费者。
- 目录清单和登记表不代表契约已经实现；`proposed` 不得当作运行事实。
- 未冻结的空白契约不得以 `active` 落盘。

## 3. 领域登记

全部领域契约位于本仓库 `A03-xihe`。表内状态是领域登记值；单文件状态、Owner 与消费者明细以该文件开头引用块为准。
`边界/指针` 只写当前领域边界与 canonical 文件。

| 领域 | 契约状态 | 实现状态 | Canonical owner | 消费者 | 边界/指针 |
|---|---|---|---|---|---|
| architecture / communication | proposed | partial | 跨边界 owner | UI、CP、Agent、Runtime | `architecture/communication.md`；模块边界与通信流，运行拓扑见 `architecture/runtime-topology.md` |
| ui interaction | proposed | partial | UI + 跨边界 owner | UI、CP、Agent、Session、Workspace | `ui/interaction-model.md`；全局交互状态、设计系统与无障碍 |
| architecture / UI feature boundaries | proposed | partial | UI owner | Workspace/Chat UI、Sidebar/Auth shell、router、tests | `architecture/ui-feature-boundaries.md`；UI 目录与 feature 依赖方向 |
| agent execution / Context | proposed | partial | Agent owner | Agent、CP、Runtime、UI、Security | `agent/execution.md`、`agent/context-tool.md`；只冻结执行与 Context 边界 |
| agent run guardrails | proposed | partial | Agent owner（索引 owner） | Agent、CP、Runtime、Security、UI | `agent/run-guardrails.md`；只导航风险类别、执行层与 owner |
| session boundaries | proposed | partial | CP/Session owner | UI、CP/Session、Agent、Context、Workspace、Runtime/MCP | `session/chat-session.md`；Chat Session、ChatRun 与 MCP session 分开 |
| session conversation thread (MVP) | active | partial | CP/Session owner | UI、CP thread API、thread 消费方 | `session/conversation-thread.md`；user/agent 两档可读，workspace fail-closed |
| session branch context isolation | active | partial | CP Context/Agent Context owners | CP、Agent、UI | `session/branch-context-isolation.md`、`session/fork-and-branch-actions.md`；分支隔离 |
| authentication / authorization | proposed | partial | Security owner | CP API、UI 登录、Agent/Runtime、MCP 工具门 | `security/authentication.md`、`security/authorization.md`；本地模式为例外 |
| authz atom contract | active | partial | Security owner（CP `policy/`） | CP `policy/`、Flyway 种子、UI `/me/permissions` | `atom-contract.md`；面→action atom→默认授予集与两域求值 |
| agent role/scope binding | proposed | partial | Agent owner | CP、Agent、Runtime、UI 审计 | `agent/role-scope-binding.md`；只写绑定、传播和消费 |
| agent principal / Workspace binding | active | partial | Agent binding owner | CP、Workspace API、Agent、UI | `agent/principal-workspace-binding.md`、`agent/agent-templates.md`；绑定与模板表 |
| capability / approval / audit | proposed | partial | Runtime/Security/CP owners | Runtime、CP、Agent、UI、Audit | `security/capability-boundary.md`、`security/approval.md`、`security/audit.md` |
| credential management | proposed | partial | Security（授权/审计）+ CP ConfigService（存储/密钥） | 授权接入、交付通道、UI、运维轮换 | `security/credential-management.md`；存储、生命周期与轮换 |
| workspace / sandbox / checkpoint | proposed | partial | Workspace/Runtime owners | CP、Runtime、UI、Agent | `workspace/lifecycle.md`；生命周期、sandbox 与 checkpoint |
| execution job / scope / durable continuation | proposed | partial | CP durable-record + Runtime Job owners | CP、Runtime、UI、Agent | `workspace/execution-job.md`；scope、幂等与 continuation |
| workspace / task board | active | unimplemented | CP 任务板 owner | CP 任务板 API、UI 任务板与 SSE 订阅方、Security | `workspace/task-semantics.md`；任务板语义，实现未落 |
| configuration / env | proposed | partial | CP ConfigService owner | CP、Agent、Runtime、UI、Audit | `configuration/env-effective.md`；env 生效链、provider audit 与危险默认清单 |
| telemetry reporting | proposed | partial | XH owner（接收端契约归 A11/TLM） | UI logger、CP、A11/TLM 接收端 | `security/telemetry-reporting.md`；本地 sink 与实例级中继 |
| event contract | active | partial | CP 事件契约 owner | CP、Runtime、Agent、UI、Go/MoonBit conformance lanes | `events/README.md`、`protocol/event-stream.md`；固定 catalog、两通道投递与 AsyncAPI |
| persistence contract | active | partial | CP persistence owner | CP、Java/Go/MoonBit runners | `persistence/README.md`、`fixtures/rag/`；表所有权、RLS 目标态与事务边界 |
| files / blob storage | active | partial | CP files owner | CP、harness、generated | `files/blob-storage.md`；不可变 blob、逻辑 file 与 typed binding |
| protocol | proposed | partial | 对应协议 owners | UI、CP、Agent、Runtime | `protocol/http/README.md`、`protocol/mcp.md`；HTTP 契约正文在 `protocol/http/`，inventory 与生成物在 `docs/api/` |
| protocol / Provider API Type + Connection identity | proposed | partial | CP Provider owner | CP Provider/Models/Lease、UI ProviderHub | `protocol/provider-api-types.md`；connection identity |
| protocol / Embedding provider + CP RAG data plane | proposed | partial | CP Provider owner | CP RAG/embedding、UI KnowledgeBase | `embedding-provider-contract.md`；profile/lease 留在 CP |

## 4. Agent 读取规则

Agent 处理 XH 任务时：

1. 先读取本文件，确认任务对应的领域与状态。
2. 只加载与当前任务相关的 `active` 或 `proposed` 规范，不默认加载整个目录。
3. 读取 `proposed` 规范时，同时读取实现状态与 owner；不得把目标态当成当前运行事实。
4. 发现 `AGENTS.md`、代码、OpenAPI、证据与规范冲突时，报告冲突并交由 owner 解决，不能静默选择。
5. 可以提出规范写回建议，但不得根据运行结果自动改写 `active` SPEC。

`AGENTS.md` 负责 Agent 的工作规则；本目录负责 XH 的领域契约。HTTP route/schema 以 OpenAPI 和 route inventory 为准，事件 wire schema 以对应事件 schema 为准。

## 5. Spec Impact 与同步

每个契约变更必须声明 Spec Impact：

| 值 | 含义 |
|---|---|
| `none` | 已确认不影响根级 SPEC |
| `read` | 消费现有 SPEC，但不改变契约 |
| `create` | 创建新的根级 SPEC 或治理入口 |
| `update` | 更新现有契约 |

契约、代码、DEV 摘要、OpenAPI/事件 schema 和测试必须在同一变更内同步。
规范语义变化直接改写为当前契约，不并存两套正文。

## 6. 文档分工

| 位置 | 权威内容 |
|---|---|
| `spec/` | 长期稳定的领域契约 |
| `docs/i18n/*/DEV-*` | 架构解释、实现导航、运行命令、排错和示例 |
| `spec/protocol/http/openapi.yaml` | HTTP route、schema、错误响应 |
| SQL/Flyway/代码 | 各自的实现和持久化事实 |

DEV 文档可以指向本目录，但不能复制另一份冲突的契约正文。

## 7. 写作规则

中文为主，代码符号、route、event、字段名、状态值和协议关键字保留英文。
语言、profile、Mermaid、ASCII、状态、证据与可读性规则见 [`writing-guide.md`](writing-guide.md)。

本目录采用 Agent/GitHub-only，不进入 A03 文档站渲染；DEV-030 和文档索引只提供导航。

## 8. 决策小节

跨领域的取舍写在所属领域 SPEC 文件里，不新建决策目录，也不引入决策编号。
每个 SPEC 文件至多一个 `## 决策` 节；没有决策的文件不写空节。

### 8.1 形态

每条决策是一个 `### <English slug>` 子标题，标题英文、正文中文；`### Tier removal` 生成 `#tier-removal`。
CJK 标题的锚点会被百分号编码（如 `#%E4%BC%9A%E8%AF%9D`），既不可手写也不可读，因此标题必须用英文 slug。

### 8.2 每条固定四段

四段按下列顺序写，缺一段即视为未完成；段名就是列表条目前缀（`- 裁定：` 等）。

| 段 | 必答内容 | 不允许 |
|---|---|---|
| 裁定 | 一句话结论，可被单独引用 | 只描述现象、不给结论 |
| 边界 | 适用面与明确不适用的面 | 写「视情况而定」 |
| 反例 | 什么情况判违规，可被测试或审查复现 | 只写正例、不给反例 |
| 被否掉的替代方案 | 一句方案 + 一句否决理由 | 只写「已评估」 |

四段是判据，不是摘要。字段、route、schema 仍以 OpenAPI、Flyway 和事件 schema 为准。

### 8.3 锚点唯一

- 同一文件内 `###` 标题不得重复：重复会生成 `#x-1` 这类不稳定锚点，外部引用随即漂移。
- 改决策小节标题是破坏性变更：必须同批改全部引用方，提交信息不得写成「纯文案调整」。
- 反例：只改标题不改引用，会留下指向不存在锚点的链接。

### 8.4 引用

- 引用具体决策时必须带锚点：`[Stable external identity](../../spec/files/blob-storage.md#stable-external-identity)`。
- `../../spec/<domain>/<file>.md` 是从 `spec/<domain>/` 回到 `spec/` 的写法；只指整篇文件才省略锚点。
- 锚点可解析性由 `cd A03-xihe && mise run lint:links` 校验（已启用 `--resolve-anchors`）。

### 8.5 与其他规则的关系

- 决策小节不改变 §2 的双轴状态：契约状态与实现状态仍各自独立登记。
- 公开面（`spec/`、`docs/`、`AGENTS.md`）正文不写内部编号（决策、任务卡、backlog 的前缀加序号形式）。
