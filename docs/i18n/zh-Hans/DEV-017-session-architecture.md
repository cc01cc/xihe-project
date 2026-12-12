---
title: DEV-017 - Session 架构
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 17
status: active
created: 2026-09-03
updated: 2026-12-12
doc_type: architecture
---

# DEV-017: Session 架构

Session 是服务端的会话容器，可选绑定 Workspace。它把“谁在什么上下文里说了什么、执行了哪一次 run”组织成可恢复的持久事实，而不是只存在浏览器内存里的界面状态。

读本篇时抓住一条主线：CP 负责持久事实，UI 只做投影；任何状态先问权威在哪，再决定缓存和清理。

本册只讲架构与边界；Session 契约以 `spec/session/` 为准，实现以 CP 代码为准。

## 1. 领域模型

Session 不是一条孤立的聊天记录，而是一组相互引用的对象。

| 概念 | 说明 |
|---|---|
| Session | 对话容器；根或派生 |
| Branch | 会话内上下文路径；每 Session 恰有一个 root |
| Message | 可见历史；按 branch 读取 |
| ChatRun | 一次执行；有独立终态 |
| Participant | 人类或 Agent；决定读权限与归因 |
| Follow-up | durable 队列；与消息分离 |

派生 Session 由 `kind=spawn/fork` 与父 Session/Run 标识确定；root Session 的四个父字段全为 NULL。

context template 三元组必须全空或全非空。未绑定模板是显式状态，不是“看起来像没配”。

### 1.1 投递与默认收件人

投递决定一次发送会创建哪些 Run，也决定下一轮的默认收件人是谁。

- `messages.delivery` 是 TO/CC 的持久载体，形如 `{"to":[...],"cc":[...]}`，存 participant id。
- 早期消息与内部 wake prompt 可能没有该记录；读取面视为“无投递”，不伪造默认受众。
- 省略 `toParticipantIds` 时，CP 使用会话默认 TO 集；显式空数组是 message-only，不创建 Run。
- 每个 AGENT TO 目标各起一个 Run；CC 与 HUMAN TO 只通知，不产生 Agent 回复。
- 成功创建 Agent Run 的发送会把本轮有效 TO 写成下一次默认；message-only 不改写默认值。
- 工作区模板是 `agent-config.defaultParticipants`，只影响之后新建的会话，不改已有会话。

## 2. 状态归属

同一个状态只有一个权威。先确定它在 CP、UI、URL 还是 localStorage，再决定缓存与清理。

| 状态 | 权威 | UI 的职责 |
|---|---|---|
| Session 列表 | CP | store 缓存 |
| Message 历史 | CP | 按 session 加 branch 读取 |
| Run 状态 | CP | SSE 与快照投影 |
| 输入草稿 | UI | 不持久化到 CP |
| 布局宽度 | UI | localStorage |
| 选中 Session | URL | store 派生 |

UI 不把登录响应里的 workspace 当用户选择。

切工作区时清掉 workspace-scoped 缓存：旧工作区的异步响应晚到，就会污染新工作区。

## 3. Store 边界

前端采用共享 store 加视图分离：每个 store 有明确职责，也有明确不负责的面。

| store | 职责 | 不负责 |
|---|---|---|
| `sessionStore` | 会话列表、当前会话、参与者 | 消息正文分页 |
| `chatStore` | 消息 parts、live 气泡、run 分流 | 会话元数据 |
| `workspaceStore` | 工作区、文件树、布局 | 聊天消息 |
| `settingsStore` | 配置层与锁定 | 会话内容 |

跨 store 同步只走显式事件或函数，不在 store 之间互相 import 内部状态。这样依赖方向可见，不会被隐式共享状态绑死。

## 4. 传输

Chat 与 Workspace 各有一条 SSE 流，两者互相独立。

- Chat SSE 是持久连接，每个 session 单活，事件按 `runId` 分流。
- Workspace SSE 独立，按 workspace 订阅。
- 收到 401 清 token 并跳登录；不在 401 后循环重试。
- `done` 只结束当前 run；心跳不进业务气泡。

## 5. 嵌入与切换

Chat 是 Workspace feature 内的 Session 视图，没有独立 `/chat` 路由。

- 切 Session 走导航面板；旧会话的 SSE 保持连接或按策略断开。
- 切 Workspace 必须丢弃旧 workspace 的异步响应。
- 移动端用 Sheet 加底部抽屉，复用同一套 store 语义，不另造状态。

## 6. 扩展约定

扩展前先按下表确定归属与约束。

| 扩展面 | 规则 |
|---|---|
| 状态 | 归属四选一：CP、UI store、URL、localStorage |
| 跨视图同步 | 复用既有事件，不新造全局 bus |
| 持久字段 | 先查 CP schema，UI 不先造本地格式 |
| 派生 Session | 写清父边与清理策略 |

## 7. 测试矩阵

下表按架构面列出必须覆盖的用例。

| 面 | 用例 |
|---|---|
| 会话创建 | root branch 存在、workspace 归属正确 |
| 派生 | spawn/fork 父边、kind、清理 |
| 并发 | 同会话多 run 分流、done 只收敛自己 |
| 权限 | participant 读面、写面 403/404 |
| 恢复 | 重连后快照恢复、gap 走 snapshot_required |

用例跑真实 CP 或受控 fake；不用内存状态假装持久化。
