---
title: DEV-033 - 新手首跑
category: dev-guide
sidebar_order: 33
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-01
updated: 2026-12-01
doc_type: runbook
---

# DEV-033: 新手首跑

这一篇只做一件事：从空库走到第一条消息和第一条 Lead 回复。
用户只做两步：确认管理员凭据、填写 DeepSeek key；其余由首装种子完成。

成功判据很直接：§3 的步骤完成，§4 的检查项都能在界面上看到。

## 1. 首装目标

| 步骤 | 用户动作 | 系统完成 |
|---|---|---|
| 1 | 打开首启页，复制或修改管理员凭据 | 种子管理员成为 instance owner 与 `SUPER_ADMIN`；记录首启待确认标记 |
| 2 | 粘贴 DeepSeek key 并提交 | 更新既有 `deepseek/default` 连接，verify 到 `READY`，取模型，写默认 profile |
| 3 | 点“新建会话” | 使用默认工作区、`Lead` 默认 Agent、`deepseek-flash` 默认模型 |
| 4 | 发送消息 | 无 To/CC 只落消息；To `Lead` 才创建 Agent Run |

管理员凭据可改可不改，不强制改密。
首装完成后系统应有：

| 对象 | 数量与读数 |
|---|---|
| 默认工作区 | 1 个，名称为 `Default workspace`，`storage_mode=direct_attach` |
| 实例连接 | 2 条，`deepseek` 与 `opencode-go`，`connection_key=default`，初始 `UNVERIFIED` |
| Agent | 3 个，`Lead` / `WorkerA` / `WorkerB`，默认模型均为 `deepseek/deepseek-flash` |
| 默认 Agent | `agent-config.defaultAgentPrincipalId` 指向 `Lead` |
| 默认 Skill | 3 个 starter Skill 绑定到 `Lead` |

默认工作区在 Runtime ready 后由首装种子回填。
它的默认目录位于用户数据根下的 `workspaces/default`（由 `XIHE_DATA_DIR` 或 `XIHE_WORKSPACE_HOST_ROOT` 决定），不会写入安装目录。
种子状态是分组持久化的，单个分组失败不会阻止其它分组重试。

## 2. 启动

打包启动器启动后打开 `http://127.0.0.1:<port>/`。
原生打包仍在验证，实际端口与数据根以安装器输出为准。

开发栈使用：

```powershell
mise install
mise run setup
mise run dev
mise run reset-admin
```

开发栈管理员默认为 `admin@xihe.local`。
`mise run reset-admin` 会把口令写到 `.local/dev/admin-password`。
能在 data root 定位时，同一口令也会同步到 `<data-root>/secrets/admin-credentials.json`。
停栈用 `mise run dev:stop`；多栈用 `mise run dev:stack -- --stack 2`，槽位见 DEV-002。

## 3. 两步首装

### 3.1 第一步：确认管理员凭据

1. 打开 UI。存在首启待确认标记时，入口转到 `/onboarding?firstRun=1`。
2. 页面显示账号与一次性口令，可复制；也可以改成自己的口令，但不强制。
3. 点“返回登录”，用该账号登录。
4. 登录后进入第二步；不需要先创建工作区。

没有种子管理员的路径见 §5。

### 3.2 第二步：填写 DeepSeek key

1. 登录成功后进入 `/onboarding?providerSetup=1`。
2. 粘贴 DeepSeek key，提交。
3. 页面更新既有实例连接 `deepseek/default`，verify 到 `READY`，读取模型并选择 `deepseek-flash`。
4. 页面写入实例层 `model-config.profile`，显示“配置完成，默认模型为 deepseek-flash”。
5. 点“进入工作区”。

## 4. 看到什么算成功

| # | 你会看到什么 | 怎么确认 |
|---|---|---|
| C1 | 首启页显示管理员账号与一次性口令 | `GET /api/v1/bootstrap/first-run-account/status` 返回 `pending=true`；口令可见、可复制 |
| C2 | 登录后直接进入默认工作区 | `GET /api/v1/workspaces` 恰好 1 条，名称为 `Default workspace` |
| C3 | DeepSeek 连接可用 | 连接 `deepseek/default` 状态为 `READY`，实例层 `model-config.profile` 指向 `deepseek-flash` |
| C4 | 默认 Agent 是 Lead | `GET /api/v1/workspaces/{id}/agents` 返回 3 个 Agent，且 `Lead` 的 `isDefault=true` |
| C5 | 新会话不需要手选 Agent | 点“新建会话”直接创建，`session.agentPrincipalId` 为 `Lead` |
| C6 | 无 To/CC 只落消息 | `POST /api/v1/chat` 返回 202，`status=message_only`，`runId=null`，无助手回复、无 provider 引导弹窗 |
| C7 | To Lead 创建 Agent Run | 同一会话选中 `Lead` 发送，返回 `runId`，随后出现助手回复 |

## 5. 已知边界

- `XIHE_SEED_ADMIN=false` 时没有可披露的种子管理员；`/onboarding` 显示建号表单，首个账号在同一事务内成为 instance owner 与 `SUPER_ADMIN`。
- 首装没有工作区不再是设计行为；默认工作区是种子的一部分，Runtime ready 后才可创建。
- 无 To/CC 的消息只落库，不产生 Agent Run；这是正常行为，不是丢消息。
- 种子分组未完成时 UI 显示进度或重试入口，不返回假工作区 id。
- 打包安装包的完整首跑仍以真实 E2E 读数为准；本文只描述当前契约与操作路径。

## 6. 故障排查

| 现象 | 原因 | 处理 |
|---|---|---|
| 打开 UI 没有首启页 | 首启标记已确认，或本路径没有种子管理员 | 用 `GET /api/v1/bootstrap/first-run-account/status` 看 `pending`；`seed-admin=false` 时走建号表单 |
| 口令丢了 | 一次性口令已披露或账号已改写 | 运行 `mise run reset-admin`，读 `.local/dev/admin-password` 或 `admin-credentials.json` |
| DeepSeek verify 失败 | key 错误、网络不可达或 base URL 不对 | 看页面错误码；连接保持 `UNVERIFIED`，可到实例设置修正后重试 |
| 登录后停在选择器 | 种子未完成，或账号可见多个工作区 | 看 seed 状态；恰好 1 个工作区时才自动进入 |
| 新会话仍要求选 Agent | `defaultAgentPrincipalId` 未写入或指向失效主体 | 检查首装种子的 `defaultAgentSet` 分组，或在 Agent 页重设默认 |
| 无 To 消息没有回复 | 这是 message-only 的正常结果 | 需要回复时选中 `Lead` 再发送 |
| To Lead 返回 `409 LLM_NOT_CONFIGURED` | DeepSeek 未 `READY`，或默认 profile 缺失 | 重新跑第二步或到实例设置补齐连接与 profile |
| 发送到 Agent 返回 `PROVIDER_REQUIRED` | 目标 Agent 缺模型或连接 | 会话仍可创建；检查该 Agent 与实例 profile |

## 7. 分工

| 文档 | 负责 |
|---|---|
| 本文 | 空库 → 管理员凭据 → DeepSeek key → 默认工作区 → 新会话 → 首条消息/Lead 回复 |
| USER-001 | 有账号之后的功能使用 |
| DEV-002 | 环境搭建全量、运行模式、调试与端口 |
| DEV-020 | E2E 车道与回归参数 |

真实打包首跑由 `packages/ui/e2e/real/goldpath-first-install.spec.ts` 覆盖。
首装种子与 message-only 的数据库契约由 `packages/ui/e2e/real/first-install-l2.spec.ts` 覆盖。
