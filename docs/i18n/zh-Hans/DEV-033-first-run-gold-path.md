---
title: DEV-033 - 新手首跑
category: dev-guide
sidebar_order: 33
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-01
updated: 2026-11-30
doc_type: runbook
---

# DEV-033: 新手首跑

这一篇只做一件事：从空白实例走到第一条助手回复。环境安装、运行模式 A 到 E、模块架构与完整测试不在本篇展开，分别见 DEV-002、DEV-001、DEV-020。

成功判据很直接：§3 的步骤全部完成，§5 的检查项都能在界面上看到。

## 1. 前置

| 项 | 要求 |
|---|---|
| 工具链 | Node 24、pnpm 10、Python 3.14、uv、Java 25、Maven 3.9、Rust 1.97.1，由 `mise install` 固定 |
| Docker | 只用于 PostgreSQL，不要起全栈 Compose |
| 目录 | 单 clone，任意目录 |
| 端口 | stack-1：UI 12630、CP 12631、Agent 12632、Runtime 12633、PG 12634 |
| 工作区 | 首启没有工作区，第一步由用户自己建 |

## 2. 启动

```powershell
mise install
mise run setup
mise run dev:host
mise run dev:host:check
```

`dev:host` 不导入配置，也不创建 Provider Connection。停栈用 `mise run dev:host:stop`。

需要多栈时用 `mise run dev:stack -- --stack 2`；槽位表见 DEV-002 的“模式 D”。

## 3. 从空白实例走到首条回复

这里说的“空白实例”是没有工作区，不是没有账号。

CP 只在 `XIHE_SEED_ADMIN=true` 时建 `admin@xihe.local`，并绑成 instance owner 与 `SUPER_ADMIN`。密码来源按起栈方式不同：

| 起栈方式 | 密码来源 |
|---|---|
| `mise run dev:stack` | 自动注入；日志只打来源与长度，不打值，见 DEV-002 §4 |
| `mise run dev:host` | 起栈后先跑 `mise run reset-admin` 显式设置 |

按下面的顺序走：

1. 打开 `http://localhost:12630/login`，用 `admin@xihe.local` 登录。
2. 登录后落在 `/workspace` 空态，显示“创建你的第一个工作区”，工作区条目为 0。
3. 点“创建你的第一个工作区”，存储模式选 `direct_attach`，填宿主目录并读取。
4. 提交后进入 `/workspace/<id>`，显示“工作区暂无文件”。
5. 建 Agent 并绑定，再建会话，进入 `…/chat/<session>`。
6. 在设置页建 chat 连接并 verify 到 `READY`，或使用受控 fake provider。
7. 发一条消息，收到助手气泡；刷新后消息仍在。

`/onboarding` 只用于实例未初始化时创建首个账号。注册不会授予 instance owner 或 `SUPER_ADMIN`。

## 4. 模型与会话

模型连接通过 `POST /api/v1/provider-connections` 创建，返回 201 后还要 verify 到 `READY`。

会话需要钉住连接与模板三元组：`contextTemplateLayer/Id/Version`。UI 建会话会自动带上；直接用 API 建会话时必须自行带，否则返回 `409 API_TYPE_REBIND_REQUIRED`。

## 5. 看到什么算成功

| # | 你会看到什么 | 怎么确认 |
|---|---|---|
| C1 | onboarding 建号成功（没有 seed 管理员时） | 密码必填，提交 201，实例进入已初始化 |
| C2 | 登录后落在空白首屏 | 显示“创建你的第一个工作区”，工作区条目 0 |
| C3 | 建出第一个工作区并进入 | 创建 201，地址为 `/workspace/<id>`，显示“工作区暂无文件” |
| C4 | 刷新页面仍保持登录 | 不出现登录表单，`/auth/me` 返回 200 |
| C5 | 空实例首账号即最高权限 | 导航出现设置与管理入口，权限含 `instance:super` |
| C6 | 建 Agent、绑定、建会话 | Agent 201、绑定 200、会话 201，composer 可见 |
| C7 | 发消息并收到首条回复 | chat 200 或 202 有 `runId`，助手气泡非空，无 `message-error` |
| C8 | 刷新后消息仍在 | 消息条数 ≥2，会话条目仍在 |

## 6. 已知边界

- 首次没有工作区是设计行为，不是初始化失败。
- 发消息返回 `503 LLM_NOT_CONFIGURED` 时，先建连接并 verify 到 `READY`。
- 删除工作区是能力判定：WS_OWNER 或 `cap:workspace:admin`；内容 `delete` 原子不构成凭据，见 DEV-014 §5.1。
- 首跑没有专用 E2E 批次；回归入口与参数以 DEV-020 和 `mise.toml` 为准。

## 7. 故障排查

| 现象 | 原因 | 处理 |
|---|---|---|
| `dev:host` 起不来，端口被占 | 12630 到 12634 被其它栈占用 | `mise run dev:host:check`，或换槽位 |
| 登录后没有工作区 | 设计行为：不再自动创建 | 点“创建你的第一个工作区” |
| 目录读不出来 | 路径不是 Runtime 可见宿主目录，或后端不可用 | 换真实目录；先跑 capabilities preflight 看 reason |
| 建工作区 `409 BACKEND_DISABLED` | 选了 `managed_import` | 改用 `direct_attach` |
| 建工作区 `400 INVALID_REQUEST` | 没带 `storageMode` | 显式传 `direct_attach`、`hostPath`、`executionMode` |
| 发消息 `503 BACKEND_DISABLED` | 目标是既有 docker 工作区 | 新建 `direct_attach` 工作区 |
| 发消息 `409 API_TYPE_REBIND_REQUIRED` | 会话未钉连接与模板三元组 | 用 UI 建会话，或 API 显式带三元组 |
| `POST /local-login` 404 | 本地模式端点已退役 | 改用 `POST /api/v1/auth/login` |

## 8. 分工

| 文档 | 负责 |
|---|---|
| 本文 | 空白实例 → 首个工作区 → 首条回复 |
| USER-001 | 有账号之后的功能使用 |
| DEV-002 | 环境搭建全量、运行模式与调试 |
| DEV-020 | E2E 车道与回归参数 |
