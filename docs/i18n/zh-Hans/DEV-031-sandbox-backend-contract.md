---
title: DEV-031 - 沙盒后端契约
category: dev-guide
sidebar_order: 31
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-09-15
updated: 2026-12-01
doc_type: standard
---

# DEV-031: 沙盒后端契约

> 面向 Runtime 开发者与换后端评估者：定义 `SandboxBackend` 的必备接口（动词 + 能力查询）、能力声明与跨后端语义约束（§1–5）、长驻 stdio MCP 的三档映射（§6），以及 Docker 后端的现状对照（§7）。能力快照还必须区分稳定 backend identity、成熟度、Runtime/执行平台和 provider 版本。设计原则见 `sandbox-backend-abstraction` skill；泄漏审计记录见 PLAN-0329。
>
> PLAN-0389 Workspace/Sandbox proposed SPEC 只引用本契约的 capability/fail-closed 语义，不把当前 Docker 实现当作 Windows MXC/host evidence。

## Runtime ExecutionRoot 与 backend policy

Runtime 的统一执行抽象使用 `ExecutionRoot`/`ExecutionRoots`/`ExecutionSpec`，不是 MXC 的 `binding`。

- `workspace` 是默认 `ExecutionRoot`；额外目录必须由 Runtime/CP 显式配置并带 read/readwrite 权限。
- Runtime 外侧负责 root/path preflight、capability、policy 组装、worker 生命周期和审计；执行 backend 只接收转换后的 policy。
- MXC 将 ExecutionRoots 转换为 `readwritePaths`/`readonlyPaths`；Docker 将其转换为 mounts；Host 只做 path guard，不得宣称进程级隔离。
- `ExecutionRoot`/宿主绝对路径不得泄漏到 Agent/UI 公共契约；对外使用能力/可用性摘要（按权限裁剪的响应）和 Workspace-relative path。
- v1 跨 ExecutionRoot `move/copy` 返回 `UNSUPPORTED`；长驻 watcher、PDF transform 和 Docker file worker 分别由 BL-62、后续 transform 计划和 PLAN-0380 承接。

## 1. 定位与边界

- 契约描述「上层如何请求执行环境」；**Docker / 端口发布 / 容器内 HTTP 一律不进入本层**。
- 现状边界：`execute` 接缝（seam：可以替换实现而不改动调用方的接口边界）已收敛在 `WorkspaceExecutionRouter`（per-request exec，即「每次操作单独执行」）；`ensure/destroy` 接缝当前位于 `WorkspaceManager`/`WorkspaceRegistry` 双路径，收敛由工作区生命周期专项承接——**本契约描述目标态**。
- 六条不变式（invariant，指任何后端实现都必须始终满足的约束）：
  1. 必备接口在所有后端都有非空实现；
  2. 缺能力时显式返回 `UNSUPPORTED`（不支持），不做静默降级（详见 §3）；用户显式选择的不受限宿主执行是独立模式，不是 fallback；
  3. 接缝上不出现 Docker 概念；
  4. 公共能力结果必须给出最终 `available/reason`；backend 内部可以保留声明/实测分层，但不得形成第二个对外状态源（详见 §3）；`profile` 是 backend-scoped，Docker profile 不自动适用于 Windows backend；
  5. 连接可断开，客户端必须能重连（详见 §5）；
  6. 销毁执行实体不得删除工作区数据（详见 §5）。

## 2. 必备接口

| 接口 | 语义 | 边界 |
|---|---|---|
| `ensure(spec) -> handle` | 确保执行环境存在并返回句柄（provision：创建或激活执行环境；幂等：重复调用结果一致） | 可重建；**重建/销毁不得删除 WorkspaceStorage**；spec 不满足时按拒绝处理（fail-closed），不得以本地默认替换 |
| `destroy(handle)` | 销毁执行实体（容器/VM/进程树） | 可重复调用；失败可区分（`cleanup_failed`），不得以退出 0 掩盖残留 |
| `execute(op) -> result` | 操作粒度执行：argv/cwd/env 显式；流式输出；可取消；带超时与 exit code | 有界、可取消；不提供隐式 shell 状态 |
| `capabilities() -> map` | 能力查询：返回各能力的声明与实测结果（定义见 §3） | 必备；所有后端都要实现；调用未声明能力返回 `UNSUPPORTED` |

判定标准：**某接口若某后端只能抛「不支持」，它就不能进必备集**，应降为该后端的能力声明。

## 3. 能力声明与 `UNSUPPORTED`

```
capabilities() -> { available, reason, diagnostics? }
```

能力快照的身份部分至少包含：

```json
{
  "contractVersion": "v1",
  "backendKind": "windows-mxc",
  "backendRevision": "git:<revision-or-package-version>",
  "maturity": "experimental",
  "profile": "strict",
  "platform": {
    "runtimeOs": "windows",
    "runtimeArch": "x86_64",
    "executionOs": "windows",
    "executionArch": "x86_64"
  },
  "engineVersion": "<provider-version>"
}
```

`backendKind` 是稳定身份，不写 `beta`/`preview`；`maturity` 表示成熟度。`backendRevision`、platform 和 `engineVersion` 只作为可选 diagnostics，不参与 v1 公共可用性判断。Windows Docker Linux 容器与 Linux Docker 都是 `backendKind: "docker"`，未来需要时再通过 diagnostics 区分拓扑。

`profile` 只在 backend 需要时存在：Docker 使用 `strict/coding/isolated`；Windows MXC/宿主首版使用 Workspace `executionMode`，不要求 image/profile。公共 UI/CP 不把 `profile` 当成跨 backend 的安全语义。

- Runtime 内部可以记录 `declared`（声明支持）和 `probed`（启动或调用前的实测结果），但公共调用方只读取最终 `available`（当前是否可用）与 `reason`（不可用/降级原因）。
- 探测失败或未实现 → 显式降级或拒绝；禁止静默降级（实证：Claude 默认 fail-open，即失败时放行而不拦截；Landlock `BestEffort` 静默过滤；Codex Windows 未启用沙盒时 `workspace-write` 静默降级 read-only）。
- 调用未声明能力 → 返回 `UNSUPPORTED` 并附 `reason`；调用方**按能力分支，不按后端名分支**。

## 4. 可选能力

| 能力 | 语义要点 |
|---|---|
| `session` | 长驻会话（可多次执行、保持进程状态）：双向流 + 进程生命周期 + `reconnect`（快照/恢复/重建后连接必失效，客户端须重连） |
| `fs_transfer` | 上传/下载；**有 workspace 挂载时优先挂载**，transfer 作兜底 |
| `network(policy)` | 粒度档位声明：`none` / 开关 / 域名或 IP 列表 / 端口级 |
| `snapshot_revert` | 维度分离：**fs / memory / boot-template**；`in-place revert`（原地回滚）与 `clone-from-snapshot`（从快照另起新环境）是两种语义 |
| `pause_resume` | 明确「保留什么」：仅 fs（进程死）或 fs+memory（进程续） |
| `endpoint(port) -> URL` | 端口 → 可达 URL；须声明**可达范围**（本机 / 宿主 / 公网） |
| `pty` | 交互终端（语义同 execute，附加 TTY，即终端设备） |
| `watch` | 文件/目录变更事件 |

**命名预留（不定义语义、不绑定实现）**：`host_tools`、`display`、`gpu`、`identity`、`fs_view`、`checkpoint`。预留仅避免未来改名破坏兼容；不得据此预建机制。

## 5. 跨后端语义约束

> 本节列出从 Docker 换到其他后端（microVM / 远程执行）时上层必须知道的七条语义约束；术语在首次出现处解释。

1. **工作区数据与执行实体分离**：工作区数据（代码、文件）存放在 WorkspaceStorage 根目录（XH 管理目录或用户明确挂接且校验通过的 `host_directory`）；沙盒只是可替换的执行实体。容器、MXC 或宿主执行实体被删除或重建不影响工作区数据——`destroy` 只销毁执行实体，不得删除工作区目录。
2. **连接会失效，必须支持重连**：快照、暂停恢复、实体重建都会使既有连接失效，且由后端机制决定，不是故障：E2B 快照会中断所有 WebSocket/PTY/命令流；Firecracker 恢复快照后重置 vsock（虚拟 socket）；gVisor 恢复后对端收到 `ECONNRESET`（连接被重置的错误码）。因此长连接（MCP 通道、事件流）必须实现断线重连与会话恢复；`session` 能力把 `reconnect` 作为定义的一部分，不假设连接持久。
3. **快照按维度声明**：快照（snapshot）必须说明恢复范围，不能假设为全量：
   - fs 快照（文件系统）：文件保留、进程丢失（相当于重启）；
   - 内存快照：进程继续运行，但连接仍会失效（按第 2 条重连）；
   - 模板快照（boot template）：只定义启动起点，不含运行时状态。
   各后端支持维度不同（如 Runloop 仅磁盘、E2B 含内存），调用方按声明维度预期。
4. **网络策略按表达力声明**：「能联网」不是布尔值，粒度因后端而异：
   - 网络命名空间（network namespace，Linux 的网络隔离单元）：仅通/断；
   - HTTP 代理：可做域名级白名单（XH 当前的 audit-proxy 属此档）；
   - microVM：出网经隧道（宿主侧转发通道），粒度单独定义。
   契约声明表达力档位，调用方按需选择。
5. **工作区文件接入方式**：文件如何进入沙盒由后端决定；契约只承诺「沙盒内可见工作区数据，且数据不因沙盒生命周期而丢失」，三种形态的语义需按声明预期：
   - 挂载（mount，如 bind mount、virtiofs）：宿主与沙盒共享同一份文件，修改立即可见（XH 现状）；
   - 同步（sync）：向沙盒推送副本并把改动同步回工作区存储，存在延迟与冲突处理问题；
    - 复制（copy）：进出各一次，最简单、最慢。
沙盒内文件与工作区存储不一致时，一律以工作区存储为准。`windows-host/unrestricted` 是显式宿主执行模式，不得伪装成受限 sandbox；它仍使用同一 WorkspaceStorage 根目录，但不提供 workspace 外写范围保护。
6. **实现字段不外泄**：Runtime 实现字段（`pid`、`wrapperPid`、`policyPath`、`mxcTier` 等）只在 runtime 内部与本地日志可见，**不得透传到 API**；CP/API view 必须显式过滤内部与敏感字段（走白名单，不靠「记得删」）。
7. **运行时 env 由上层解析，执行面只接收显式键值**：Job 的有效 env 由 CP 按实例允许键、
   工作区声明和 Job 覆盖解析后显式下发；执行后端不得读取宿主环境来补全。
   - host 路径延续 `env_clear` + `INHERITED_ENV_KEYS` + allowlist；未授权键在 spawn 前失败。
   - MXC 的 `process.env` 是替换语义；必须补齐 `SANDBOX_ENV_ALLOWLIST` 的启动键，不能倒入整个宿主环境。
   - Docker 后端已冻结，当前路径忽略 Job `env`；本契约不把它当作已支持。
   - `secretRefs` 不进入 Runtime；CP 只在 Job 启动前解析。
   - v1 只有能把值保持在进程内存的 host 路径可解析 secretRefs。
   - MXC 的 `policy.json` 是落盘 JSON，非空 `secretRefs` 在该路径 fail-closed，直到有安全的传递与清理路径。
   - 任何 backend 都不得把 secret 明文写入 `sandboxSpec`、`policy.json`、日志、API 响应或审计。

## 6. 长驻 stdio MCP 三档映射

> stdio（标准输入输出管道）是 MCP 连接本地进程的默认传输方式。
> 这类 server 需要所在执行环境内的文件与环境。
> 当前实现按 `executionMode` 选择 lane（`mcp_session.rs`）：`windows-host` / `windows-mxc` 拉起宿主子进程；
> `docker` lane 已 retired，显式失败，不回退宿主（D-1983）。
> 本节「三档」指契约对这类长驻进程的支持等级。

| 档 | 条件 | 行为 |
|---|---|---|
| 1. session | 后端声明 `session` | 宿主作为客户端，经 session 的双向流收发消息；进程生命周期由 session 承载 |
| 2. per-call execute | 仅有 `execute` | 每次调用启动一个新进程（MCP 本身无会话状态；代价是冷启动、无进程内状态） |
| 3. 不支持 | 两者皆无 | 返回 `UNSUPPORTED`（fail-closed，不静默改走其他方式） |

现状：stdio MCP 的宿主子进程承载已落地（`windows-host` / `windows-mxc`，`McpExecutionLane`）。
Docker 的 `exec attach` lane 已 retired，不得作为当前产品路径。
驱动式交互式 PTY 是另一档能力，已通过 `terminal_*` 工具面接入
（D-1985，`task-1726`）：MXC `spawn_in_container_with_pty` 落在 IsolationSession sandbox。
该面要求显式启用 `mxc-sdk-isolation-session` Cargo feature；未启用时 fail-closed。
不得用一次性执行伪装长驻终端。

## 7. 现状映射（三后端）

| 契约项 | 现状实现 | 备注 |
|---|---|---|
| `execute` | per-request exec（`xihe-container-runtime --oneshot`） | 已在接缝上 |
| `ensure` / `destroy` | 容器生命周期 + 物化重建；`WorkspaceManager`/`Registry` 双路径 | 双路径收敛归工作区生命周期专项 |
| `session` | 宿主子进程会话（`mcp_session.rs`，`windows-host` / `windows-mxc`）；Docker lane retired | PTY 是独立的 IsolationSession 工具面（`terminal_*`） |
| `endpoint(port)` | 无端口发布（原 39001 发布方案已退役） | 「vestigial（残留、已无消费者）」 |
| `network(policy)` | `network_mode` none/bridge + 代理 env | 接缝下实现 |
| 快照/回滚 | 不在沙盒层（属工作区文件变更层，归 PLAN-0328 范围） | 与执行实体解耦 |
| 运行时 env | 契约已定（task-1663）；host 声明/注入由 task-1664 接；MXC 由 task-1665 接 | Docker 冻结路径忽略 env |

| 后端 | 当前状态 | 能力边界 |
|---|---|---|
| `windows-mxc` | 可用，优先 | MXC `ProcessContainer` 路径前缀 + `root`/`access`；Rust SDK 一次性执行与 IsolationSession PTY 已接线 |
| `windows-host` | 可用，需用户显式选择 | 只做路径守卫；path scope 仅 advisory，不是进程级隔离 |
| `docker` | 完全冻结 | `managed_import` 保留 identity，产品与测试面一起冻 |

当前 backend 方向：`windows-mxc` 由 PLAN-0379 承接，成熟度通过 `maturity: "experimental"` 报告；`windows-host/unrestricted` 是用户显式选择的宿主执行兜底，不宣称 workspace 外写保护；`docker` 保持稳定 backend identity，但 Docker 卷/guard 线由 PLAN-0377/0380 后置。三者共用 `contractVersion: "v1"`，消费方按 `available/reason` 和 executionMode 分支，platform/provider version 只作 diagnostics，不按 backend 名称拼接传输细节。

MXC 两档能力不得混写（D-1984）：

- `ProcessContainer` + `readwritePaths`/`readonlyPaths` 是路径前缀授权。
- `IsolationSession` 每次 provision 创建独立 Windows agent user 与会话，拒绝全部 `policy.filesystem`；
  其 agent user 与 XH 成员没有映射。
- `ephemeralWorkspacePath` 是 calling user 与 agent user 的共享暂存目录；
  caller 能访问所有并发 sandbox 的 workspace，
  因此 per-sandbox OS 边界不是 per-XH-member 文件边界。
- 路径冲突/写冲突检测属 agent/CP 编排层，不属沙箱。

`docker` 没有退役，但**当前不可用**：它仍是 `managed_import` 的唯一执行后端（backend identity 保留、代码不删），按 PLAN-0618（2026-11-01 用户裁定）**完全冻结**——产品面（新建/执行/聊天）+ 测试面 + 默认值一起冻，CP 以 `503/409 BACKEND_DISABLED` fail-closed，不静默回退宿主。解冻后行为恢复（改 `XIHE_WORKSPACE_DOCKER_BACKEND` + 恢复冻结测试组，见 [DEV-018](DEV-018-known-issues.md)「docker 后端冻结范围」）。用户侧入口（新建 direct-attach、挂载已有目录、MXC 与宿主的能力/风险差异、受管工作区不可转换）见 USER-001 §2.6。

## 8. 变更规则

- 契约向「能力扩展」演进，不回退为后端名分支；冻结后修改须在对应 PLAN 记录 supersede。
- 新增后端只实现契约 + `capabilities()`；消费方按能力分支，缺失能力显式 `UNSUPPORTED`。

