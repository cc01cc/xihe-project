---
title: DEV-044 - 全栈调试
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 44
status: active
created: 2026-12-11
updated: 2026-12-11
family: DEV-002
doc_type: runbook
---

# DEV-044: 全栈调试

本文是 [DEV-002](DEV-002-developer-guide.md) 拆出的调试册，覆盖日志、最短真实
链路、一键 verify、dev-stack 租约、dev 管理员密码与 springdoc 调试面。
运行方式见 [DEV-043](DEV-043-runtime-modes.md)，测试入口见
[DEV-045](DEV-045-test-entry-points.md)。

## 1. 日志与级别

根目录的每个 `mise run dev:*` 任务默认写进程日志：

- `logs/ui.log`
- `logs/agent.log`
- `logs/cp.log`
- `logs/runtime.log`

日志级别优先级从高到低：

1. `XIHE_RUNTIME_LOG_FILTER`
2. 模块级 `XIHE_LOG_LEVEL_UI`、`XIHE_LOG_LEVEL_AGENT`
   `XIHE_LOG_LEVEL_CP`、`XIHE_LOG_LEVEL_RUNTIME`
3. 全局 `XIHE_LOG_LEVEL`

Vite 只支持 `info | warn | error | silent`；给 UI 配 `debug` 或 `trace` 会自动回落
到 `info`。
改日志目录用 `XIHE_LOG_DIR`；只有显式设置 `XIHE_LOG_TO_FILE=0` 才关闭文件日志。
`mise run clean` 会永久清理文件日志与构建产物，执行前先确认没有服务或构建占用。

```powershell
cd packages/control-plane
$env:XIHE_LOG_LEVEL_CP = 'DEBUG'
mvn spring-boot:run
```

```powershell
$env:XIHE_RUNTIME_LOG_FILTER = 'xihe_runtime=debug,rmcp=info'
cd packages/runtime
cargo run
```

聊天请求按 apiType 走 `ApiChatModel` + `ApiSender`：请求体由 request template
渲染后直接经 httpx 发送，不做 SDK 重建，也不自动重试。
`litellm` 只保留给 summarize、embedding、tokenizer 与 price/window map。
切换 provider 走 UI 设置页或环境变量。

## 2. 最短真实聊天链路

按顺序走一遍，能快速分清认证、工作区、会话还是流式传输出了问题：

1. `POST /api/v1/auth/login` 取 `accessToken`。

2. `GET /api/v1/auth/me` 取当前 workspace。

3. `GET /api/v1/workspaces/{id}/agents` 选一个 principal。

4. `POST /api/v1/sessions` 建会话，必须带 `agentPrincipalId`。

5. `GET /api/v1/sessions/{id}/branches` 取 root branch。

6. 保持 `GET /api/v1/events?sessionId=` 的 SSE 连接。

7. `POST /api/v1/chat` 带 session、branch、content；token 与 done 从 SSE 返回。

常见故障：

| 现象 | 排查方向 |
|---|---|
| 404 | 路由统一用 `/api/v1` 公开面、`/internal/v1` 服务间面 |
| SSE 401 | 先登录刷新 token；401 后 UI 会清 token 跳登录，不要循环重试 |
| `409 SSE_SUBSCRIPTION_REQUIRED` | 先建 SSE 订阅，再发 chat |
| `done` 后 SSE 关闭 | 只有断开、删除会话或不可写时才 complete |
| 流式卡首字符 | hint token 走追加；无 hint 走 parser 替换 |
| 日志泄露 | 检查 `litellm.suppress_debug_info`、日志脱敏和 `scan-log-secrets.mjs` |

## 3. 一键 verify

```powershell
$env:XIHE_VERIFY_PASSWORD = '<admin 密码>'
mise run xihe -- verify --stack 2 --email admin@xihe.local --workspace <wsId> --yes
```

`--stack`、`--email`、`--workspace` 必填；CLI 不会回退使用登录响应里的 workspace。
`--yes` 只确认执行提示，不替代目标参数。
密码来源依次是 `XIHE_VERIFY_PASSWORD`、`XIHE_DEV_ADMIN_PASSWORD`、无回显 TTY；
缺密码退出 2，token 不会被打印。

A 档全部必过：CP health、登录、workspace 访问、principal、session 与 branch
messages、SSE、model list、Agent health。
B 档要求聊天受理并返回 `runId`。
退出码：0 成功，1 失败，2 缺目标或凭据，4 B 档前置缺失，5 run 等待超时。

verify 会创建 principal、session、chat run，并真实调用模型；必须使用隔离栈和测试
workspace。
完成或失败时会先关 SSE，再删除它创建的 session；它创建的 principal 保留并报告。
诊断只打印白名单状态字段。

B 档需要已发布的 api-request-template 三元组，以及 `READY` 的 chat provider
connection。
CLI 会自动解析；缺模板报 `VERIFY_TEMPLATE_MISSING`，缺连接报
`VERIFY_CONNECTION_MISSING`，两者都带修复指引。

## 4. `mise run dev` 与 `dev:stack` 的租约

| 入口 | 前台或后台 | 写 lease | 用途 |
|---|---|---|---|
| `mise run dev` | 前台 | 否 | 日常开发，随终端退出 |
| `dev:stack` | detached | 是 | 跨 turn 存活，供 E2E 与并行工作 |

用 `mise run dev` 起过一轮后再看 `dev-stack status`，可能报 `orphan` 或死 pid；
这是正常状态，执行
`node packages/xhkit/src/dev-stack.mts acquire --stack 1` 认领即可。

`--stack` 有两种语义：

- `dev-stack.mts --stack 1` 收栈号，lease 落在 `.xihe-stacks/1/`。
- `scripts/cp-build-clean.mjs --stack stack-1` 收目录名；传 `1` 会静默空转并
  退出 0。

### 租约契约

`.xihe-stacks/<n>/lease.json` 记录"这个栈是谁起的"。
判断健康时事实优先于意图：端口、进程、PG、心跳都对得上才算健康。

- 退出码 0 表示健康，或 `status --all` 没有非 healthy 栈。
- 1 表示非 healthy、gc 有候选，或 stop 有残留。
- 2 表示参数或环境错误，包括未知选项和非法 stack id。
- `ok = factsOk && checks.allOk`。
- 同一代 pid 死了、端口不监听、声明与实际失配，都会阻止 healthy。
- `cp-version-mismatch` 与 `lease-cold` 只提示，不改变 verdict。
- 心跳是"最近一次事实全绿后刷新的时间"，不是进程存活时长；
  `status` 只在事实通过后刷新。
- `version: 2` 严格等值；升级 v3 必须同批迁移读取侧。

端口空间是全局的，lease 空间按 checkout 分开。
别的 checkout 起的活栈在这里也可能看起来像 ghost。
`gc --dry-run` 会给出 `serving` 与 `ownTrace`；先确认归属，再在拥有它的 checkout
执行 stop。

## 5. dev 管理员密码

密码来源优先级从高到低：

1. 显式 OS env `XIHE_DEV_ADMIN_PASSWORD`，不持久化。
2. `.local/dev/admin-password`（目录 `0700`、文件 `0600`），持久化事实源。
3. `.env` 链，只在没有持久文件时做首次种子。
4. 生成 24 字节 base64url 并持久化。

`dev-stack start` 在 spawn 前把值写进子进程环境，CP `DataSeeder` 在空库上用它
种子 `admin@xihe.local`。
四个服务 ready 后，它复用 reset-admin 入口做 UPDATE；`DataSeeder` 只创建，不更新。

日志只打 `source`、`file`、`persisted`，不打印密码值、长度或 hash。
密码只经子进程环境进入入口，不进 argv。

`.env` 链只负责首次种子；已有持久文件后，改 `.env.local` 不再生效。
轮换用 `mise run reset-admin`，成功后把同一个值写回持久文件。
直接调用 `scripts/reset-admin.ps1` 默认不写回。

裸起 CP 且设置了 `XIHE_SEED_ADMIN=true` 但没有密码时，`DataSeeder` 会随机生成
任何通道都不披露；必须用 `reset-admin` 设置已知密码。
账号行不存在时，先用 `XIHE_SEED_ADMIN=true` 与 `XIHE_DEV_ADMIN_PASSWORD` 重启 CP
建行，再 reset。

清理开发期数据不可逆：
`mise run dev:reset` 默认 dry-run，`mise run clean` 不进回收站。
清库前必须声明目标栈与库身份。

## 6. springdoc 调试面

`spec/protocol/http/openapi.yaml` 是 wire 契约的唯一 SSOT。
CP 的 `/v3/api-docs` 与 Swagger UI 只是调试产物，不是契约，默认关闭：
`XIHE_SPRINGDOC_ENABLED=false`。

```powershell
$env:XIHE_SPRINGDOC_ENABLED = 'true'
mise run dev
```

| 路径 | 关闭时 | 开启时 |
|---|---|---|
| `/v3/api-docs` | 404 | 200 |
| `/v3/api-docs.yaml` | 404 | 200 |
| `/swagger-ui/index.html` | 404 | 200 |
| `/swagger-ui.html` | 404 | 302 |

`dev`、`e2e`、`test` profile 会自动开启；`mise run dev` 用的默认 profile 不会。
springdoc 不收录 `/internal/**`，也比 live mapping 少报路由。
不要把它当契约或分母；对账一律用 `RouteContractParityTest`。
