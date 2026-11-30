---
title: DEV-016 - MCP 架构
description: MCP 请求从 Agent 到 CP、再到 Runtime 或外部 server 的路由与执行边界。
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 16
status: active
created: 2026-06-03
updated: 2026-11-30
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

## 6. 会话权限快照

`sessions.agent_permissions_snapshot` 在建会话时冻结。之后修改 workspace agent cap 只影响新会话；既有会话继续按旧快照授权。

诊断时第一步应比对“这个会话”的快照，而不是当前 cap。否则会把历史会话的正确行为误判成权限 bug。

## 7. stdio 与配置同步

stdio server 由 CP 管配置，Runtime 起会话。容器内 bridge 已在 PLAN-0347 退役；当前由 CP 直连或 Runtime 执行。

配置变更后由 CP 同步到 Runtime；运行中的 run 使用 admission 时的快照。

`mcp-init` 不是 Session；Run 或 Invocation 的 headers 不会把 User caller 转成 Agent。

## 8. 工具清单

Runtime 工具的权威是握手时返回的清单，不在文档抄快照。需要核对时先起栈，再读真实响应：

```powershell
mise run dev:host
curl.exe -s http://127.0.0.1:12631/api/v1/mcp -H "Authorization: Bearer <token>"
```

文档只列稳定分组：文件读写、目录浏览、命令执行、Job、Checkpoint、事件。

## 9. 已知边界

- 共享工作区 v1 没有文件锁；靠 fork、branch、先声明再改与 checkpoint 协作。
- MCP 会话与 run 的关联必须真实；不能用请求头伪造。
- CP 自有网关 id 没有 catalog 行，不追加 `mcp:` 通道资源。
- 内置工具不受通道闸影响。
