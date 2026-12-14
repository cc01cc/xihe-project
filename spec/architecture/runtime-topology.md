# XH Runtime 运行拓扑

> 契约状态：`proposed`；实现状态：`partial`。
> Profile：`architecture`；Owner：Runtime owner；更新 2026-12-01。
> 消费者：CP Workspace/Job owner、Agent tool path、UI Workspace、Security capability owner、审查者。

## 1. 范围

本文用示意图冻结 Runtime 在宿主机上的进程结构、执行面（Sandbox）与宿主机资源的归属关系。它回答三个问题：

1. 哪些实体运行在宿主机，哪些运行在 Sandbox。
2. 哪些宿主机资源是持久资产（WorkspaceStorage、shadow Git、durable records），哪些是可丢弃执行实体（容器、exec、job 进程）。
3. 一次执行请求按 `executionMode` 如何落到 Docker、Windows MXC 或显式宿主执行。

字段、route、状态机与错误语义不在本文重复定义。它们分别以 OpenAPI/inventory、
`spec/workspace/lifecycle.md`、`spec/workspace/sandbox-backend.md` 与 DEV-015、DEV-031 为准。

非目标：不重新定义生命周期状态转换表、capability schema 或 checkpoint slice 语义，也不实现任何 backend。

跨域持久状态、所有权与生命周期矩阵见 [mvp-state-ownership.md](mvp-state-ownership.md)。

## 2. 运行拓扑总览

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart LR
    subgraph Browser["用户浏览器"]
        UI["UI"]
    end
    subgraph Host["宿主机"]
        subgraph NativeProc["宿主原生进程"]
            CP["Control Plane (reference: Java)"]
            AG["Agent (reference: Python)"]
            RT["xihe-runtime (reference: Rust)"]
        end
        subgraph Engine["Docker Engine"]
            PG[("PostgreSQL")]
            SB1["Sandbox 容器 ws A"]
            SB2["Sandbox 容器 ws B"]
        end
        subgraph HostFS["宿主文件系统（XIHE_WORKSPACE_HOST_ROOT 与用户目录）"]
            HR["hostRoot/workspaceId 托管目录"]
            DA["direct-attach 用户目录"]
            SHADOW["hostRoot/.xihe-shadow shadow Git"]
        end
    end
    UI -->|"public HTTP + SSE"| CP
    AG -->|"internal HTTP + MCP"| CP
    CP -->|"service HTTP /internal/v1/runtime"| RT
    CP -->|"durable records"| PG
    RT -->|"ensure / execute / destroy"| SB1
    RT -->|"ensure / execute / destroy"| SB2
    SB1 -.->|"bind mount /workspace"| HR
    RT -->|"canonical path 校验"| DA
    RT -->|"shadow Git slice"| SHADOW
```

读图结论与适用边界：

- 控制面（CP）与执行面（Runtime）都是宿主机原生进程，UI 只连 CP。
- PostgreSQL 经 Docker 运行，只由 CP 访问；Runtime 不触达数据库。
- 图中的 CP/Agent/Runtime 语言标注只描述当前参考实现，协议边界以 `spec/` 为准。
- 每个 Workspace 对应一个由 `executionMode` 选定的 Sandbox 执行实体：
  - `docker`：容器。
  - `windows-mxc`：宿主侧 MXC `ProcessContainer`。
  - `windows-host`：宿主裸进程。
- shadow Git 与 WorkspaceStorage 同在宿主文件系统；checkpoint slice 由 Runtime host 侧引擎直接操作，不 bind 进 Sandbox。
- 图中容器与 bind mount 只表示 `mise run dev` 的 Docker 基线，非 Docker 模式不经过容器。
- 本图以 `mise run dev` 开发拓扑为基准；Compose 部署把 CP/Agent/Runtime 放入容器，职责划分与通信方向不变。

## 3. 宿主机资源归属

| 资源 | 位置 | Owner | 生命周期 | 可丢弃性 |
|---|---|---|---|---|
| CP / Agent / Runtime 进程 | 宿主原生进程 | 各模块 owner | orchestrator 管理（mise watcher / Compose） | 可重启；状态在 DB 与文件 |
| PostgreSQL durable records | Docker（端口 12634） | CP | 持久（数据卷） | 容器可重建，数据保留 |
| WorkspaceStorage（managed） | `hostRoot/workspaceId` | CP binding + Runtime canonical path | 随 Workspace logical resource 存续 | 不可丢弃；执行实体销毁不删除 |
| WorkspaceStorage（direct-attach） | 用户显式授权目录 | 用户；Runtime 校验后使用 | 用户目录自身生命周期 | Runtime 不拥有，不负责其存亡 |
| shadow Git slice | `hostRoot/.xihe-shadow/workspaceId.git` | Runtime checkpoint | 随 Workspace；retention GC（数量 + TTL） | slice 可按 retention 清理；不承担唯一真源职责 |
| Sandbox 容器 | Docker Engine | Runtime lifecycle | 懒物化 → 六态 → 注销 | 可丢弃；可重建 |
| Job durable 记录（Job 事实源） | CP PostgreSQL `workspace_jobs` + `workspace_job_history` | CP（唯一 durable writer） | 按 Workspace Job scope；终态不可回退 | Job 事实源；Runtime 只返回执行事实 |
| Docker job 状态文件（backend 细节） | 容器内 `/tmp/xihe-jobs/{runtimeJobId}` | Runtime container runtime | 随容器存活 + TTL | 可丢弃；容器重建即孤儿化 |
| file watcher | Runtime host 进程内 | Runtime workspace_events | 随 Workspace materialize 建立 | 可丢弃；随 destroy/eviction 停止 |

Docker job 状态文件不是 Job 的唯一存放处。它只是 Docker backend 的本地状态，
Job 业务事实由 `workspace_jobs` 与 `workspace_job_history` 承载；容器重建留下的孤儿状态是显式行为。

不变式：

- `XIHE_WORKSPACE_HOST_ROOT` 是**进程级存储基目录**，不是每个 workspace 一个根，也不是用户路径 allowlist。
- managed 路径是 `hostRoot/storageRef`，shadow 是 `hostRoot/.xihe-shadow`。
- 注入 Runtime 的进程值是绝对路径；git 的 `GIT_DIR/GIT_WORK_TREE/GIT_INDEX_FILE` 恒为绝对路径。
- 执行实体（容器、exec 会话、job 进程、watcher）**MUST** 可随时销毁重建。
- 重建不得改变 Workspace 逻辑身份。
- WorkspaceStorage **MUST NOT** 因 ensure/destroy/pause/stop/evict 被删除或清空。
- Runtime **MUST** 对 direct-attach canonical path 做 allowlist、ownership、case-normalized prefix、
  symlink/junction/reparse 与 TOCTOU 校验；校验失败 fail-closed。
- 宿主绝对路径与 Docker transport 概念 **MUST NOT** 出现在 Runtime 之上的公共契约（CP/UI/Agent 可见层）。

## 4. Runtime 进程结构

单宿主进程 `xihe-runtime`（Gateway）；容器内另有镜像预装的 `xihe-container-runtime` oneshot CLI。

| 组件 | 代码锚点 | 职责 |
|---|---|---|
| Gateway HTTP（Axum） | `packages/runtime/src/main.rs` | HTTP 路由、MCP endpoint 与 `bootId` 诊断 |
| WorkspaceExecutionRouter | `executor.rs` | per-request 执行分发、backend-neutral Job start（`workspaces/{ws_id}/jobs/start`）、InFlight 注册、取消与 late-termination 回调 |
| Lifecycle | `lifecycle.rs` | 六态权威状态机单一写路径；Registry 为可重建缓存 |
| SandboxBackend seam | `backend.rs` | ensure/destroy/execute/capabilities；declared/probed/reason；冲突 fail-closed |
| stdio MCP session | `mcp_session.rs` | 宿主进程（`windows-host`/`windows-mxc`）按 `(workspace, serverId, lane)` 共享；`docker` 模式不提供 |
| Workspace storage | `storage.rs` | `hostRoot + storageRef` canonical 校验（escape/TOCTOU） |
| Checkpoint | `checkpoint.rs` | host-side shadow Git slice capture/revert/GC |
| Import | `import_job.rs` | source browser、managed copy、进度/取消/失败清理 |
| Workspace events | `workspace_events.rs` | 递归 watcher → CP event ingress（bounded queue） |
| 容器内执行器 | `xihe-container-runtime`（镜像内） | Docker baseline 的 `--oneshot` stdin 单帧 op JSON → stdout 单帧 result JSON；管理 `/tmp/xihe-jobs` |

Gateway 暴露的 HTTP 入口：

- `/health`：存活探针；body 恒为字面量 `OK`，不是 JSON。
- `/ready`：就绪探针。
- `/internal/v1/runtime/*`：服务间路由。
- `GET /internal/v1/runtime/diagnostics`：返回进程 `bootId`，每次 Runtime 启动重生成。

## 5. 执行通道与 Sandbox

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart TB
    REQ["CP 执行请求"] --> RT["WorkspaceExecutionRouter"]
    RT --> MODE{"executionMode"}
    MODE -->|"docker"| DK["Docker Backend"]
    MODE -->|"windows-mxc"| MXC["MXC 收容进程（experimental，probe 后执行）"]
    MODE -->|"windows-host"| HOST["宿主裸进程（用户显式选择）"]
    DK --> CH{"通道"}
    CH -->|"oneshot exec"| OS["xihe-container-runtime --oneshot"]
    CH -->|"detach"| JOB["后台 job /tmp/xihe-jobs"]
    OS --> WSB["容器 /workspace（bind mount WorkspaceStorage）"]
    MODE -->|"windows-host / windows-mxc"| ATT["宿主 stdio MCP 子进程"]
```

读图结论与适用边界：

- `executionMode` 决定执行实体；通道决定一次操作如何进出执行实体。
- Docker backend 支持三条通道；host/MXC 的 stdio MCP 是宿主进程，不走 Docker `exec attach`。
- `session` 是可选能力，缺失时按 `UNSUPPORTED` 显式返回。
- MXC 与宿主执行都支持一次性命令与后台 Job：Job Object 归属、kill-on-close、有界输出、取消确认。
- `windows-host` 直接在宿主产生裸进程，不经过任何收容。

执行通道语义：

| 通道 | 建立方式 | 生命周期 | 典型用途 |
|---|---|---|---|
| Job cleanup / capabilities | CP `.../jobs/cleanup`、`.../jobs/capabilities` | `job_engine` | 能力上行 UI |
| backend-neutral Job start | CP `.../jobs/start` → Workspace backend launcher | 单次调用 | Workspace Job |
| per-request oneshot exec | create_exec → start_exec(attach) → 单帧 op JSON → 读首个完整 result JSON → EOF 清理 | 单次操作 | 文件、命令、PDF、审批后 apply_patch |
| 宿主 stdio 会话 | 宿主子进程（非 TTY，换行分隔 JSON-RPC） | `(workspace, serverId, lane)` 会话，FIFO 单飞 | stdio MCP server（host/MXC lane） |
| detach job（Docker backend 实现） | start_exec(detach) + `/tmp/xihe-jobs/{runtimeJobId}` 状态文件 | job 终态或 TTL 清理 | 后台进程 |

Job cleanup 与 capabilities：

- `.../jobs/cleanup` 接收 `{jobId}`，返回 outcome、reason 与 processes。
- `.../jobs/capabilities` 返回能力清单，含 `unavailableReason`。
- 非 Docker 模式由 `job_engine` 提供；Docker 模式 capabilities 显式 501 `JOB_BACKEND_LAUNCH_PENDING`。
- 能力经 CP environment `jobCapability` 上行 UI。

backend-neutral Job start：

- 路由为 `POST /internal/v1/runtime/workspaces/{ws_id}/jobs/start`。
- request `jobId` 是 Workspace Job domain ID；response 回显 `jobId` 并返回 backend handle `runtimeJobId`。
- 无 launcher 时显式 `501 JOB_BACKEND_LAUNCH_PENDING`。
- Workspace Job 的 scope 为 `run/session/workspace`；CP 是 durable 唯一写者。

Sandbox 容器隔离基线（Docker backend 当前事实）：

- workspace 目录 bind mount 为 `workspacePath:/workspace:rw`。
- Strict profile `network_mode=none`，不发布端口。
- `cap_drop=ALL`，并设 `no-new-privileges`。
- Strict/Isolated 使用 readonly rootfs。
- 资源默认 512MB 内存、2 CPU、100 pids，经 `XIHE_SANDBOX_MEMORY_MB`、`XIHE_SANDBOX_CPUS`、
  `XIHE_SANDBOX_PIDS_LIMIT` 覆盖；env 为部署权威。

## 6. 执行模式与宿主机资源映射

| `executionMode` | 执行实体 | 宿主机资源使用 | 状态 |
|---|---|---|---|
| `docker` | Linux 容器（Docker Engine） | WorkspaceStorage 以 bind mount 进入容器；容器 FS 临时 | 当前实现 |
| `windows-mxc` | MXC `ProcessContainer`（base container） | 路径授权按 `root + access` 分流；另有 IsolationSession PTY | experimental；两档能力不重叠 |
| `windows-host` | 宿主裸进程 | 完整宿主资源；路径范围只是 advisory，无 Workspace 外写保护 | 用户显式选择；非 fallback |

条款：

- `windows-host/unrestricted` **MUST** 由用户显式选择，**MUST NOT** 由 Docker/MXC 失败自动触发；且必须有权限、确认、审计、超时与取消。
- `windows-mxc` **MUST** 对 policy 与 UI 消费者可见 experimental 状态；能力缺失显式 `UNSUPPORTED` 并给出 reason。
- `windows-mxc` 的 `ProcessContainer` 路径授权与 `IsolationSession` 的独立 OS 账户是两档不重叠能力，均已接线。
- `IsolationSession` 拒绝全部 `policy.filesystem`，其 Windows agent user 与 XH 成员没有映射。
- 不得把任一档写成「路径级授权 + 独立 OS 身份」的单一 backend。
- 缺能力、探测失败、未知 Workspace **MUST** fail-closed；禁止静默 fallback 到其他 backend 或只读降级。
- Windows 进程收容与进程树语义见 `spec/workspace/sandbox-backend.md`「Windows 进程收容与进程树语义」：
  Job Object 回收归引擎、无 PID namespace、超时/取消/父退出清空整树。
- Job 生命周期与恢复语义见 `spec/workspace/execution-job.md`。
- 执行模式切换（MXC ↔ 宿主）复用既有 Workspace generation/operation identity。
- 切换时旧模式的 Job 与在飞一次性执行由 Runtime 引擎终止；CP 侧另有 `WORKSPACE_BUSY` 门禁。

## 7. 当前实现差距

已实现：拓扑、Windows 一次性执行、Job 引擎、`root + access` 双隔离、MXC Rust SDK、IsolationSession PTY。
未完成：release/resume、Docker Job adapter。

- 部分 REST 文件操作仍直连 host filesystem，未统一走 executor router；已登记为 Runtime 技术债，见 A03 `AGENTS.md` Known Issues。
- CP `Workspace.hostPath` 仍按原值持久化，与「CP 保存逻辑 binding、Runtime 保存 canonical path」目标不一致。
- `ensure/destroy` 接缝分布在 WorkspaceManager 与 WorkspaceRegistry 两条路径，收敛由后续生命周期工作承接（DEV-031 §1）。
- `windows-mxc` 与 `windows-host` backend 已实现并有真实运行证据：一次性执行、Job 引擎、adapter 接线与 one-shot 收敛齐备。
- 10 条 conformance 在两个适配器上 10/10 通过。
- MXC Rust SDK、官方 PTY `spawn_with_pty` 与 `IsolationSession` 已接线；上限、工具面归属与 exe 兜底的取舍已冻结。
- Windows 构建恒带 `isolation_session`（在 `mxc-sdk` 依赖声明处启用，不再有额外 feature 开关）；
  非 Windows 平台或 SDK 不可用时显式 `UNSUPPORTED`/`MXC_SDK_UNAVAILABLE`，不静默回退 `wxc-exec.exe`。

## 8. 验证映射

- 拓扑与通道事实：DEV-015、`packages/runtime/src/{main,executor,workspace,backend}.rs`。
- 资源归属与路径安全：`spec/workspace/lifecycle.md`、`spec/workspace/storage-checkpoint.md`、`storage.rs`、`checkpoint.rs`。
- 执行模式与 probe：`spec/workspace/sandbox-backend.md`、DEV-031、`process_guard.rs`。
- Job durable 记录与 start / `bootId` 对账：`spec/workspace/execution-job.md`、
  `packages/runtime/src/main.rs`（`jobs/start`、`diagnostics`）、
  `packages/control-plane/.../WorkspaceJobStartService.java`、DEV-014 §9。
- 六态生命周期：`spec/workspace/lifecycle.md`、`lifecycle.rs`。
- 真实 backend 证据（MXC/host）：尚未完成。
