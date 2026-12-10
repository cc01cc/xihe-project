---
title: DEV-033 - 新手首跑
category: dev-guide
sidebar_order: 33
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-01
updated: 2026-12-11
doc_type: runbook
---

# DEV-033: 新手首跑

这一篇只做一件事：从空库走到第一条消息和第一条 Lead 回复。
用户只做两个动作：确认管理员凭据、填写 DeepSeek key；其余由首装种子完成。
第一步的改写响应直接签发登录态，第二步进入 `READY` 后直接落到默认工作区的欢迎会话。

成功判据很直接：§3 的步骤完成，§4 的检查项都能在界面上看到。

## 1. 首装目标

| 步骤 | 用户动作 | 系统完成 |
|---|---|---|
| 1 | 打开首启页，确认或修改管理员凭据 | 种子管理员成为 instance owner 与 `SUPER_ADMIN`；同一次改写签发登录态，记录首启待确认标记 |
| 2 | 粘贴 DeepSeek key 并提交 | 更新既有 `deepseek/default` 连接，verify 到 `READY`，取模型，写默认 profile |
| 3 | 无需再点“进入工作区” | `READY` 后直接进入默认工作区欢迎会话（`?newChat=1`），默认 Agent 为 `Lead` |
| 4 | 发送消息 | 省略 TO 时使用会话默认 TO（首装为 `Lead`）并创建 Agent Run；显式清空 TO 才只落消息 |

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
3. 把一次性口令填入新口令框（也可直接改成自己的口令）并提交；
   CP 在同一事务内改写账号并返回 access/refresh token，UI 直接进入第二步。
4. 不需要再跳 `/login`，也不需要先创建工作区。

没有种子管理员的路径见 §5。

### 3.2 第二步：填写 DeepSeek key

1. 登录成功后进入 `/onboarding?providerSetup=1`。
2. 粘贴 DeepSeek key，提交。
3. 页面更新既有实例连接 `deepseek/default`，verify 到 `READY`，读取模型并选择 `deepseek-flash`。
4. 页面写入实例层 `model-config.profile`，显示“配置完成，默认模型为 deepseek-flash”。
5. `READY` 后自动进入默认工作区的欢迎会话；资源就绪、推荐 MCP 与托管 Runtime 只在按需引导抽屉里出现。

## 4. 看到什么算成功

| # | 你会看到什么 | 怎么确认 |
|---|---|---|
| C1 | 首启页显示管理员账号与一次性口令 | `GET /api/v1/bootstrap/first-run-account/status` 返回 `pending=true`；口令可见、可复制 |
| C2 | 确认后直接是登录态，不再要求手动登录 | 改写响应含 `accessToken` / `refreshToken` / `user`；URL 不经过 `/login` |
| C3 | DeepSeek 连接可用 | 连接 `deepseek/default` 状态为 `READY`，实例层 `model-config.profile` 指向 `deepseek-flash` |
| C4 | 默认 Agent 是 Lead | `GET /api/v1/workspaces/{id}/agents` 返回 3 个 Agent，且 `Lead` 的 `isDefault=true` |
| C5 | 默认工作区恰好 1 条 | `GET /api/v1/workspaces` 返回 `Default workspace`，欢迎会话直接打开 |
| C6 | 省略 TO 会用默认收件人 | `POST /api/v1/chat` 不带 `toParticipantIds` 时，会话默认 TO 为 `Lead`，响应带 `runId` |
| C7 | 显式清空 TO 只落消息 | 请求带 `toParticipantIds: []` 时返回 202，`status=message_only`，`runId=null`，无助手回复 |

## 5. 已知边界

- `XIHE_SEED_ADMIN=false` 时没有可披露的种子管理员；`/onboarding` 显示建号表单，首个账号在同一事务内成为 instance owner 与 `SUPER_ADMIN`。
- 首装没有工作区不再是设计行为；默认工作区是种子的一部分，Runtime ready 后才可创建。
- 省略 TO 不是“无收件人”：系统会使用会话默认 TO；要只记录不派发，必须显式清空 TO。
- 显式清空 TO 的消息只落库，不产生 Agent Run；这是正常行为，不是丢消息。
- 旧 CP 若不返回登录态，页面显示明确的登录失败，不静默跳回 `/login`。
- 种子分组未完成时 UI 显示进度或重试入口，不返回假工作区 id。
- 打包安装包的完整首跑仍以真实 E2E 读数为准；本文只描述当前契约与操作路径。

## 6. 故障排查

| 现象 | 原因 | 处理 |
|---|---|---|
| 打开 UI 没有首启页 | 首启标记已确认，或本路径没有种子管理员 | 用 `GET /api/v1/bootstrap/first-run-account/status` 看 `pending`；`seed-admin=false` 时走建号表单 |
| 口令丢了 | 一次性口令已披露或账号已改写 | 运行 `mise run reset-admin`，读 `.local/dev/admin-password` 或 `admin-credentials.json` |
| 确认后停在首启页 | 旧 CP 未返回登录态，或改写失败 | 看页面错误与响应体；当前 CP 的 rewrite 应返回 `accessToken` / `refreshToken` |
| DeepSeek verify 失败 | key 错误、网络不可达或 base URL 不对 | 看页面错误码；连接保持 `UNVERIFIED`，可到实例设置修正后重试 |
| READY 后没有进入欢迎会话 | 默认工作区未解析出来 | 看 `/workspaces/current` 与 seed 状态；成功时直接打开 `?newChat=1` |
| 新会话仍要求选 Agent | `defaultAgentPrincipalId` 未写入或指向失效主体 | 检查首装种子的 `defaultAgentSet` 分组，或在 Agent 页重设默认 |
| 省略 TO 仍没有回复 | 会话默认 TO 为空，或目标 Agent 不可用 | 在会话参与者里设置默认 TO；要看只记录状态则显式清空 TO |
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
