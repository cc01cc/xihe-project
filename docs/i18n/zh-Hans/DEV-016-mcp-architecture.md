---
title: DEV-016 - MCP 架构
description: MCP 请求从 Agent 到 CP、再到 Runtime 或外部 server 的路由与执行边界。
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 16
status: active
created: 2026-06-03
updated: 2026-12-12
doc_type: architecture
---

# DEV-016: MCP 架构

MCP 是 Agent 使用工具的协议通道。Agent 不直接连接后端，只认 CP 的一个逻辑入口；CP 负责解析工具名、授权与路由。

CP 居中的代价是它必须知道工具名与后端的映射；收益是凭据、权限与审计只有一个发生点。CP 侧授权与审计见 DEV-014，Runtime 的 MCP 会话见 DEV-015。

## 1. 三层路由

```mermaid
flowchart LR
    A["Agent 工具调用"] --> CP["CP /api/v1/mcp"]
    CP --> OWN["CP 自有工具"]
    CP --> RT["Runtime"]
    RT --> SYS["系统工具"]
    RT --> STD["stdio server（宿主进程）"]
    RT --> REM["remote server"]
```

| 层 | 职责 |
|---|---|
| Agent | `tools/call`；不自带权限词 |
| CP | JSON-RPC 解析、工具名提取、授权、路由、审计 |
| Runtime 或 server | 执行；CP 不依赖 MCP SDK |

CP 自有工具在 CP 内派发，例如 `spawn_agent`、`skill_read` 与 `git_status`。这些工具只在内部服务面注入。

系统工具、stdio 与 remote 由 Runtime 执行。Agent 只连接 CP，不直接接触 Runtime 或外部 server。

## 2. 一次请求怎么走

### 2.1 请求进入

1. Agent 发 `POST /api/v1/mcp`，带 `X-Workspace-Id` 与可选的 `X-Session-Id`。
2. CP 解析调用方：用户 Bearer 走租户上下文，内部服务走 run token。
3. `tools/list` 合并系统工具、CP 自有工具、stdio 工具与 remote 工具，建立 tool 到 server 的映射。

### 2.2 目录与派发

4. 映射默认缓存 5 分钟；sticky 别名落盘，冲突只给新工具加前缀。
5. `tools/call` 按 CP 自有、system、stdio、remote 四路查表路由。
6. pre-dispatch 依次过上下文、会话授予、授权与策略闸。
7. 通过后派发，结果走统一 JSON-RPC 信封。

逻辑 MCP 没有协议会话：CP 不签发也不回传 `mcp-session-id`。入站请求携带该头时，CP 以 403 `MCP_SESSION_INVALID` 拒绝。

`X-Session-Id` 只标识 application Session，不是 MCP 会话。它必须指向与请求同工作区的真实会话；请求头不能把 User caller 变成 Agent。

### 2.3 目录元数据与稳定桥

每个 `tools/list` 条目携带 `_meta.xihe/catalog`，字段固定为 `namespace`、`loading`、`alwaysLoad`、`risk` 与中英 `displayName` / `description`。目录不另建工具表。

`namespace` 取 `core`、`cp` 或 `mcp:<serverId>`；`loading` 取 `eager` 或 `deferred`；`risk` 按 tool face 推导。

开启稳定桥时，首轮 `tools[]` 只含 eager 工具与 `tool_search`、`tool_call`。deferred 的 schema 只作为 `tool_search` 输出返回，调用前必须核对本 Run 的 schema 指纹。

两者复用普通 CP `tools/call` 的授权、审批、审计与 lineage。只有无工作区会话（`toolMode=none`）才不注入；工作区会话即使没有外部 MCP 或 Skill 授予，仍保留内置工具面。

单点开关是 `XIHE_TOOL_SEARCH_ENABLED`，默认开；设为 false 时回退全量表。接口正文见 [`spec/protocol/mcp.md`](../../../spec/protocol/mcp.md) §2.1。

## 3. 工具命名

- 系统工具使用原名，例如 `read_file`。
- stdio 或 remote 工具发生冲突时，加 `serverId__tool` 前缀。
- sticky 规则是冲突只给新者加前缀，永不晋升。

改名不改变权限，因为授权判据是 actionClass 与资源，不是工具名。

## 4. 拒绝信封

pre-dispatch 拒绝返回 HTTP 200 加工具结果信封：

| 字段 | 值 |
|---|---|
| `isError` | true |
| `content` | `Tool error: <CODE>` |
| `structuredContent.code` | 码 |

| 码 | 含义 | 下一步 |
|---|---|---|
| `TOOL_GRANT_DENIED` | 没有权限 | 找管理员授权 |
| `TOOL_CONTEXT_MISMATCH` | 上下文对不上 | 修上下文，重试无用 |

码表是已知码集合，不是白名单；形状合规的未知码原样显示。

拒绝发生在派发前：不建 attempt，也不建 approval。带 tool-call id 的 Agent 调用会先幂等打开 invocation 供上下文校验。

授权或策略拒绝还会向会话 SSE 发 `tool_exec_denied`；需要审批时发 `tool_exec_approval_required`。

## 5. 授权边界

| caller | 授权路径 |
|---|---|
| User Bearer | workspace UI 文件工具面；membership + User grant |
| Agent internal service | workspace 上下文；Agent principal grant |

Agent internal service 必须带 workspace。有 application Session 时按会话归属解析用户；没有 Session 时以 workspace owner 为用户上下文。

Agent durable caller gate 在 grant、approval 与 dispatch 前核验：

- 链：Session → ChatRun → `mcp_invocations(source=agent)`。
- 匹配：owner、workspace、session、run、invocation 与 toolName。
- 状态：run lease 与 invocation 都必须 active。
- 判据不满足：fail-closed，返回 `TOOL_CONTEXT_MISMATCH`。

授权或策略没有明确放行时一律 fail-closed。UI-direct MCP 走独立路径，不复用 Agent 的授权链。

## 6. 会话授予与 Run 冻结

五层模型：

| 层 | 来源 |
|---|---|
| 实例注册表 | 硬边界 |
| 工作区可用池 | 默认 |
| Agent 模板或主体 | 基线 |
| 会话授予 | `session_grants` |
| Run 冻结 | `chat_run_grants` |

会话授予的唯一读写面是 `GET|PUT /api/v1/sessions/{sessionId}/grant`。PUT 是全量替换，`mcpServers`、`toolNames`、`skillIds`、`credentialIds` 四个键必须都出现，并带当前 revision。

`NULL` 表示继承上层，`[]` 表示显式不给；越界选择返回 `*_GRANT_OUT_OF_BOUNDS`，不静默截断。

Run admission 冻结 `chat_run_grants`；绑定 Run 的 `tools/list`、`tools/call`、`skill_read` 与 `acquire_credential` 只读冻结值。缺少冻结时返回 `SESSION_GRANT_NOT_FROZEN`，不回读实时会话。

`toolMode=none` 只表示无工作区会话，不初始化 MCP。工作区会话的空授予是 `workspace` 面里的零个外部工具，不是 `none`。

当前文件根只有 `sessions.working_root_id` 覆盖或工作区默认根，不提供 per-root 多选。

## 7. stdio 与配置同步

实例注册表是 stdio server 的唯一定义与注册点。工作区只维护启用与关闭集合；`/internal/v1/.../stdio-servers` 是 Runtime 拉取的派生投影，不是用户写 API。

配置变更后由 CP 同步到 Runtime；运行中的 Run 使用 admission 时的快照。

stdio v1 的配置没有 `env` 字段。OpenAPI 把带 `env` 的写入声明为 `400 STDIO_ENV_UNSUPPORTED`；Runtime 也不会把配置里的 env 注入会话进程。

`windows-host` 与 `windows-mxc` 下，Runtime 以宿主子进程运行 stdio server。`docker` 模式不启动 stdio MCP，返回 `MCP_SESSION_FAILED`，不得回落到宿主。

`mcp-init` 不是 Session，只是无 Session UI 请求的审计标签。Run 或 Invocation 的 headers 不会把 User caller 转成 Agent。

plugin runner 的 env 是独立生命周期：先 `env_clear`，只保留 OS 白名单键，再叠加 `PluginRunnerSpec.env`；不继承宿主 secret，也不灌入工作区 Job env。

HTTP 与 SSE MCP 不启动子进程，没有进程环境变量注入面。

## 8. 工具清单

Runtime 工具的权威是握手时返回的清单，不在文档抄快照。需要核对时先起栈，再读真实响应：

```powershell
mise run dev
curl.exe -s http://127.0.0.1:12631/api/v1/mcp -H "Authorization: Bearer <token>"
```

文档只列稳定分组：文件读写、目录浏览、命令执行、Job、Checkpoint、事件。

## 9. 已知边界

- 共享工作区 v1 没有文件锁；靠 fork、branch、先声明再改与 checkpoint 协作。
- MCP 会话与 Run 的关联必须真实；不能用请求头伪造。
- CP 自有网关 id 没有 catalog 行，不追加 `mcp:` 通道资源。
- 内置工具不受通道闸影响。
- `windows-mxc` 的 stdio MCP 与 `windows-host` 共用宿主 spawn，尚未单独施加 MXC policy；不能宣称 MCP 进程已隔离。

## 10. 受管 Node 运行时

### 10.1 版本与安装根

安装包不携带 Node。需要 Node 的 stdio MCP 由实例管理员显式安装固定 LTS，不随首启自动下载。

固定版本为 `24.22.3`：

- `win-x64`：`node-v24.22.3-win-x64.zip`，SHA-256 `e612af99f626ab415ea225af6bce5c971feb448cb5cae250bb1c3fa50c5f7d9f`。
- `win-arm64`：`node-v24.22.3-win-arm64.zip`，SHA-256 `b3cc74a295b39d4f273271e96f58c06dd2b35757ca12abec64c7d0598b434f14`。

默认安装根是 `XIHE_DATA_DIR/node/<version>`；未设置 `XIHE_DATA_DIR` 时落在 `%LOCALAPPDATA%\Xihe\instances\default\data\node\<version>`。

不修改系统 `PATH`，不写注册表，不执行安装器，不要求管理员权限。

### 10.2 管理面

管理面统一挂在 `/api/v1/instance/mcp/runtimes/node`，全部要求 `cap:instance:admin`：

- `GET` 读状态、固定下载体积、安装目录、探测版本与 `PATH` 隔离读数。
- `POST /install` 必须带 `confirm=true`；确认前 UI 展示版本与下载体积。
- `DELETE` 只删除受管版本目录。
- `GET|PUT /proxy` 读写 Node 下载代理默认值与边界。
- `PUT /proxy/entry` 保存代理条目并选中。
- `POST /proxy/test` 探测代理；失败返回 `NODE_PROXY_TEST_FAILED`，不回显凭据值。

### 10.3 安装与回滚

- 下载支持 Range 续传与最多 3 次尝试。
- 出网按 `system`、`direct` 或 registry 档位；`system` 读取静态 `HTTP(S)_PROXY`，无代理时直连。
- 离线包用 `cp.mcp.node.archive-path`；镜像用 `cp.mcp.node.mirror-base-url`，且必须是 HTTPS。
- SHA-256、zip 路径与解压上限、`node --version` 全部通过后才原子发布版本目录。
- 校验、解压或探测失败会清理 `.staging`；替换安装失败会恢复上一份可用版本。

### 10.4 stdio 包消费

- `mcp-manifest.json` 的 `runtime.kind=node` 把 `node`、`npx`、`npm` 解析为受管 `node.exe` 与对应 CLI 脚本。
- `runtime.minVersion` 在绑定前与固定受管版本比较；不满足时拒绝绑定。
- 绑定只持久化受管绝对路径与参数；包目录仍是 `cwd`，不继承系统 Node 目录。

### 10.5 已知边界

- Docker 模式下 stdio MCP 不启动，受管 Node 只服务宿主进程。
- 容器内 MCP 启动链路不在本运行时范围；不能在 CP 再造第二套运行时。
