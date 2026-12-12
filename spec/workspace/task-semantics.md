# Workspace 任务板语义（Task Board Semantics）

> 契约状态：`active`
> 实现状态：`implemented`。durable record、CAS 状态机、依赖阻塞、执行链接与完成事件均已落地。
> Profile：`workspace/lifecycle/protocol`
> Owner：CP 任务板（durable record + API）
> 消费者：CP 任务板 API、UI 任务板、Workspace 事件与自动化、Session 任务切片
> 更新日期：2026-12-12

本文件是 Workspace 级任务板的唯一权威。TeamTask 是另一张只读的 Session 树看板，不属于本契约。

## 1 对象边界

- 任务属于一个 Workspace，由 `workspace_id` 唯一归属；不引入 Session 或 Run 作为归属键。
- 任务可以关联 Session、ChatRun 或 Agent principal 作为执行链接，但这些链接不改变任务归属。
- 任务正文不复制决策、公告或其他实体的内容；`refs` 只存 `{kind,id}` 指针。
- 任务编号 `task_no` 在 Workspace 内递增，是对外可读的稳定序号。

## 2 数据模型

### 2.1 `workspace_tasks`

| 列 | 语义 |
|---|---|
| `id` | 任务 UUID |
| `workspace_id` | 归属 Workspace |
| `task_no` | Workspace 内递增序号 |
| `subject` | 标题，1..200 字符 |
| `description` | 描述，最长 16384 字符 |
| `acceptance_criteria` | 验收标准，最长 16384 字符 |
| `status` | `pending` / `in_progress` / `completed` / `deleted` |
| `blocked_by` | JSON 数组，元素为同 Workspace 任务 UUID |
| `refs` | JSON 数组，元素为 `{kind,id}` |
| `owner_kind` | `human` / `agent`，可为空 |
| `owner_principal_id` | 负责人 principal UUID，可为空 |
| `owner_name` | 负责人显示名，最长 128 字符 |
| `created_by_user_id` | 创建者 |
| `completed_by_user_id` | 完成者 |
| `completed_at` | 完成时间 |
| `revision` | CAS 修订号，从 0 开始 |
| `created_at` / `updated_at` | 时间戳 |

约束：

- `status=completed` 当且仅当 `completed_at` 非空。
- `owner_kind` 与 `owner_principal_id` 必须同时为空或同时非空。
- `blocked_by` 与 `refs` 必须是 JSON 数组。
- `owner_kind` 只接受 `human` 或 `agent`。

### 2.2 执行链接

执行链接是独立表，记录任务与 Session、ChatRun、Agent principal 的关联：

| 字段 | 语义 |
|---|---|
| `linkId` | 链接 UUID |
| `sessionId` | 关联 Session，可为空 |
| `runId` | 关联 ChatRun，可为空 |
| `agentPrincipalId` | 关联 Agent principal，可为空 |
| `retired` | 是否已退役 |
| `retiredAt` | 退役时间 |
| `createdAt` | 创建时间 |

一条链接至少提供 `sessionId`、`runId`、`agentPrincipalId` 之一。

## 3 状态与依赖

### 3.1 状态机

```text
pending --start--> in_progress --complete--> completed
   |                   |                        |
   +-------------------+------------------------+--delete--> deleted
```

- `update` 只允许 `pending` 或 `in_progress`。
- `start` 只允许 `pending`，且任务不得处于 blocked。
- `complete` 只允许 `in_progress`。
- `delete` 是软删除，任何未删除状态都可以进入 `deleted`；已删除任务再次删除返回冲突。
- 所有变更都要求 `expectedRevision` 等于当前 `revision`，成功后 `revision` 加 1。

### 3.2 依赖与 blocked

- `blocked_by` 中的任务必须属于同一 Workspace，且不得引用自身。
- 依赖图不得成环；成环由 service 在写入前检测。
- `blocked` 是派生值，不落库：只有 `pending` 任务在任一依赖未 `completed` 时为 true。
- 依赖缺失或无法解析时按 blocked 处理，fail closed。
- blocked 任务不得 `start`，返回 `409 WORKSPACE_TASK_BLOCKED`。

## 4 API 操作

| 方法与路径 | 语义 |
|---|---|
| `GET /api/v1/workspaces/{workspaceId}/tasks` | 列出未删除任务 |
| `POST /api/v1/workspaces/{workspaceId}/tasks` | 创建任务 |
| `GET /api/v1/workspaces/{workspaceId}/tasks/{taskId}` | 读取单个任务，含执行链接 |
| `PATCH /api/v1/workspaces/{workspaceId}/tasks/{taskId}` | `update`、`start` 或 `complete` |
| `DELETE /api/v1/workspaces/{workspaceId}/tasks/{taskId}` | 软删除，`expectedRevision` 走 query |
| `GET /api/v1/sessions/{sessionId}/workspace-tasks` | 列出该 Session 活跃执行链接指向的任务 |
| `POST /api/v1/workspaces/{workspaceId}/tasks/{taskId}/executions` | 添加执行链接 |
| `DELETE /api/v1/workspaces/{workspaceId}/tasks/{taskId}/executions/{linkId}` | 退役执行链接 |

`PATCH` 的 `action` 决定允许的转移：

- `update`：修改标题、描述、验收标准、负责人、依赖与引用。
- `start`：`pending → in_progress`。
- `complete`：`in_progress → completed`，响应体为 `{task, completedEvent}`。

列表接口不返回 `deleted` 任务；按 id 读取仍可返回墓碑，供审计与恢复路径使用。

## 5 授权与审计

- 读取任务要求已认证用户可访问该 Workspace，并命中 `action:read`。
- 写入任务要求已认证用户可访问该 Workspace，并命中 `action:WRITE_WORKSPACE_CONTENT`。
- Session 任务切片先解析 Session 的可读性（`SessionReadAccess`），再返回该 Session 执行链接指向的任务。
- 写操作记录 durable 审计：创建、更新、开始、完成、删除、添加执行链接、退役执行链接。
- 审计 detail 只含 `taskNo`、`linkId` 等定位字段，不复制任务正文。

## 6 完成事件与自动化

任务完成时，CP 在状态 CAS 成功后发布唯一完成事实：

- 事件类型：`workspace_task.completed`。
- `eventKey`：`workspace_task.completed:{taskId}:{revision}`。
- payload 含 `taskId`、`revision`、`workspaceId`、`completedBy`、`completedAt`、`ownerPrincipalId`、`refs`。
- 事件可见范围为 Workspace；来源为 `workspace_task`。

完成前的自动化路由：

- 负责人为 `human`：创建 `NOTIFY_HUMAN` 路由，接收者为任务负责人。
- 负责人为 `agent`：若存在该 agent principal 在同一 Session 的活跃执行链接，且 Session 未归档，则创建 `START_AGENT_RUN` 路由，prompt 要求该 agent 复核完成结果并决定下一步。
- 负责人为空或找不到可用的活跃链接时不创建路由。

## 7 执行链接

添加执行链接时：

- 至少提供 `sessionId`、`runId`、`agentPrincipalId` 之一。
- 提供 `runId` 时，Run 必须存在且属于该 Workspace；若同时提供 `sessionId`，两者必须一致。
- 提供 `sessionId` 时，Session 必须存在且属于该 Workspace。
- 提供 `agentPrincipalId` 时，该 principal 必须已绑定到该 Workspace。
- 完全相同的活跃链接已存在时返回现有任务，不重复创建。

退役执行链接只标记退役，不删除任务或历史链接。

## 8 失败语义

| 错误码 | HTTP | 触发条件 |
|---|---|---|
| `INVALID_REQUEST` | 400 | 字段缺失、格式错误、依赖跨 Workspace、成环、执行链接目标不匹配 |
| `AUTHORIZATION_REQUIRED` | 401 | 未认证 |
| `WORKSPACE_TASK_FORBIDDEN` | 403 | 缺少 Workspace 写权限 |
| `WORKSPACE_TASK_NOT_FOUND` | 404 | 任务或执行链接不存在 |
| `WORKSPACE_TASK_CONFLICT` | 409 | revision 不匹配、状态不允许、重复删除、并发修改 |
| `WORKSPACE_TASK_BLOCKED` | 409 | 依赖未完成时尝试 start |

## 9 验证映射

- 状态机、依赖与 CAS：`WorkspaceTaskSupport` 与 `WorkspaceTaskService` 的单元测试。
- wire 契约：`spec/protocol/http/src/paths/workspace.yaml` 与 `schemas/workspace.yaml`。
- UI 任务板：`packages/ui/src/features/workspace/workspaceTasks.ts` 与任务视图单测。
