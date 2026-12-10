---
title: DEV-016 - MCP 架构
description: MCP 请求从 Agent 到 CP、再到 Runtime 或外部 server 的路由与执行边界。
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 16
status: active
created: 2026-06-03
updated: 2026-12-01
doc_type: architecture
---

# DEV-016: MCP 架构

MCP 是 Agent 使用工具的协议通道。羲和没有让 Agent 直接连接所有后端，而是把 CP 放在中间：Agent 只认一个逻辑入口，CP 负责解析工具名、做授权、路由到真正的系统工具、stdio server 或 remote server。

这样做的代价是 CP 要知道工具名与后端的映射；收益是凭据、权限和审计都只在一个地方发生。CP 侧授权与审计见 DEV-014，Runtime 的 MCP 会话见 DEV-015。

## 1. 三层路由

```mermaid
flowchart LR
    A["Agent 工具调用"] --> CP["CP /api/v1/mcp"]
    CP --> S["系统工具"]
    CP --> STD["stdio server"]
    CP --> REM["remote server"]
    S --> RT["Runtime"]
```

三层职责很清楚：

| 层 | 职责 |
|---|---|
| Agent | 发起 `tools/call`，不自带权限词 |
| CP | JSON-RPC 解析、工具名提取、授权、路由、审计 |
| Runtime 或 server | 执行；CP 不依赖 MCP SDK |

## 2. 一次请求怎么走

1. Agent 发 `POST /api/v1/mcp`。
2. CP 验 session-id HMAC 签名，并从中提取 workspace。
3. `tools/list` 合并系统工具、stdio 工具、remote 工具，建立 tool 到 server 的映射。
4. 映射缓存 5 分钟；sticky 别名落盘。
5. `tools/call` 按三路查表路由。
6. pre-dispatch 过三道闸：上下文、授权、策略。
7. 通过后派发，结果走统一信封。

目录元数据与稳定桥（task-2227）：每个 `tools/list` 条目携带 `_meta.xihe/catalog`，
字段为 `namespace`（`core` / `cp` / `mcp:<serverId>`）、`loading`（`eager` / `deferred`）、
`alwaysLoad`、`risk` 与中英 `displayName` / `description`。不另建工具表。
开启稳定桥时，首轮 `tools[]` 只含 eager 工具与 `tool_search`、`tool_call`；
deferred 的 schema 只作为 `tool_search` 输出返回，调用前必须核对本 Run 的 schema 指纹。
两者复用普通 CP `tools/call`（策略、审批、审计、lineage）；只有无工作区会话（`toolMode=none`）
才不注入。工作区会话即使没有授予任何外部 MCP 或 Skill，仍保留内置工具面。
单点开关是 `XIHE_TOOL_SEARCH_ENABLED`（默认开；false 回退全量表）。
接口正文见 [`spec/protocol/mcp.md`](../../../spec/protocol/mcp.md) §2.1。

## 3. 工具命名

系统工具使用原名，例如 `read_file`。stdio 或 remote 工具发生冲突时，加 `serverId__tool` 前缀。

sticky 规则是“冲突只给新者加前缀，永不晋升”。改名不改变权限，因为授权判据是 actionClass 与资源，不是工具名。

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

码表是已知码集合，不是白名单；形状合规的未知码原样显示。拒绝发生在 dispatch 前：不建 invocation，不起 attempt，也不建 approval。

## 5. 授权边界

| caller | 授权路径 |
|---|---|
| User Bearer | 仅 workspace UI 文件工具面；membership 加 User grant |
| Agent internal service | 必须关联真实 application Session；走 Agent principal grant |

Agent durable caller gate 在 grant、approval 与 dispatch 前核验：
Session → ChatRun → `mcp_invocations(source=agent)`，匹配 owner、workspace、session、run、invocation 与 toolName，并要求 run lease 与 invocation active。

verdict 为空一律 fail-closed。UI-direct MCP 走独立路径。

## 6. 会话授予与 Run 冻结

五层模型：实例注册表 / 硬边界 → 工作区可用池 / 默认 → Agent 模板 / 主体基线 → 会话授予 → Run 冻结。
会话授予的唯一写路径是 `GET|PUT /api/v1/sessions/{sessionId}/grant`，落 `session_grants`。
读面返回生效值、`sources`、`available`、`fileRoot` 与推导出的 `toolMode`。
`NULL` 表示继承上层，`[]` 表示显式不给；越界选择返回 `*_GRANT_OUT_OF_BOUNDS`，不静默截断。
Run admission 冻结 `chat_run_grants`；绑定 Run 的 `tools/list`、`tools/call`、`skill_read`、
`acquire_credential` 只读冻结值。
缺少冻结时返回 `SESSION_GRANT_NOT_FROZEN`，不回读实时会话。
`toolMode=none` 只表示无工作区会话，不初始化 MCP，也不注入 Skill 目录；目录与 `skill_read`
仍必须同层。工作区会话的空授予是 `workspace` 面里的零个外部工具，不是 `none`。
MVP 的文件根只有 `sessions.working_root_id` 覆盖或工作区默认根，不提供 per-root 多选。

## 7. stdio 与配置同步

stdio server 由 CP 管配置，Runtime 起会话。容器内 bridge 已在 PLAN-0347 退役；当前由 CP 直连或 Runtime 执行。

v1 的 stdio 配置不接受 `env`：实例 MCP 注册表的写入口返回 `400 STDIO_ENV_UNSUPPORTED`。
Runtime 目前不会把配置里的 env 注入会话进程，静默保存会制造
“配置已写但实际未生效”的假象。后续若支持，只允许实例允许键与 `secretRefs`，并进入 spec hash。

实例注册表是唯一定义与注册点；工作区只维护启用/关闭集合，`/internal/v1/.../stdio-servers`
只是 Runtime 拉取的派生投影，不是用户写 API。配置变更后由 CP 同步到 Runtime；
运行中的 run 使用 admission 时的快照。

`mcp-init` 不是 Session；Run 或 Invocation 的 headers 不会把 User caller 转成 Agent。

plugin runner 的 env 是独立生命周期：只来自 `PluginRunnerSpec.env`，仍先 `env_clear`，
不继承宿主 secret，也不灌入工作区 Job env。HTTP/SSE MCP 只有 endpoint、header 和 credential，
没有进程环境变量注入面。

## 8. 工具清单

Runtime 工具的权威是握手时返回的清单，不在文档抄快照。需要核对时先起栈，再读真实响应：

```powershell
mise run dev
curl.exe -s http://127.0.0.1:12631/api/v1/mcp -H "Authorization: Bearer <token>"
```

文档只列稳定分组：文件读写、目录浏览、命令执行、Job、Checkpoint、事件。

## 9. 已知边界

- 共享工作区 v1 没有文件锁；靠 fork、branch、先声明再改与 checkpoint 协作。
- MCP 会话与 run 的关联必须真实；不能用请求头伪造。
- CP 自有网关 id 没有 catalog 行，不追加 `mcp:` 通道资源。
- 内置工具不受通道闸影响。

## 10. 受管 Node 运行时

安装包不携带 Node。需要 Node 的 stdio MCP 由实例管理员显式安装固定 LTS，不随首启自动下载。

固定版本与宿主架构：

- `win-x64`：`node-v24.22.3-win-x64.zip`，SHA-256 `e612af99f626ab415ea225af6bce5c971feb448cb5cae250bb1c3fa50c5f7d9f`。
- `win-arm64`：`node-v24.22.3-win-arm64.zip`，SHA-256 `b3cc74a295b39d4f273271e96f58c06dd2b35757ca12abec64c7d0598b434f14`。
- 默认安装根：`%LOCALAPPDATA%\Xihe\runtimes\node\<version>`。
- 不修改系统 `PATH`，不写注册表，不执行安装器，不要求管理员权限。

管理面只有一条运行时链：

- `GET /api/v1/instance/mcp/runtimes/node` 读状态、固定下载体积、安装目录、探测版本与 `PATH` 隔离读数。
- `POST /api/v1/instance/mcp/runtimes/node/install` 必须带 `confirm=true`；确认前 UI 展示版本与下载体积。
- `DELETE /api/v1/instance/mcp/runtimes/node` 只删除受管版本目录。
- 三个端点都要求 `cap:instance:admin`。

安装与回滚：

- 下载支持 Range 续传与最多 3 次尝试；出网按 D-2034 的 `system`/`direct` 档位，`system` 读取静态 `HTTP(S)_PROXY` 并在无代理时直连。
- 离线包用 `cp.mcp.node.archive-path`；镜像用 `cp.mcp.node.mirror-base-url`；镜像必须是 HTTPS。
- SHA-256、zip 路径与解压上限、`node --version` 全部通过后才原子发布版本目录。
- 校验、解压或探测失败会清理 `.staging`；替换安装失败会恢复上一份可用版本。

stdio 包消费：

- `mcp-manifest.json` 的 `runtime.kind=node` 把 `node` / `npx` / `npm` 解析为受管 `node.exe` 与对应 CLI 脚本。
- `runtime.minVersion` 在绑定前与固定受管版本比较；不满足时拒绝绑定。
- 绑定只持久化受管绝对路径与参数；包目录仍是 `cwd`，不继承系统 Node 目录。

已知边界：

- 当前 stdio MCP 会话在 workspace 容器内执行；宿主受管 Node 目录尚未挂入容器。
- 因此 `node --version`、`PATH` 隔离与失败清理已在宿主验证；容器内真实启动链路仍是 `UNMEASURED`。
- 该最后一跳应由 Runtime/容器接线卡完成，不能在 CP 再造第二套运行时。
