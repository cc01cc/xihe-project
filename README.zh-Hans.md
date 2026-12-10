[English](README.md)

# 羲和 — 通用 Agent 多主体协作平台

**羲和，观天以授时，御日以成序。** 人与 Agent 各展所长，协力而行。

> **开发状态：** 项目仍在积极开发，API 与数据结构可能变化，不建议用于生产环境。

本文件是**中文仓库入口**，面向克隆本仓的开发者；文档站入口见
[DEV-028](docs/i18n/zh-Hans/DEV-028-project-overview.md)，全量导航见
[INDEX.md](docs/i18n/zh-Hans/INDEX.md)。

## 1. 最短启动路径

```bash
mise install          # 安装固定工具链
mise run setup        # 安装各模块依赖
mise run dev          # 起日常 host 开发栈
```

`.env`、`.env.dev`、`.env.test`、`.env.prod` 已作为安全基线入库，**无需复制模板**；个人凭据只写入 gitignored 的 `.env.local`。

Docker 里**只有 PostgreSQL**；Control Plane、Agent、Runtime、UI 由 mise 作为原生进程启动。
UI 默认端口 `12630`（stack-1），并行多栈见
[DEV-002 §3.5](docs/i18n/zh-Hans/DEV-002-developer-guide.md)「多栈并行」。
全容器 Compose 入口已退役（2026-10-07 冻结），日常只走 `mise run dev`。

启动后按需执行，`mise run dev` 不会自动做这几件事：

```bash
mise run dev:import-config     # 导入非密钥配置
mise run xihe -- provider add <provider> --scope USER --label <label>  # 创建 Provider Connection
mise run reset-admin                # 本地重置开发管理员密码（输出勿入库）
```

首跑判据（空白实例 → 首条回复）见 [DEV-033](docs/i18n/zh-Hans/DEV-033-first-run-gold-path.md)。
**首用支持默认种子工作区与预置 Agent**（`FirstRunContentSeeder`）：启用首次启动种子后会自动准备默认工作区与预置主体，也可通过 `direct_attach` 随时挂载额外本地目录。

**安装包源码在 `packages/pkg`**：`build-installer.mjs --stage-only` 生成可运行安装 stage，
`makensis` 可用时 `build-installer.mjs` 生成 NSIS 安装器；`launcher.mjs` 是开发/冒烟用 supervisor。
产物落 `.tmp/pkg/`（gitignored）。构建前置与已验证的首启边界见
[DEV-002 §3.6 / Mode E](docs/i18n/zh-Hans/DEV-002-developer-guide.md)。

需要 CLI 命令、单仓运行或端口/多栈细节时，见
[DEV-002 开发者指南](docs/i18n/zh-Hans/DEV-002-developer-guide.md)。

## 2. 架构

UI 与 Agent 是两个独立操作主体。Control Plane（CP）统一承担路由、权限、审计与 LLM 出网；
Runtime 提供工作区的进程与文件执行能力，隔离程度取决于具体执行后端。

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart LR
  subgraph Actors["操作主体"]
    UI["UI<br/>参考实现：Vue 3 · TypeScript"]
    AGENT["Agent<br/>参考实现：Python · LangChain"]
  end

  subgraph Management["Control Plane<br/>参考实现：Java · Spring Boot"]
    CP["身份·权限·审计<br/>MCP 反向代理<br/>LLM 代发"]
  end

  subgraph Infra["基础设施"]
    RUNTIME["Runtime<br/>参考实现：Rust · Sandbox"]
    DB[("PostgreSQL<br/>17 + pgvector")]
  end

  LLM["LLM Providers<br/>外部模型服务"]

  UI <-->|"chat POST / SSE 事件"| CP
  AGENT <-->|"Agent 请求 / SSE 流"| CP
  AGENT -->|"MCP Streamable HTTP"| CP
  CP -->|"MCP 反向代理 / REST"| RUNTIME
  CP -->|"状态 / 审计"| DB
  CP -->|"LLM 代发"| LLM

  classDef ui fill:#dbeafe,stroke:#2563eb,color:#172554,stroke-width:2px
  classDef agent fill:#f3e8ff,stroke:#9333ea,color:#3b0764,stroke-width:2px
  classDef control fill:#fef3c7,stroke:#d97706,color:#451a03,stroke-width:2px
  classDef runtime fill:#dcfce7,stroke:#16a34a,color:#052e16,stroke-width:2px
  classDef data fill:#e2e8f0,stroke:#475569,color:#0f172a,stroke-width:2px
  classDef external fill:#ffe4e6,stroke:#e11d48,color:#4c0519,stroke-width:2px

  class UI ui
  class AGENT agent
  class CP control
  class RUNTIME runtime
  class DB data
  class LLM external
```

图中从左到右依次是操作主体、控制面、基础设施；
LLM Providers 是外部服务，经 CP 代发。
聊天请求与 SSE 事件是两个方向的独立 HTTP 通道；工具调用经 CP 的 MCP 反向代理。

图中展示的是当前参考装配，不是语言约束。
语言无关契约位于 `spec/`（HTTP、事件、持久化与夹具）；任何满足契约的实现都可以装配到对应模块位。
Java + Spring Boot 是当前 Control Plane 的参考实现；
Go 与 MoonBit 的 Control Plane 实现是仍在推进中的部分研究轨，不是生产等价替代。
下表中 UI、Agent、Runtime 的技术栈同样描述当前参考实现。
这里的可替换性只指实现语言；本阶段持久化契约仍是 PostgreSQL + pgvector，
不表示数据库可以无成本替换。

**LLM 出口已收敛为 CP 代发**：Agent 负责按 apiType 渲染请求体，经 CP 的 `/internal/v1/llm/dispatch`
转发到 provider；provider 凭据与 base URL 不下发到 Agent。CP 对转发 body 只读，不注入字段。

具体协议与模块边界见
[DEV-001](docs/i18n/zh-Hans/DEV-001-system-architecture.md) 与
[DEV-014](docs/i18n/zh-Hans/DEV-014-control-plane-architecture.md)。

## 3. 模块与参考技术栈

| 模块 | 职责 | 当前参考技术 |
|---|---|---|
| UI | 人类交互入口 | Vue 3、TypeScript、Vite、Pinia、Tailwind CSS |
| Agent | LLM 编排与工具选择 | Python、FastAPI、LangChain、LangGraph |
| Control Plane | 认证、路由、权限、审计 | Java、Spring Boot（参考实现）；Go、MoonBit 为部分研究轨 |
| Runtime | 隔离工作区与进程执行 | Rust、rmcp、Axum |
| 数据层 | 持久化与向量检索 | PostgreSQL、pgvector |
| 开发工具 | 构建与本地编排 | Node.js、pnpm、Maven、uv、mise、Docker |

具体版本只以各包 manifest 为准：`packages/ui/package.json`、`packages/agent/pyproject.toml`、
`packages/control-plane/pom.xml`、`packages/control-plane-go/go.mod`、
`packages/control-plane-moonbit/moon.mod`、`packages/runtime/Cargo.toml`；本文件不抄版本号（历史多次漂在这里）。
固定工具链见 `mise.toml` 与 `packages/runtime/rust-toolchain.toml`。

## 4. 功能状态

进度只有四态：可用 / 有限制 / 进行中 / 冻结。
本表只按能力域给结论；逐项表号、错误码、验收证据与完整边界在领域文档维护，不在这里复述。

| 能力域 | 状态 | 现在可用 | 主要边界 | 详见 |
|---|---|---|---|---|
| 会话与多主体协作 | 有限制 | 多会话管理、消息归因、参与者与 `@` 提及、Judge、子会话委派、按 Agent 会话授予 | 委派不跨工作区/实例 | DEV-017、DEV-039 |
| 权限、审批与审计 | 可用 | JWT 多用户认证、Agent principal 身份与归属、默认 deny、allow/ask/deny、会话授予、checkpoint 与 revert | 创建、绑定、使用三段独立授权 | DEV-024、DEV-037、DEV-040 |
| 模型出口、工具与流式 | 有限制 | CP 代发、请求模板、MCP / 工具 / Skill / 凭据的会话授予、MCP 反代、SSE | 每会话单一 `workingRoot`，不按根多选 | DEV-013 §2.3、DEV-016 |
| 上下文与 Agent 能力 | 有限制 | 每 Run 冻结 Skill 目录并与 `skill_read` 同层、memory 槽位、嵌套 AGENTS.md JIT | memory 无向量检索；`toolMode=none` 同时抑制目录与 `skill_read` | DEV-013、DEV-017 |
| 工作区执行 | 有限制 | `direct_attach` + `windows-mxc` 或 `windows-host` | Docker 后端完全冻结；`windows-host` 只做路径守卫，不是进程沙盒 | DEV-018、DEV-031 |
| 文件、知识与多模态 | 有限制 | 图片上传、PDF 预览与文本提取、语音 I/O、RAG、Markdown + KaTeX | 未集成 Mermaid 与 OCR；单一 `workingRoot`；RAG 需 embedding profile | USER-001、DEV-010、DEV-018 |
| UI 与本地化 | 可用 | 三主题、zh-Hans / en 双语、工作区多标签 dock | 布局仅存 localStorage，无服务端持久化 | DEV-010、DEV-011 |
| 开发、测试与分发 | 进行中 | `mise run dev`、`xihe` CLI、`validate` 与 `validate:full` | 从 `packages/pkg` 构建安装包；NSIS 壳未验证 | DEV-002、DEV-033 |

## 5. 测试

实施期先跑受影响子集（L0；完整口径见 DEV-002 §5）：

```bash
mise run test:ui:changed      # 按 git diff 选跑相关 UI 单测
# 按改动模块补跑 test:agent / test:cp / test:runtime
```

收尾和里程碑（L1/L2，跑前在任务记录写明触发点）：

```bash
mise run validate             # 收尾聚合门（lint、类型、构建、测试与夹具自测）
mise run validate:full        # validate + test:runtime + test:integration（不含 E2E）
mise run test:e2e:fixtures    # e2e 夹具自测（fake LLM 链式状态机；不起栈、秒级）
mise run test:e2e:host        # Host E2E：不要求停 dev 栈；每轮自举隔离环境
```

全部门禁命令、逐门语义与当前读数不在本文件维护：见 [DEV-002](docs/i18n/zh-Hans/DEV-002-developer-guide.md)
与 `packages/devkit-core/gates.registry.json`（门清单唯一真源）。
测试策略见 DEV-020/021/022。

本仓 cargo 任务经 `scripts/cargo-run.mjs` 调用：配了 `XH_CARGO_TARGET_ROOT` 时构建落该根，不占 H 盘；
未经 wrapper 的裸 `cargo` 与 IDE 仍按 `.cargo/config.toml`（见 DEV-002 §6）。

## 6. 文档

完整索引见 [INDEX.md](docs/i18n/zh-Hans/INDEX.md)（纯导航文件，不在文档站渲染）。
英文索引只收录已翻译篇目，其余文档保留中文原册。

| 文档 | 内容 |
|---|---|
| [DEV-001](docs/i18n/zh-Hans/DEV-001-system-architecture.md) | 系统架构与通信协议 |
| [DEV-002](docs/i18n/zh-Hans/DEV-002-developer-guide.md) | 环境搭建、运行模式与调试 |
| [DEV-033](docs/i18n/zh-Hans/DEV-033-first-run-gold-path.md) | 新手首跑：从空白实例到首条回复 |
| [DEV-034](docs/i18n/zh-Hans/DEV-034-spec-contract-map.md) | 四类规范契约地图（权威在哪） |
| [DEV-018](docs/i18n/zh-Hans/DEV-018-known-issues.md) | 已知问题与冻结范围 |
| [USER-001](docs/i18n/zh-Hans/USER-001-user-guide.md) | 用户指南 |
| [spec/README.md](spec/README.md) | 项目级契约入口（不进文档站） |
| `AGENTS.md` | 开发指南与项目约定 |

## 7. 理念

**Agent 不是工具，而是团队中的一个角色。** 人与 Agent 都有职责和权限边界；
CP 负责统一策略与审计，Runtime 提供受限的执行空间。

## 8. License

Apache-2.0
