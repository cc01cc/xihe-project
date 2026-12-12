# UI 功能边界

> 契约状态：`proposed`
> 实现状态：`partial`。Workspace、Resources、Org Members、Notifications、Calendar、Scratchpad、Harness 与 Settings 已按 feature 目录组织；app-shell 仍有少量直接读取 feature store 的入口。
> Profile：`architecture`
> Owner：UI owner
> 消费者：UI feature 开发者、app-shell 集成、UI 测试
> 更新日期：2026-12-12

## 范围

本文定义 XH UI 的 feature-first 目录基线、feature 之间的依赖方向，以及 app-shell 与 feature 的集成边界。

本文只定义 UI code owner、目录归属和测试落点，不定义视觉设计、API/SSE wire schema、Session 生命周期或 CP durable 状态。

## 目录基线

`src/features/` 下每个一级目录是一个用户可识别的能力：

| Feature | 拥有的能力 |
|---|---|
| `workspace` | Workspace 页面、文件与环境视图、任务与决策视图、Chat 子能力 |
| `resources` | 模型模板、凭证、MCP、上下文模板与 readiness |
| `org-members` | 组织成员与角色界面 |
| `notifications` | 通知中心 |
| `calendar` | 日历 |
| `scratchpad` | 草稿板 |
| `harness` | Harness 历史浏览 |
| `settings` | 会话授权设置面板 |

一个 feature 目录可以包含 `pages/`、`components/`、`composables/`、`stores/`、`lib/`、`monitor/` 与 `__tests__/`；只创建实际使用的子目录。

Workspace 的 Chat 是 Workspace 的子能力，放在 `features/workspace/chat/`，不单独成为一级 feature。

## 归属规则

- Feature-private code 只被该 feature 使用，且语义归该 feature，默认放入该 feature 目录。
- Shared code 必须有多于一个真实消费者，或属于跨层 wire contract；不得作为未分类文件的默认落点。
- 跨 feature 组合只能使用对方的公开入口（页面、public component、公开 props/events 或公开 action）。
- Feature 不得 import 其他 feature 的 private path；需要共享时先把契约提升为 shared module。
- 路由 URL 与 route name 由 `router/` 唯一定义，feature 页面不自行注册路由。
- 只有独立消费者盘点证明存在明确 owner 后，才把 feature 内实现提升为 shared。

## Workspace 结构

```text
src/features/workspace/
  pages/                 # WorkspaceShell、Workbench、Tasks、Decisions、Environment 等
  components/            # agents、environment、mobile、workbench 与通用私有组件
  composables/           # 文件服务、Workspace Agent 同步、Workspace SSE
  stores/                # Workspace 文件树与编辑器视图状态
  lib/                   # 标题、导航、路由等纯函数
  monitor/               # Workspace 监控视图
  chat/                  # Chat 子能力
    components/          # ChatPanel、消息、审批、Session 列表
    composables/         # SSE 与流解析
    stores/chat.ts       # Session-keyed 本地 view cache
    lifecycle.ts         # 用户切换时的 cache 清理公开 action
  __tests__/
```

`ChatStore` 是按 `sessionId` 索引的本地 view/cache，不拥有 Session、Message 或 ChatRun 的 canonical data；这些仍由 `SessionStore` 与 CP 持有。

`stores/session.ts`、`stores/auth.ts`、`composables/api.ts`、`services/chatTransport.ts`、`types/index.ts`、`i18n/index.ts`、`router/index.ts` 与 `e2e/**` 保持 shared owner，不迁入 feature。

`AuthStore` 只调用 `features/workspace/chat/lifecycle.ts` 的 cache-cleanup 公开 action，不读取 `ChatStore` 内部状态。

## 依赖方向

- `router` 指向 feature 的页面入口，不拥有 feature state。
- Workspace 页面可以组合 Workspace Chat 的公开组件与 composable。
- Chat SSE 在 Workspace feature 内调用 `useWorkspaceAgentSync`；只在 `toolMode=workspace` 且 `isCurrentSession` 为 true 时触发。
- WorkspaceStore 拥有 Workspace 文件树与编辑器视图状态；同步 active-file context 时沿用 SessionStore 的写入路径。
- `lifecycle.ts` 只依赖 ChatStore，禁止反向 import AuthStore 或 WorkspaceStore，避免 module cycle。
- 不创建 event bus、WorkspaceToolCall bridge、第二套 API/SSE 或独立持久化契约。

## 不变式

- `/workspace`、`/workspace/:workspaceId`、`/workspace/:workspaceId/chat/:sessionId` 与 `/workspace/:workspaceId/environment` 的 URL 与 route name 由 `router/` 统一定义。
- API request、auth/workspace header、SSE frame、normalization、错误表现与审批语义以 OpenAPI 和共享 transport 为准。
- `WorkspaceEnvironmentView` 的 raw `hostPath` 只对 instance admin 或对应 Workspace owner 可见；其他用户与 unknown principal 不得在客户端看到该路径。
- Feature 内测试与 feature 代码同目录；跨 feature 的 wire/normalization 测试留在 shared owner。
- 结构整理不改变用户可见行为，也不以文件行数作为拆分理由。

## 验证映射

| 验收点 | 证据 |
|---|---|
| Feature 单测通过 | 从 `packages/ui` 运行 `pnpm run test:unit src/features/<name>` |
| 路径与类型有效 | 从 A03 根运行 `mise run typecheck:ui`、`mise run lint:ui` |
| Workspace 页面可用 | 运行 `node scripts/e2e-host.mjs e2e/real/environment.spec.ts e2e/real/workspace-import.spec.ts --retries=0` |
| Workspace Chat 工具链可用 | 运行 `node scripts/e2e-host.mjs --llm-mode=write_file e2e/real/journey-a.spec.ts --retries=0` |

Host runner 每轮使用隔离 stack；除明确的 `write_file` marker 测试外均用 fake-LLM mode。

## 关联规范

- [UI 交互模型](../ui/interaction-model.md)：state presentation，不负责 feature source ownership。
- [UI 设计系统与状态表现](../ui/design-system.md)：visual/status language，不负责 data ownership。
- [UI 无障碍与键盘契约](../ui/accessibility.md)：focus/keyboard contract，不负责 module placement。
- [Workspace 生命周期与绑定](../workspace/lifecycle.md)：Workspace resource lifecycle 与服务端语义。
