# Runtime MCP Session 生命周期

> 契约状态：`proposed`  
> 实现状态：`implemented`  
> Profile：`lifecycle`  
> Owner：Runtime/MCP owner  
> 消费者：CP Runtime client、Agent MCP adapter、Workspace lifecycle

## 边界

Runtime MCP session 是某个 stdio MCP server 的执行承载，不是 Chat Session、ChatRun 或 Agent principal。

进程落点按 Workspace 的 `executionMode` 决定：

| executionMode | stdio MCP 进程 | 说明 |
| --- | --- | --- |
| `windows-host` | Windows 宿主进程 | 产品默认；路径范围只是 advisory，不是 OS 事实 |
| `windows-mxc` | Windows 宿主进程 | 进程落点在宿主；MXC 路径 policy 只约束命令执行面，不把该进程伪装成已隔离 |
| `docker` | 不启动 | 返回 `503 CAPABILITY_UNAVAILABLE`，不得回落宿主 |

唯一 key 是 `(workspaceId, serverId, lane)`。lane 变化必须重建会话；不同 Workspace、server 或
executionMode MUST 使用不同 session。

## 状态

Runtime 当前状态为：

`starting → ready → restarting → failed → stopped`

失败重启使用 1/5/15 秒退避和有限预算；预算耗尽进入冷却/failed，不能静默创建第二个 session。

## 规范条款

- Runtime MCP session 在 `windows-host`/`windows-mxc` 下 MUST 以宿主子进程运行，不向 CP/Agent 泄漏
  Docker 或 transport 细节；`docker` 模式 MUST 以 `503 CAPABILITY_UNAVAILABLE` 显式失败，不得回落到宿主。
- `windows-mxc` lane 与 `windows-host` 共用同一宿主 spawn，不单独施加 MXC policy；
  该 lane 不是“MXC 隔离后的 MCP”。
- v1 请求 MUST FIFO 单飞；JSON-RPC response 只能按 request `id` 配对，无 id notification 不得充当响应。
- Workspace cleanup、容器重建或 server config removal MUST 停止对应 session 并释放进程资源。
- session unavailable、frame overflow、process exit 和 timeout MUST 返回显式错误；
  不得回退到默认 Workspace 或其他 server session。
  错误码以 `MCP_SESSION_UNAVAILABLE` / `MCP_SESSION_FAILED` / `MCP_SESSION_BUSY` 为准。
- Runtime MCP session 不负责 User/Agent authorization；CP 下发的 Workspace/能力输入必须在调用链上游完成校验。

## 恢复与资源边界

- server process 退出后由 Runtime session driver 按预算重启；`failed` 冷却期间请求显式失败。
- 进程终止使用既有 cleanup/kill 路径；不能因请求 timeout 留下孤儿 session。
- MCP frame 上限、超时和 capability probe 以 Runtime `mcp_session.rs` 为事实源。

## 验证映射

- Runtime 实现与测试：`packages/runtime/src/mcp_session.rs`、`packages/runtime/src/mcp_session/tests.rs`。
- 与 Chat Session/ChatRun 的边界：`spec/session/chat-session.md`、`spec/session/chat-run-operation.md`。
- 跨 CP/Runtime/Agent 链路：`spec/architecture/communication.md` §1、§3。
