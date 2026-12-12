# Session 会话线（conversation thread）

> 契约状态：`active`
> 实现状态：`partial`。`user` 与 `agent` scope 已实现；`workspace` scope 在服务层 fail-closed。
> Profile：`protocol`
> Owner：CP/Session owner
> 消费者：CP thread API、Session 创建/读取路径、UI composer 与 sidebar
> 更新日期：2026-12-12

## 1 术语与边界

- **会话线（thread）**：跨 Session 延续的一段对话；`1 thread : N sessions`。
- Session 仍是工作现场：文件、checkpoint 与 Run 隔离不因 thread 改变。
- **scope**：线程按哪一层寻址，取值 `user`、`agent` 或 `workspace`。
- 本契约不引入消息表、群组概念或新的授权原子；消息仍归 Session，scope 只存在线程实体上。

## 2 数据形状

`conversation_threads`：

| 列 | 语义 |
|---|---|
| `id` | 线程 UUID |
| `scope_type` | `user` / `agent` / `workspace`，由 DB CHECK 约束 |
| `scope_id` | 多态 UUID；`user` 指用户，`agent` 指 Agent principal |
| `created_by_user_id` | 创建者 |
| `title` | 可选标题 |
| `created_at` / `updated_at` | 时间戳 |

`sessions.conversation_thread_id` 是 nullable UUID，FK `ON DELETE SET NULL`，并带部分索引。
Session 可以不属于任何线程；attach 只写这一列，不改变 Session 的其他行为。

## 3 可见性与写入

| scope | 读 | 创建 / attach |
|---|---|---|
| `user` | 只有 `created_by_user_id` 本人可读；其他用户得到 404 | `scope_id` 必须是当前用户 |
| `agent` | 只有该 agent principal 的创建者可读；其他用户得到 404 | principal 必须存在、actively usable，且由当前用户创建 |
| `workspace` | 一律 `403 THREAD_SCOPE_UNRESOLVED` | 创建与 attach 同样 403 |

attach 语义：

- 只有 Session owner 可以把 Session attach 到线程，否则 `403 THREAD_WRITE_FORBIDDEN`。
- 同一线程重复 attach 返回 200 且 `changed=false`。
- attach 到另一线程会覆盖旧关系；旧线程只解绑，不级联删除。
- 读取路径不得用角色名、`isInstanceAdmin` 或 capability 字符串特判 scope。

## 4 API

| 方法与路径 | 语义 |
|---|---|
| `POST /api/v1/conversation-threads` | 创建线程，body `{scopeType, scopeId, title?}` |
| `GET /api/v1/conversation-threads/{threadId}` | 读取线程与 `sessions[]` |
| `POST /api/v1/conversation-threads/{threadId}/sessions` | attach Session，body `{sessionId}` |

错误码：

- `400 THREAD_SCOPE_INVALID`：scope 枚举或形状不合法，或 `scopeId` 不指向合法主体。
- `403 THREAD_SCOPE_UNRESOLVED`：`workspace` scope。
- `403 THREAD_WRITE_FORBIDDEN`：scope 不属于当前用户，或 attach 非本人 Session。
- `404 THREAD_NOT_FOUND`：线程不存在或不可见。
- `404 SESSION_NOT_FOUND`：attach 的 Session 不存在。

## 5 不变式

- Session 创建路径不变；thread 只能通过 attach 建立。
- scope 是通信寻址，不是授权作用域；不进入 `role_bindings` 或 `grants`，也不替代 `GrantAuthorizationService`。
- `workspace` scope 当前不可解析；不得用角色名或能力字符串临时放行。
- 线程可见性只由 creator 决定，不因 Session 被 attach 而扩大。

## 6 验证映射

- 访问与 attach：`ThreadAccessService`、`ConversationThreadMvpIntegrationTest`。
- 静态约束：`ThreadScopeResolutionScanTest` 禁止角色名特判。
- wire：`spec/protocol/http/src/paths/` 的 conversation-thread 路由与 schema。
