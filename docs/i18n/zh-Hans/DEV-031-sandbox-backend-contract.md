---
title: DEV-031 - 沙盒后端契约
category: dev-guide
sidebar_order: 31
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-09-15
updated: 2026-12-13
doc_type: standard
---

# DEV-031: 沙盒后端契约

面向 Runtime 开发者与换后端评估者。契约正文以 [`spec/workspace/sandbox-backend.md`](../../../spec/workspace/sandbox-backend.md) 为准，本册只讲消费方要遵守的接口、生命周期与边界。

## 1. 接缝与失效关闭

Runtime 的唯一接缝是 `SandboxBackend`（`packages/runtime/src/backend.rs`）：`ensure`、`destroy`、`execute`、`capabilities` 必备，可选能力缺失返回 `UNSUPPORTED`。

- 接缝之上不得出现 Docker 概念：容器名、IP、端口发布、`network_mode`、容器内 pid。
- 未声明该能力，或 `declared=true` 却 `probed=false` 时一律 fail-closed，不静默降级到 Docker、host 或只读。
- 用户显式选择的 `windows-host/unrestricted` 是独立模式，不是 fallback；请求须带 `acknowledgeNoIsolation=true` 声明已知无隔离。
- 公共能力结果只有 `available` 与 `reason`；`declared`/`probed` 只在 Runtime 内部保留，不形成第二个对外状态源。

## 2. 必备接口

### 2.1 `ensure(spec) -> handle`

- provision：创建或激活执行环境；幂等，重复调用结果一致。
- spec 不满足时 fail-closed，不得以本地默认替换。
- 可重建；重建或销毁不得删除 WorkspaceStorage。

### 2.2 `destroy(handle)`

- 销毁执行实体：容器、VM 或进程树；可重复调用。
- 失败可区分（`cleanup_failed`），不得以退出 0 掩盖残留。

### 2.3 `execute(op) -> result`

- argv、cwd、env 显式；支持流式输出、取消、超时与 exit code。
- 执行有界、可取消，不提供隐式 shell 状态。

### 2.4 `capabilities() -> map`

- 返回各能力的声明与实测结果；调用未声明能力返回 `UNSUPPORTED` 并附 `reason`。
- 判定标准：某后端只能抛「不支持」的接口不能进必备集，应降为该后端的能力声明。

### 2.5 能力快照字段

- `contractVersion`、`backendKind`（稳定身份，不写 beta/preview）、`maturity`、`executionMode`、`available`、`reason`。
- `profile` 是 backend-scoped：Docker 用 strict/coding/isolated，Windows 后端用 Workspace `executionMode`；公共 UI/CP 不把它当跨后端安全语义。
- `backendRevision`、platform、`engineVersion` 只作 diagnostics，不参与 v1 公共可用性判断。

### 2.6 可选能力

当前能力表是 `session`、`pause_resume`、`network_policy`、`fs_transfer`；spec 目标另含 `checkpoint`、`watch`、`pty`，未实现时一律显式 `UNSUPPORTED`。

- `session` 的定义含 `reconnect`：快照、恢复与重建后连接必失效，客户端须重连。
- `pause_resume` 须声明保留范围：仅 fs（进程死）或 fs+memory（进程续）。
- `network_policy` 按表达力档位声明：仅通断、域名/IP 列表或端口级。
- `fs_transfer` 在有 workspace 挂载时优先挂载，传输只作兜底。

## 3. 生命周期

Runtime canonical state 是 `creating → ready → paused/stopped/failed → destroying`（`spec/workspace/lifecycle.md`）；`destroying` 完成后执行实体注销，不产生常驻 destroyed 状态。

- 典型链路：provision → ready → 多次 execute → destroy；`session` 能力允许在同一实体上多次执行并保持进程状态。
- 快照、暂停恢复与实体重建都会使既有连接失效，这是后端机制不是故障；长连接（MCP 通道、事件流）必须实现重连与会话恢复。
- `session` 能力把 `reconnect` 作为定义的一部分，不假设连接持久。
- `destroy` 只销毁执行实体，不删除工作区数据。

## 4. 与 Workspace/Runtime 的边界

- 工作区数据（代码、文件）存放在 WorkspaceStorage 根目录：XH 管理目录，或用户明确挂接且校验通过的 `host_directory`。沙盒只是可替换的执行实体。
- Runtime 外侧负责 root/path preflight、能力、策略组装、worker 生命周期与审计；执行 backend 只接收转换后的 policy。
- 工作根按 `spec/workspace/working-root-model.md`：`workspace_roots` 存声明根，Session 可覆盖默认根，Run 创建时冻结根快照；`ExecutionSpec` 与宿主绝对路径不外泄到 Agent/UI。
- 运行时 env 由 CP 按实例允许键、工作区声明与 Job 覆盖解析后显式下发；后端不得读取宿主环境补全；`secretRefs` 不进入 Runtime。
- Runtime 实现字段（`pid`、`wrapperPid`、`policyPath`、`mxcTier` 等）只在 runtime 内部与本地日志可见，不透传到 API。
- MXC 两档能力不得混写：`ProcessContainer` 加 `readwritePaths`/`readonlyPaths` 是路径前缀授权。
  `IsolationSession` 每次 provision 建独立 Windows agent user 与会话，拒绝全部 `policy.filesystem`，其 agent user 与 XH 成员没有映射。

## 5. 后端现状

| 后端 | 状态 | 边界 |
|---|---|---|
| `windows-mxc` | 可用，优先；`maturity: experimental` | ProcessContainer 路径前缀与 IsolationSession PTY |
| `windows-host` | 可用，需用户显式选择 | 只做路径守卫；path scope 仅 advisory，不是进程级隔离 |
| `docker` | 当前不可用 | `managed_import` 保留 identity；产品、测试与默认值关闭 |

- Docker 冻结：新建返回 409 `BACKEND_DISABLED`，既有 docker 工作区的执行、Job 与 chat 返回 503 `BACKEND_DISABLED`，不回退宿主。
- stdio MCP 由宿主子进程承载（`mcp_session.rs`），按 `executionMode` 选 lane；docker lane 已 retired，显式失败，不伪装长驻终端。
- 三者共用 `contractVersion: "v1"`；消费方按 `available`/`reason` 与 `executionMode` 分支，不按后端名拼接传输细节。

## 6. 变更规则

- 契约向「能力扩展」演进，不回退为后端名分支；修改边界须同批更新 CP 默认值与测试组。
- 新增后端只实现契约与 `capabilities()`，缺失能力显式 `UNSUPPORTED`。
