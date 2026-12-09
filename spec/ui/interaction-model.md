# UI 交互模型

> 契约状态：`proposed`  
> 实现状态：`partial`  
> Profile：`ui`  
> Owner：UI + 跨边界 owner  
> 消费者：UI、CP、Agent、Session、Workspace、可访问性审查者  
> 来源：PLAN-0388、PLAN-0401、DEV-010/017、UI stores/SSE/E2E  
> 更新日期：2026-12-03

## 范围

本文冻结 XH 产品特有的跨页面、跨 Session/Workspace、跨 ChatRun/Approval 用户动作与可观察状态。
六维判据、交互模态、无障碍基线、布局/断点、证据分级与 audit playbook 以根池 `ui-review` skill 为准；
本文不复制通用判据。具体 feature 页面流程、OpenAPI/SSE wire schema 与视觉截图 baseline 不归本文。

## 层级与入口

- 全局层级固定为 **工作台 > 工作区 > 会话**。
- 工作台是全局 picker；不得成为工作区页签，也不得把实例层/用户层塞进工作台层级。
- 工作区根页可以显示会话索引，但不得显示具体会话内容。
- 具体会话只在工作区的 `session/:sessionId` 子路由（当前 `/workbench/:workspaceId/session/:sessionId`）。
- 从首页出发，每个合法页面都必须有可见、可理解、可键盘聚焦的入口。
- 不得要求用户手输 URL、依赖书签、开发者知识或历史深链才能到达合法页面。
- 返回、面包屑、关闭、取消都必须给出明确的上一级或退出路径，不形成死路。
- 移动端、抽屉、弹窗、侧栏、下拉和权限受限用户不得破坏可达性。
- 外部深链可以保留，但不能是唯一入口；不得为“路由可达”硬塞隐藏按钮或调试入口。

## Surface map

| Surface | 用户动作 | canonical 数据源 | UI 本地视图 |
|---|---|---|---|
| Workbench | 选择工作区、进入全局模块 | CP Workspace API | `WorkspacePicker` |
| Workspace | 打开工作区、查看会话索引 | CP Workspace + Workspace SSE | `useWorkspaceStore` |
| Session | 新建、切换、发送、停止、重试 | CP Session/ChatRun + Chat SSE | `useSessionStore` |
| Chat stream | 查看 tool/diagnostic、审批 | CP ChatRun + owner-domain history | `useChatStore`、`useAgentStore` |
| Approval | 查看、批准、拒绝、保存规则 | CP approval/policy API + SSE | `ApprovalModal` |
| Calendar | 计划/实际视图、改期、取消 | CP Calendar API | `CalendarView` |
| Global feedback | loading/error/reconnect/empty | Problem Details/SSE/transport | status region、Toast |

## Workspace-first 导航归属

- 工作区是会话的父级上下文；会话是工作区的子入口，不构成并列的一级导航。
- 未知或遗留路径由 catch-all 恢复到工作台/工作区落地页，不得呈现空白未匹配路由。
- `workspaceId` 未就绪时，新建/切换/跳转类动作必须先解析当前工作区再执行 guard。
- 切换工作区允许切走在飞 ChatRun：断开该会话的 Chat SSE 订阅，回切时重连并回放终态。
- Session 永不 rebind 到另一工作区。
- 移动端（≤767px）不挂载对话列；会话经 MobileChatSheet 进入，入口控件依赖当前会话已存在。
- 普通 Chat（`toolMode=none`）与 Workspace Chat（`toolMode=workspace`）是 CP 按会话授予推导出的运行能力差异，不构成两个一级导航入口；UI 不提交 `toolMode`。

## 状态语义

| 状态 | 进入 | 可见反馈 | 允许动作 |
|---|---|---|---|
| `loading` | 请求未完成 | skeleton/disabled/status | 取消或等待 |
| `error` | Problem Details 或本地解析失败 | inline error + Toast | retry、返回、重新输入 |
| `reconnecting` | SSE 非 fatal 断开 | 连接状态提示 | 等待恢复或停止 |
| `awaiting_approval` | CP pending approval | Modal/summary | approve/reject/close |
| `dispatch_unknown` | CP dispatch uncertain | 状态不确定提示 | refresh/status query |
| `empty` | 合法空集合或无 Workspace | 空态和唯一入口 | create/import/refresh |
| `disabled` | loading/invalid/capability gate | disabled/inert + 原因 | 修正输入或等待 |
| `completed` | durable/response 已确认 | 成功内容/状态 | follow-up、navigate |
| `partial/ambiguous` | 不完整或不确定终态 | 明确 partial/ambiguous 文案 | 查看状态、人工确认、重试 |

- `dispatch_unknown` 不表示 approved，也不允许 UI 直接重发同一 decision；UI 先刷新 pending/run status。
- 服务端确认仍 `pending` 时，用户可基于同一 requestId 重新决策；返回 terminal 时移除 Modal 并保留结果。
- Close 不等于 reject；Approval Modal 关闭不改变 Approval state。

动作闭环不在这里重复：每次点击的可观察结果、错误恢复与禁用语义按 `ui-review` 的反馈与可用性判据执行。
XH 只额外要求：字段由 types/OpenAPI/事件事实源提供，optimistic state 不得被当作成功事实。

## 跨域不变式

- `sessionId` 只定位 Chat Session/Chat SSE；`workspaceId` 只定位 Workspace/Workspace SSE；二者不得互充。
- UI store 只做本地视图（非权威）；Session/ChatRun/MCP invocation/Approval/Workspace Job 终态由对应 domain owner 决定。
- Chat SSE 的 `done` 只结束当前 run，不关闭持久 Session SSE；Workspace event 不进入 Chat bubble。
- Mock E2E 只验证确定性 UI 分支，不能成为真实链路、持久化或权限完成证据。

## 验证映射

- 通用六维与证据分层：根池 `ui-review` skill。
- 动作矩阵：PLAN-0388 `evidence/action-matrix.md`。
- Session/Agent/Workspace 边界：`../session/`、`../agent/`、`../security/` 与 Workspace proposed SPEC。
- 真实浏览器闭环：PLAN-0388 T3/V5/V6。
- Workspace-first 导航落地：PLAN-0401 `spec/ui-shell.md` 草案与 `evidence/browser-flows.md`。
