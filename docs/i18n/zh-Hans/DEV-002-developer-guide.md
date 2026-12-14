---
title: DEV-002 - 开发者指南
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 2
status: active
created: 2026-05-28
updated: 2026-12-13
doc_type: runbook
---

# DEV-002: 开发者指南

主线从拿到仓库到提交第一个修复；配置见 DEV-003，契约见 `spec/`，测试分层见 DEV-020。

## 1. 仓库结构

四个业务模块只经 Control Plane（下称 CP）通信；Go/MoonBit 的 control-plane 是研究轨，不是额外模块。

```text
xihe/
├── packages/              # 四模块 + 工具包
│   ├── ui/                # Vue 3 + Vite + Tailwind + reka-ui
│   ├── control-plane/     # CP 参考实现：Java 25 + Spring Boot
│   ├── control-plane-go/  # Go CP 研究轨
│   ├── control-plane-moonbit/ # MoonBit CP 研究轨
│   ├── agent/             # Python + LangChain + uv
│   ├── runtime/           # Rust + cargo
│   ├── xihe-cli/          # 操作员 CLI + host E2E 入口
│   └── pkg/               # 打包启动器与安装器
├── spec/                  # 契约正文（OpenAPI、Problem Details）
├── docs/i18n/{zh-Hans,en}/ # 公开文档；编号见 DEV-030
├── docker/images/workspace/ # workspace 镜像
├── mise.toml              # 工具链与跨模块任务
└── docker-compose.yml     # 只用于 PostgreSQL
```

栈版本以 `mise.toml` 与模块 manifest 为准，本文不抄版本号。

## 2. 首次准备与首跑

```powershell
mise install
mise run setup
```

`.env*` 入库只放非敏感占位值；Docker 只用于 PostgreSQL，WSL2 只作 Docker 后端。
单模块依赖用 `mise run setup:<模块>`；端口事实源是 `scripts/lib/stack-ports.mts`，`check:ports` 校验镜像副本。

### 2.1 首跑建号与管理员种子

产品默认不建管理员（`cp.bootstrap.seed-admin=${XIHE_SEED_ADMIN:false}`）：空库启动后 UI 进 `/onboarding`，首个账号即 instance owner 与 `SUPER_ADMIN`。
开发与演示环境显式开种子：

```powershell
$env:XIHE_SEED_ADMIN = 'true'
$env:XIHE_DEV_ADMIN_PASSWORD = '<足够强的密码>'
mise run dev
```

种子幂等：邮箱已存在复用原账号，已有密码不被覆盖；`mise run dev` 未显式设置时会补 `XIHE_SEED_ADMIN=true`，模拟全新安装要显式设 `false`。
`reset-admin` 只执行 UPDATE，账号不存在退出 3，不能替代首次建号。

### 2.2 两步首装

有种子管理员时首装两步，成功判据在界面上可见：

| 步 | 用户动作 | 系统完成 |
|---|---|---|
| 1 | 确认或改写一次性口令 | 直接签发 access/refresh token，不跳 `/login` |
| 2 | 粘贴 DeepSeek key | 更新 `deepseek/default`，verify 到 `READY`，写默认 profile |

之后落到默认工作区欢迎会话，默认 Agent 为 `Lead`；省略 TO 用会话默认 TO，显式 `toParticipantIds: []` 只落消息、不建 Run。
默认工作区在数据根下 `workspaces/default`，由 `XIHE_DATA_DIR` 或 `XIHE_WORKSPACE_HOST_ROOT` 决定。

## 3. 日常运行方式

### 3.1 前台 `mise run dev`

```powershell
mise run dev
mise run dev -- -Check
```

PostgreSQL 在 Docker；CP、Runtime、UI 原生并行，Agent 等 CP readiness 后启动；CP 等不到就显式失败并打印日志路径。`-Check` 只做 preflight。
`mise run dev` 默认不导入配置；需要时运行 `mise run dev:import-config`（JSONC，注释与尾逗号会被剥离）。
没有 `llm-provider` profile 时聊天报 `LLM_NOT_CONFIGURED`；Session 自带 root branch，发聊天前必须有活跃 SSE 订阅。
Runtime 的 `XIHE_WORKSPACE_HOST_ROOT` 是宿主存储基目录；`/ready` 不等待 Sandbox 物化。
`health UP` 不等于跑的是最新代码：看 `dev:status` 的 `cpBuild.verdict`；`fresh` 可起，`stale`、`missing`、`dirty` 会先 `clean compile`，`unverified` 只提示。
字段名是契约，用 `runningCommit` 与 `headCommit`。
清理旧构建用 `node scripts/cp-build-clean.mts`，`--stack` 收目录名 `stack-1`，加 `--apply` 才删（默认 dry-run）。

### 3.2 跨轮次存活

`mise run dev` 是前台任务，进程树随终端/agent 轮次结束被回收。要跨轮次存活，把四个服务各自作为可跟踪后台进程启动，状态与 pid 记录落在 `.xihe-stacks/<n>/`。

```powershell
mise run dev --stack 4
node scripts/stack-run.mts env-json --stack 4   # 本槽位的端口 / 库名 / host root
mise run dev:stop                              # 停当前槽位记录的服务
```

ready 失败指向 `.xihe-stacks/<n>/logs/*.err.log`；`dev:stop` 只杀 pid 记录的进程树，不按端口盲杀。

### 3.3 多栈并行

栈身份由 `XIHE_STACK_ID` 声明（`stack-1`..`stack-8`，默认 `stack-1`）；启动器据此派生端口、PG 库、容器前缀与路径，模块只读派生出的 `XIHE_*_PORT`。
每栈的 UI、CP、Agent、Runtime、PG 端口依次为 UI、+1、+2、+3、+4：

| 栈 | UI 起点 |
|---|---|
| stack-1 ~ stack-4 | 12630 / 12640 / 12650 / 12660 |
| stack-5 ~ stack-8 | 12700 / 12710 / 12730 / 12740 |

- stack-1 路径不变；stack-2 及以上落在 `.xihe-stacks/<n>/{workspaces,logs,state}`；每栈 `secrets.env` 存该栈服务凭据。
- 非法或未登记的 stack id 立即失败；`dev:stop` 与 `dev:reset` 只作用于当前栈；并行 worktree 必须用不同 stack（同一 stack 共用 PG 库 `xihe_<n>`）。

### 3.4 打包产物

```powershell
node packages/pkg/launcher.mjs start --install <安装目录>
node packages/pkg/launcher.mjs status --stack 1 --json
node packages/pkg/launcher.mjs stop
node packages/pkg/build-installer.mjs
```

启动顺序是契约：PG TCP → CP `/actuator/health` 200 → Agent → Runtime；SPA 由 CP 同源提供，每步都是 readiness probe 加显式 timeout。
产物只落 `.tmp/pkg/`；`launcher status` 把 dev 监听报成 `foreignListeners` 并返回 `ok:false`，是正确回答；Compose 全服务与 Docker workspace 后端冻结。

## 4. 调试

### 4.1 日志与级别

`mise run dev:*` 默认写 `logs/{ui,agent,cp,runtime}.log`；改目录用 `XIHE_LOG_DIR`，detached 栈写在 `.xihe-stacks/<n>/logs/`。
级别优先级：`XIHE_RUNTIME_LOG_FILTER` → 模块级 `XIHE_LOG_LEVEL_UI`、`_AGENT`、`_CP`、`_RUNTIME` → 全局 `XIHE_LOG_LEVEL`。
级别值必须是大写 LogLevel（`TRACE/DEBUG/INFO/WARN/ERROR/FATAL/OFF`），小写会让 CP 启动即失败；Vite 只认 `info|warn|error|silent`，给 UI 配 `debug`/`trace` 会回落到 `info`。
排障先按稳定字段检索：至少带 `ts`、`level`、`service`、`event`、`requestId`、`sessionId`/`runId`、`errorCode`；写日志先定 `event` 名，错误日志必须带 `errorCode` 与下一步。

安全红线：

- token、密码、API key、Authorization 头、cookie 一律不进日志；用户正文只在必要面记录，默认截断与脱敏。
- **没有**自动的日志泄露扫描门（`lint:log-secrets` 与其脚本已于 2026-12 删除：它只扫 git 跟踪的
  `logs/**`，而该目录整目录被忽略，结构上永远扫到 0 个文件）。日志安全靠写侧脱敏 + `logs/` 不入库，见 `DEV-004 §6`。
- 关联 ID 必须显式透传，不依赖跨线程 MDC 继承。

### 4.2 最短真实聊天链路

1. `POST /api/v1/auth/login` 取 `accessToken`。
2. `GET /api/v1/auth/me` 取当前 workspace。
3. `GET /api/v1/workspaces/{id}/agents` 选 principal。
4. `POST /api/v1/sessions` 建会话；省略 `agentPrincipalId` 时回落到工作区默认 Agent。
5. `GET /api/v1/sessions/{id}/branches` 取 root branch。
6. 保持 `GET /api/v1/events?sessionId=` 的 SSE 连接。
7. `POST /api/v1/chat` 带 session、branch、content；token 与 done 从 SSE 返回。

常见故障：SSE 401 先刷新 token；`409 SSE_SUBSCRIPTION_REQUIRED` 先建订阅；`done` 后 SSE 关闭只在断开、删会话或不可写时发生。

### 4.3 一键 verify

```powershell
$env:XIHE_VERIFY_PASSWORD = '<admin 密码>'
mise run xihe -- verify --stack 2 --email admin@xihe.local --workspace <wsId> --yes
```

`--stack`、`--email`、`--workspace` 必填，`--yes` 只确认提示；口令取 `XIHE_VERIFY_PASSWORD`、`XIHE_DEV_ADMIN_PASSWORD` 或无回显 TTY，缺则退出 2，token 不打印。
A 档校验 health、登录、workspace、principal、session/branch、SSE、model list 与 Agent health；B 档要求聊天受理并返回 `runId`；退出码 0/1/2/4/5 依次为成功、失败、缺参、B 档前置缺失、等待超时。
verify 会真实调用模型，必须用隔离栈与测试 workspace，结束前先关 SSE 再删自建 session。

### 4.4 租约：这个栈是谁起的

`.xihe-stacks/<n>/lease.json` 记录栈归属；端口、进程、PG、心跳都对得上才算健康。

| 入口 | 前台或后台 | 用途 |
|---|---|---|
| `mise run dev` | 前台 | 日常开发，随终端退出 |
| `mise run dev` → 四服务分离后台启动 | detached | 跨 turn 存活，供 E2E 与并行工作 |

- 前台 `mise run dev` 是唯一入口（`dev:start` 等子任务按服务起）；没有独立的 `dev:stack` 监督器（原 `packages/xhkit/src/dev-stack.mts` 已随 xhkit 退役）。
- 起过 `mise run dev` 后残留的 pid 记录可用 `mise run dev:stop` 回收（只杀 pid 记录的进程树，不按端口盲杀）；别的 checkout 的活栈可能像 ghost，先确认归属再在拥有它的 checkout 执行 stop。

### 4.5 口令、重置与清理

口令来源优先级：显式 OS env `XIHE_DEV_ADMIN_PASSWORD`（不持久化）→ `.local/dev/admin-password`（持久事实源）→ `.env` 链（只在没有持久文件时做首次种子）→ 生成 24 字节 base64url 并持久化。
`dev:start`/`dev:start:<service>` 在 spawn 前把值写进子进程环境（不进 argv），CP `DataSeeder` 在空库上种子 `admin@xihe.local`，ready 后复用 reset-admin 入口做 UPDATE；日志只打 `source`、`file`、`persisted`。
裸起 CP 且设了种子开关但没有口令时，`DataSeeder` 生成任何通道都不披露的随机口令；必须用 `reset-admin` 设已知口令，账号行不存在时先种子建行再 reset。

- `mise run dev:reset` 默认 dry-run；显式 `pwsh -NoProfile -File scripts/dev-reset.ps1 -Reset` 才先 `pg_dump` 备份再重建。
- `mise run clean` 永久删除 `logs/` 与各模块 `target/`、`dist/`、`coverage/`，不进回收站；执行前先停服务与构建。
- 开发期数据可以丢弃：直接清库重建，不写回填脚本、不做双读双写、不留兼容分支；清库前声明目标栈与库身份。

## 5. 测试入口与门

```powershell
mise run test
mise run lint
mise run validate
mise tasks        # 门清单（mise.toml 的 [tasks.*] 是唯一真源）
```

- `test` 串行聚合 ui → agent → cp → runtime:lib → scripts → cli，任一失败即停；`lint` 与 `validate` 是 keep-going 聚合器，test 放串行末段，任一段红都使整体非 0。
- 分层测试用 `mise run test:cp`、`test:agent`、`test:runtime:lib`、`test:integration`、`test:e2e:host:real`、`test:e2e:fixtures`，UI 用 `cd packages/ui; pnpm test:unit`；参数语义见 DEV-020。
- 门清单唯一源是 `mise.toml` 的 `[tasks.*]`；门数、档位与 report-only 名单用 `mise tasks` 现查。
- 结构性失败或“什么都没扫到”是 exit 2，不是通过；基线只许缩小；紧急绕过必须参数化、默认 false、仅 hotfix、留审计。

测试分层、断言纪律与 host E2E 参数由 DEV-020 所有；Compose E2E 车道已冻结。

## 6. 构建缓存、版本与 worktree

### 6.1 Rust 构建缓存

产物位置由 `XH_CARGO_TARGET_ROOT` 决定（本机值写 gitignored 的 `mise.local.toml`）：
布局 `<root>/{main,stack-N,e2e}`，linked worktree 再加 `<root>/<worktree-dir>/`，避免两个 lane 在同一 stack id 上覆盖 exe。
优先级 `CARGO_TARGET_DIR` → `XH_CARGO_TARGET_ROOT` → 工作区 `.tmp` 默认推导；相对路径或根目录不存在 fail-fast，shell export 压不过 `mise` 自己的环境。
`.cargo/config.toml` 是生成物，不入库：`scripts/worktree-env.ps1`（工作区侧）写入与 wrapper 逐字节一致的 `target-dir`，否则裸 `cargo` 与 wrapper 分叉。
mise 的 cargo 任务统一走 `scripts/gates/cargo-run.mts`（透传退出码、仅在设了根且未设 `CARGO_TARGET_DIR` 时注入 target）；`cargo fetch` 保持裸调用。
每个 worktree 用独立 target；`mise run clean:runtime-sweep` 只清当前 `cargo metadata` 解析出的 target，阈值见脚本与 `mise.toml`。

### 6.2 模块独立版本

四个核心模块独立版本，权威来源只有各自 manifest；业务代码不出现版本字面量，Go/MoonBit 研究实现不进主线 release version。

| 模块 | 权威来源 | 派生 |
|---|---|---|
| UI | `packages/ui/package.json` | `VITE_XIHE_SERVICE_VERSION` |
| CP | `packages/control-plane/pom.xml` | pom.properties → `GET /api/v1/version` |
| Agent | `packages/agent/pyproject.toml` | health 与 `/version` |
| Runtime | `packages/runtime/Cargo.toml` | `CARGO_PKG_VERSION` → `/ready` 与 `/version` |

Bump 只改该模块 manifest 的 version：0.x 下 breaking 或 feature 走 minor，修复与内部改动走 patch。
刷新锁用 `uv lock`、`cargo check`、`pnpm install --lockfile-only`，在根 `CHANGELOG.md` 的 `[Unreleased]` 增条目。
重启后核对 `/api/v1/version` 与 Settings → Monitoring 一致，跑 `mise run validate`；不要把会漂的版本号抄进 README。
`GET /api/v1/version` 返回 `stackId`、`releaseChannel`（`stable|beta|dev`，默认 `dev`）、`startedAt`、`commit` 与 `modules.cp/agent/runtime`。
Agent 或 Runtime 不可达时该模块为 `null`，端点仍 200；它不含 `modules.ui`；commit 没有构建或部署注入时为 `null`，UI 显示“未注入”。

### 6.3 worktree 与开发期数据

- 本仓默认单 checkout（`develop`），不新建 worktree；确需隔离时复用固定池槽位，池内全忙且明确授权才新建，并同批登记本地池表（`.local/` 下，不入库）。
- 收尾区分“目标仓库 clean”与“workspace clean”，保留他人 WIP。

## 7. API 设计标准

本文只管 CP 暴露的 HTTP REST 面（公开面与服务间面）；SSE payload、MCP 协议面与持久化迁移见 DEV-030 §5。
新增端点要回答五件事：命名空间、主体、失败表达、重复提交、契约归属。

### 7.1 路由与版本

- 公开路由统一 `/api/v1`，服务间统一 `/internal/v1`；公开 token 不得混作服务认证；路径段全部 kebab-case，禁 camelCase/snake_case。
- Route、OpenAPI、inventory、SSE 与 Flyway 同批同步；`docs/api/inventory.md` 是端点清单面；不引入 `/v2` 或并行版本路径，破坏性变更同批改契约与消费者。

### 7.2 认证与租户

- user 与 service 统一 Bearer；服务间请求不得携带用户上下文；`X-Workspace-Id` 是权威 header，豁免清单以契约为准；主体缺失 403，缺工作区上下文返回 `409 WORKSPACE_CONTEXT_REQUIRED`。
- 凭据与敏感参数不得进 query string，必须进 header 或 body，否则绕过日志脱敏。

### 7.3 错误契约与数据格式

- 唯一错误格式是 RFC 9457 Problem Details，媒体类型 `application/problem+json`，形状以 `spec/protocol/http/problem-details.schema.json` 为准。
- `code` 模式是 `^[A-Z][A-Z0-9_]+$`（SNAKE_UPPER），`requestId` 必填，`type` 恒为 `about:blank`；`title` 用 status 标准短语，`detail` 写修复提示。
- 机器分支只认 `code` 与 `status`，不按 message 文本分支；不用 `instance`，数据库内部错误码不进 body。
- 自有 JSON 用 camelCase，协议定义的 JSON 保持原样；内部字段（`pid`、`policyPath`、`mxcTier`）不得透传。
- 时间用 RFC 3339 date-time 带 `Z` 后缀，ID 用 `uuid`，URL 用 `uri`；新增字段必须给类型、可空性与边界。

### 7.4 幂等、分页与长操作

- 写操作使用 `Idempotency-Key` header，读端点禁止要求幂等键；键冲突且 body 不同返回 409，body 相同返回首次结果，有效期写进端点文档；重试只用于可安全重放的请求。
- 集合端点用 `limit` 与 opaque `cursor`，前进-only；不得引入 `page`/`size` 或第二套游标语义，不得暴露数据库 offset；`filter`、`sort`、`fields` 默认不开放。
- 异步提交返回 202 加 `runId` 或 `jobId`，再轮询 GET 同一资源到 terminal 状态；禁止 200 加体内 `status` 伪装同步；SSE 只是旁路加速。

### 7.5 契约治理与新增端点

- `spec/protocol/http/src/` 是 OpenAPI 源，`openapi.yaml` 是 bundle 产物；顺序是改 `src/` → `--bundle` → 代码 → 门，不手改 bundle。
- `check:openapi` 校验结构、Problem Details 声明、Redocly lint 与 bundle 一致性；`check:types` 只跑 UI `vue-tsc`（原 `check-api-types-drift` 已随 `packages/xhkit` 退役，类型漂移现由 `RouteContractParityTest` 与人工面覆盖）。
- `/v3/api-docs` 与 Swagger UI 只是调试产物（默认 `XIHE_SPRINGDOC_ENABLED=false`），不是契约；对账用 `RouteContractParityTest`。
- 不保留 deprecated 别名、双活路由或兼容层；删改语义时同批更新 OpenAPI、UI、CLI、测试与文档。
- 新增端点：kebab-case 路径与 tag → 先写 `src/` 契约再 `--bundle` → 两道门通过 → 错误响应挂 Problem Details → `inventory.md` 登记 → 同批更新 DEV 与 UI 四层。

## 8. 提交与交付

- 首行是 `<type>(<scope>): <summary>`；不带 emoji，不以句号结尾，不以“更新/修改/调整/优化/处理/完善/整理”开头。
- body 建议按 `Why:`、`What:`、`Verify:`、`Risk:` 分段，只写为什么与怎么验。
- 只提交本次文件，禁止目录级或通配暂存，保留他人 WIP。
- 禁止 `git reset`（任何形式）与 `checkout --`、`restore`、`stash`、`clean -fd`；误提交用后续提交更正并留痕。
- 合并以目标分支包含 feature HEAD（`git merge-base --is-ancestor`）为准，feature commit 不等于合并。
- 提交前跑受影响门与测试，`mise run validate` 是收尾入口，契约面必过 `check:openapi`；发布、推送与版本 bump 需单独批准。
- 不输出 token 值（含脱敏部分值）：只报存在性、字符数、时间与 scope。
