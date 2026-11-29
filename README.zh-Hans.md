[English](README.md)

# 羲和 — 通用 Agent 多主体协作平台

**羲和，观天以授时，御日以成序。** 人与 Agent 各展所长，协力而行。

> **开发状态：** 项目仍在积极开发，API 与数据结构可能变化，不建议用于生产环境。

本文件是**中文仓库入口**，面向克隆本仓的开发者；文档站首页由 EW Project 站的 `XiHeLanding` 承接，不读本文件。

## 1. 最短启动路径

```bash
mise install          # 安装固定工具链
mise run setup        # 安装各模块依赖
mise run dev:host     # 起日常 host 开发栈
```

`.env` 与 `.env.dev` 已作为安全基线入库，**无需复制模板**；个人凭据只写入 gitignored 的 `.env.local`。

Docker 里**只有 PostgreSQL**；Control Plane、Agent、Runtime、UI 由 mise 作为原生进程启动。
UI 默认端口 `12630`（stack-1），并行多栈见 [DEV-002](docs/i18n/zh-Hans/DEV-002-developer-guide.md)「模式 D」。
`mise run dev:full` 已冻结（2026-10-07），日常只走 `dev:host`。

启动后按需执行，`dev:host` 不会自动做这两件事：

```bash
mise run dev:host:import-config     # 导入非密钥配置
mise run dev:host:provider-init     # 创建 Provider Connection
mise run reset-admin                # 本地重置开发管理员密码（输出勿入库）
```

首跑判据（空白实例 → 首条回复）见 [DEV-033](docs/i18n/zh-Hans/DEV-033-first-run-gold-path.md)。
**首用是空白起步**：注册后不会自动创建任何工作区，需用 `direct_attach` 手动建第一个。

**暂无安装包**：原生打包（PLAN-0632）进行中，现在不能双击即用，最短路径就是上面三条命令。

### CLI（`xihe` 命令族）

`mise run xihe -- --help` 列出全部命令组；`mise run xihe -- <group> --help` 只看该组。
覆盖面是开发与运维动作，不是终端用户入口。

exit code 契约：`0` 成功、`1` 业务或运行失败（含 `partial`）、`2` 用法错误。
加 `--json` 时 stdout 固定为 `{ok,data}` 或 `{ok:false,error:{code,message}}`。

### 单仓可运行与端口事实源

本仓可单独 clone 运行，不依赖上层 ONE 工作区：`mise run check:standalone`。
端口默认值的事实源是 `scripts/lib/stack-ports.mjs`；ONE 侧 `config/ports.mjs` 只是编排镜像。
改任一侧须同批改另一侧，由 `mise run check:ports` 做 parity 校验（**fail-closed**：ONE 不存在即 exit 2）。

## 2. 架构

UI 与 Agent 是两个独立操作主体。Control Plane（CP）提供共享的路由、权限与审计；Runtime 提供受限的工作区执行能力。

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart LR
    subgraph Actors["操作主体"]
        UI["UI<br/>Vue 3 · TypeScript"]
        AG["Agent<br/>Python · LangChain"]
    end
    subgraph Management["管理层 · Control Plane<br/>Java · Spring Boot 4"]
        CP["认证 · 权限 · 审计 · MCP 反向代理"]
    end
    subgraph Infra["基础设施"]
        RT["Runtime<br/>Rust · Sandbox"]
        PG[("PostgreSQL<br/>17 + pgvector")]
    end
    LLM["LLM Providers"]
    UI -->|"HTTP API / 聊天请求"| CP
    CP -->|"SSE 事件"| UI
    CP -->|"POST Agent chat"| AG
    AG -->|"SSE 流回传"| CP
    AG -->|"MCP Streamable HTTP"| CP
    CP -->|"MCP 反向代理"| RT
    CP -->|"REST 工作区 API"| RT
    CP --> PG
    AG -.->|"当前：按 apiType 直发"| LLM
    classDef ui fill:#dbeafe,stroke:#2563eb,color:#172554,stroke-width:2px
    classDef agent fill:#f3e8ff,stroke:#9333ea,color:#3b0764,stroke-width:2px
    classDef control fill:#fef3c7,stroke:#d97706,color:#451a03,stroke-width:2px
    classDef runtime fill:#dcfce7,stroke:#16a34a,color:#052e16,stroke-width:2px
    classDef data fill:#e2e8f0,stroke:#475569,color:#0f172a,stroke-width:2px
    classDef external fill:#ffe4e6,stroke:#e11d48,color:#4c0519,stroke-width:2px
    class UI ui
    class AG agent
    class CP control
    class RT runtime
    class PG data
    class LLM external
```

聊天请求与 SSE 事件是两个方向的独立 HTTP 通道；工具调用经 CP 的 MCP 反向代理。

**LLM 出口现状与目标要分开读**：当前 chat 由 Agent 侧 `ApiChatModel` + `ApiSender` 按 apiType 直发 provider；
已裁定目标是收敛为 **CP 代发（proxy-only）**，不保留 direct/proxy 双模。现状与迁移细节见 DEV-013 §2.3。

协议与模块边界见 [DEV-001](docs/i18n/zh-Hans/DEV-001-system-architecture.md) 与 [DEV-014](docs/i18n/zh-Hans/DEV-014-control-plane-architecture.md)。

## 3. 模块与技术栈

| 模块 | 职责 | 主要技术 |
|---|---|---|
| UI | 人类交互入口 | Vue 3、TypeScript、Vite、Pinia、Tailwind CSS |
| Agent | LLM 编排与工具选择 | Python、FastAPI、LangChain、LangGraph |
| Control Plane | 认证、路由、权限、审计 | Java、Spring Boot |
| Runtime | 隔离工作区与进程执行 | Rust、rmcp、Axum |
| 数据层 | 持久化与向量检索 | PostgreSQL、pgvector |
| 开发工具 | 构建与本地编排 | Node.js、pnpm、Maven、uv、mise、Docker |

具体版本只以各包 manifest 为准：`packages/ui/package.json`、`packages/agent/pyproject.toml`、
`packages/control-plane/pom.xml`、`packages/runtime/Cargo.toml`；本文件不抄版本号（历史多次漂在这里）。
固定工具链见 `mise.toml` 与 `packages/runtime/rust-toolchain.toml`。

## 4. 功能状态

进度只有四态：`✅ 可用` / `✅ 有限制` / `🔄 进行中` / `⏸ 冻结`。
本表只回答「现在能不能用、边界一句话」；表号、类名、错误码与验收证据写在各领域文档，不在这里复述。

| 能力 | 状态 | 一句话边界 |
|---|---|---|
| 多会话管理与搜索 | ✅ 可用 | 创建、切换、删除、重命名 |
| 聊天消息与多主体归因 | ✅ 可用 | 按 run 的真实回应者显示头像与身份行 |
| Markdown 渲染 | ✅ 有限制 | Shiki 高亮 + KaTeX；未集成 Mermaid |
| SSE 流式 | ✅ 可用 | 会话级持久连接与增量 MessagePart 渲染 |
| MCP 反向代理 | ✅ 可用 | CP 执行工具名与权限检查；不接受 `mcp-session-id` |
| 多用户认证 | ✅ 可用 | JWT + BCrypt |
| 工作区执行 | ⏸ 冻结 | docker 后端三面冻结，唯一可用值是 `direct_attach` |
| 图片上传 | ✅ 有限制 | 拖拽/选择上传 + Canvas 压缩；粘贴未实现 |
| 语音 I/O | ✅ 可用 | 依赖浏览器 Web Speech API |
| PDF 处理 | ✅ 有限制 | 预览与文本提取；提取路径不含 OCR |
| 主题与国际化 | ✅ 可用 | 三主题；zh-Hans / en 双语 |
| 知识库（RAG） | ✅ 有限制 | 需配置 embedding profile，否则 `/api/v1/rag/*` 返回 409 |
| API 请求模板 | ✅ 可用 | 按 Provider 的 API Type 编辑原生请求体，修订不可变 |
| 多主体会话参与者 | ✅ 可用 | `PRIMARY` / `MEMBER` / `GUARD` + `@` 提及与唤醒/回应策略 |
| Agent 主体与权限 | ✅ 可用 | 三档 scope；创建/绑定/使用三段独立授权，默认 deny |
| 写操作审批门 | ✅ 可用 | allow / ask / deny + 审批历史 + checkpoint 与 revert |
| Judge 决策 | ✅ 可用 | 独立决策模型判「该不该发言」，失败 fail-closed 不发言 |
| 嵌套 AGENTS.md 注入 | ✅ 有限制 | 子目录层按祖先链 JIT 加载；真栈行为面证据仍薄 |
| 工作区多标签 dock | ✅ 有限制 | 布局按 workspace 存 localStorage，无服务端持久化 |
| 记忆（memory） | ✅ 有限制 | 表/服务/模型槽位/管理面板已通；被动写入默认关闭，无向量检索 |
| Skills 平台 | ✅ 有限制 | 表/服务/绑定 API/模型槽位/资源页已通；工作区技能面搬回工作区设置，candidate 不注入 |
| Subagent 委派 | ✅ 有限制 | 子会话 = 正常 session，预算只递减 root；**无会话树 UI**，不跨工作区/实例 |
| CLI（`xihe` 命令族） | ✅ 可用 | 命令组以 `--help` 为准；面向开发与运维，不是终端用户入口 |
| 原生打包 / MVP 分发 | 🔄 进行中 | 已 spike 过各产物，**暂无安装包可下载** |

**Known boundaries**

1. **docker 执行后端三面冻结**（2026-11-01，PLAN-0618）：产品面、测试面、默认值一起冻。
   `storageMode` 必填无默认；显式 `managed_import` → `409 BACKEND_DISABLED`；
   既有 docker 工作区的执行/文件/会话/聊天 → `503 BACKEND_DISABLED`（fail-closed，不回退宿主）。
   范围与解冻步骤见 [DEV-018](docs/i18n/zh-Hans/DEV-018-known-issues.md)。host 模式不是进程沙盒，安全边界见 DEV-031。
2. **memory / skills 的模型可见槽位与管理面已上线**：两者的缺口在检索质量与注入策略，不是「没有表」——memory 无向量检索，被动写入（summary / judge）默认 `passive=off`；skills 的 candidate 不注入。
3. **暂不提供下载安装包**：当前最快路径是本地 dev 模式（mise + Docker 仅跑 PostgreSQL + 四个原生进程）。

## 5. 测试

日常必跑（实施期唯一默认，L0 受影响子集随时可跑）：

```bash
mise run validate             # lint + typecheck + build + test（含 e2e 夹具自测）
mise run test:ui:changed      # 按 git diff 选跑相关 UI 单测
```

里程碑或验证窗口（L1/L2，跑前在任务记录写明触发点）：

```bash
mise run validate:full        # validate + test:runtime + test:integration（不含 E2E）
mise run test:e2e:fixtures    # e2e 夹具自测（fake LLM 链式状态机；不起栈、秒级）
mise run test:e2e:host        # Host E2E：先停 dev:host，每轮使用隔离环境
```

全部门禁命令、逐门语义与当前读数不在本文件维护：见 [DEV-002](docs/i18n/zh-Hans/DEV-002-developer-guide.md)
与 `packages/devkit-core/gates.registry.json`（门清单唯一真源）。
测试策略见 DEV-020/021/022/023。

本仓 cargo 任务经 `scripts/cargo-run.mjs` 调用：配了 `XH_CARGO_TARGET_ROOT` 时构建落该根，不占 H 盘；
未经 wrapper 的裸 `cargo` 与 IDE 仍按 `.cargo/config.toml`（见 DEV-002 §6）。

## 6. 文档

完整索引见 [INDEX.md](docs/i18n/zh-Hans/INDEX.md)（纯导航文件，不在文档站渲染）。中英各自维护编号与索引。

| 文档 | 内容 |
|---|---|
| [DEV-001](docs/i18n/zh-Hans/DEV-001-system-architecture.md) | 系统架构与通信协议 |
| [DEV-002](docs/i18n/zh-Hans/DEV-002-developer-guide.md) | 环境搭建、运行模式与调试 |
| [DEV-033](docs/i18n/zh-Hans/DEV-033-first-run-gold-path.md) | 新手首跑判据与 spec 断言映射 |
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