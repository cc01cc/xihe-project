---
title: DEV-002 - 开发者指南
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 2
status: active
created: 2026-05-28
updated: 2026-11-30
doc_type: runbook
---

# DEV-002: 开发者指南

本文回答一个具体问题：拿到仓库后，怎样在最短时间内把整套服务跑起来，并验证一条真实聊天链路。安装、起栈、调试和测试的顺序按本文走即可；配置字段的含义见 DEV-003，日志见 DEV-004，测试分层见 DEV-020、DEV-021、DEV-022。

本文只保留当前可执行的命令、判据和边界。一次性读数、事故经过和历史方案放在证据目录，不再重复写进正文。

## 1. 仓库结构

羲和的核心系统由四类模块组成，模块之间只通过 Control Plane（下称 CP）通信。
下图展示当前参考装配；模块边界以 `spec/` 契约为准，不以目录或语言划分。
Go 与 MoonBit 的 control-plane 目录是 CP 的替代实现研究轨，不是额外业务模块：

```text
xihe/
├── packages/
│   ├── ui/                    # Vue 3 + Vite + Tailwind + reka-ui
│   ├── control-plane/         # CP 参考实现：Java + Spring Boot + Maven
│   ├── control-plane-go/      # Go CP 研究轨（HTTP/auth/event/trigger 部分实现）
│   ├── control-plane-moonbit/ # MoonBit CP 研究轨（HTTP/JWT/conformance 部分实现）
│   ├── agent/                 # Python 3.12 + LangChain/LangGraph + uv
│   └── runtime/               # Rust 1.97.1 edition 2024 + cargo
├── docs/i18n/{zh-Hans,en}/    # 公开文档；编号规则见 DEV-030
├── scripts/                   # dev-host、reset-admin、扫描与门脚本
├── docker/images/workspace/   # workspace 容器镜像
├── mise.toml                  # 工具链与跨模块任务
└── docker-compose.yml         # 只用于 PostgreSQL
```

UI 的依赖在 `packages/ui/` 内由 pnpm 管理；根 `pnpm-workspace.yaml` 只约束包范围和构建白名单。所有跨模块任务统一从 `mise run` 进入，不要手工拼一长串模块命令。

## 2. 安装与首次准备

先安装固定工具链，再执行仓库初始化：

```powershell
mise install
mise run setup
```

`.env`、`.env.dev`、`.env.test`、`.env.prod` 都已入库，只放非敏感占位值。需要在本机覆盖时写 `.env.local`，它已被 git 忽略。工具链版本以 `mise.toml` 为准；Docker 只用于 PostgreSQL，WSL2 只作为 Docker 后端，不承担开发命令。

这个仓库可以单独 clone，不依赖上层工作区。需要确认独立性时运行 `mise run check:standalone`。端口默认值的事实源是本仓的 `scripts/lib/stack-ports.mjs`；上层工作区的 `config/ports.mjs` 只是镜像，改一侧必须同批改另一侧。

Checkpoint 存储默认使用 `git`。`self` 只允许在 dev 或 staging 环境使用，并且必须显式设置 `XIHE_CHECKPOINT_SELF_ACK=1`。

如果只想安装某一个模块的依赖，可以按下面的命令执行。日常安装仍优先用 `mise run setup`，避免漏掉共享步骤。

| 模块 | 命令 |
|---|---|
| UI | `cd packages/ui; pnpm install` |
| Agent | `cd packages/agent; uv sync --all-extras` |
| CP | `cd packages/control-plane; mvn dependency:resolve` |
| Runtime | `cd packages/runtime; cargo fetch` |

### 2.1 首次启动时是否自动建管理员

默认不建管理员。配置项 `cp.bootstrap.seed-admin=${XIHE_SEED_ADMIN:false}` 控制这个行为。空库启动后，`/api/v1/auth/bootstrap-status` 返回 `{"initialized":false}`，UI 会进入 `/onboarding`，由第一个注册账号承担管理员职责。

开发、测试和演示环境通常希望直接有可登录账号，此时显式打开种子开关：

```powershell
$env:XIHE_SEED_ADMIN = 'true'
$env:XIHE_DEV_ADMIN_PASSWORD = '<足够强的密码>'
mise run dev
```

种子逻辑有两处幂等：邮箱已存在时复用原账号，不覆盖已有密码。补建管理员后应撤掉开关并重启一次，避免以后每次启动都重新执行种子。

`reset-admin` 只执行 UPDATE；目标账号不存在时退出码为 3，因此它不能替代首次建号。`mise run dev` 车道在操作者没有显式设置 `XIHE_SEED_ADMIN` 时会补成 `true`；要模拟全新安装，必须显式设成 `false`。

### 2.2 模型默认口径

DeepSeek 的离线默认与首装 catalog 默认统一为 `deepseek-flash`。显式配置 profile 时使用同一个模型 id：

```bash
curl -X PUT http://localhost:8080/config/admin/llm-provider \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"profile": {"providerId": "deepseek", "connectionKey": "default", "model": "deepseek-flash"}}'
```

## 3. 选择运行方式

### 3.1 日常开发：前台 `mise run dev`

最常用的是前台起栈：

```powershell
mise run dev
# 只做预检：mise run dev -- -Check
```

启动顺序是 PostgreSQL、CP、Runtime、UI，其中 CP、Runtime、UI 并行启动；Agent 等 CP readiness 通过后才启动。CP 一直等不到时会显式失败并打印日志路径，不会把 Agent 悄悄起成降级状态。

PostgreSQL 跑在 Docker 里，其余服务原生运行。PG 只绑回环地址，dev 允许空口令，prod 仍强制要求口令。启动前会跑 `mise run check:runtime-target`，命中 FORCE 线时阻止启动。

`mise run dev` 默认不导入配置，也不创建 Provider Connection。需要时显式运行 `mise run dev:import-config`。它也不会自动加载 `.env.dev`，服务间 token 需要自行注入，或者改用 `packages/xhkit/src/dev-host.ps1 -Start`。

没有导入 `llm-provider` profile 时，聊天会返回 `503 LLM_NOT_CONFIGURED`。配置导入只接受纯 JSON。Session 自带 root branch；发聊天前必须有活跃的 SSE 订阅；Bearer token 900 秒过期，且不会写入数据库。

Runtime 的 `XIHE_WORKSPACE_HOST_ROOT` 是进程级宿主存储基目录，workspace 路径由它派生。`/health` 只是 liveness；`/ready` 不会等待所有 Sandbox 物化，workspace 首次操作时才懒物化。

**构建新鲜度**：`health UP` 不等于当前进程跑的是最新代码。重启前先看 `mise run dev:status` 的 `verdict`，只有 `fresh` 可以直接启动。

| verdict | 处理方式 |
|---|---|
| `fresh` | 可以启动 |
| `stale` 或 `missing` | 默认先 clean compile；确需旧类时加 `--no-rebuild` |
| `dirty` | 按非 fresh 处理 |

构建目录按技术栈和 commit 隔离。清理 CP 构建目录用 `node packages/xhkit/src/cli.mts dev cp-clean`，默认 dry-run。外部复用栈跑 E2E 时，runner 会断言 CP build commit 与期望值一致。

日常会用到的命令：

| 命令 | 用途 |
|---|---|
| `mise run xihe -- --help` | 查看 CLI |
| `mise run dev:status` | 查看构建新鲜度与服务健康 |
| `mise run dev:import-config` | 显式导入非密钥配置 |
| `mise run xihe -- provider add <id> --scope USER --label <label>` | 创建或复用 Provider Connection |
| `mise run dev:stop` | 停止 PG；先在终端 Ctrl+C 停原生任务 |
| `node packages/xhkit/src/cli.mts dev watch` | 健康监督与故障重启 |
| `mise run dev:reset` | 默认 dry-run；显式重置才备份重建 |
| `mise run reset-admin` | 重置 dev 管理员密码 |

### 3.2 跨轮次存活：detached 全栈

`mise run dev` 是前台进程，终端结束就会回收服务。需要跨 turn 存活时改用 supervisor：

```powershell
node scripts/dev-stack.mjs start --stack 4 --with-pg
node scripts/dev-stack.mjs status --stack 4
node scripts/dev-stack.mjs stop --stack 4
```

`start` 会等待四个 HTTP 服务 ready，默认超时 300 秒；失败时退出码为 2，并指向 `.xihe-stacks/<n>/logs/*.err.log`。日志与 pid 都放在 `.xihe-stacks/<n>/`；加 `--json` 可得到机器可读输出。

并行 worktree 必须使用不同 stack。`stop` 只杀 wrapper 进程树，不按端口盲杀。`start` 会解析、持久化并注入 dev 管理员密码，四个服务 ready 后把账号 upsert 进数据库。

### 3.3 已冻结的 Docker Compose

服务容器化和 Docker 构建从 2026-10-07 起冻结，只保留 PostgreSQL 容器。工作区的 Docker 执行后端也自 PLAN-0618 起冻结，新建工作区只能使用 `direct_attach`。

不要把 Compose 启动失败归因于 host v1。workspace、MCP 和截图验证都必须走 host 路径。

### 3.4 只起 CP：H2 内存库

调试 CP 自身逻辑时可以不依赖 PostgreSQL 和 Docker，用 H2 起一个单模块宿主：

```powershell
$env:XIHE_CP_DATASOURCE_URL = 'jdbc:h2:mem:xihe;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1'
$env:XIHE_CP_DATASOURCE_DRIVER = 'org.h2.Driver'
$env:XIHE_CP_DATASOURCE_USERNAME = 'sa'
$env:XIHE_CP_DATASOURCE_PASSWORD = ''
$env:XIHE_CP_JPA_DIALECT = 'org.hibernate.dialect.H2Dialect'
$env:SPRING_FLYWAY_ENABLED = 'false'
$env:SPRING_JPA_HIBERNATE_DDL_AUTO = 'create-drop'
mvn -f packages/control-plane/pom.xml spring-boot:run
```

H2 只适合不含 JSONB 的 CP 逻辑；涉及 PostgreSQL 特性的测试仍要走 Testcontainers 或真实 PG。

### 3.5 多栈并行

栈身份由 `XIHE_STACK_ID` 声明。启动器会据此派生端口、PG 库、容器前缀和路径。下面的 1263x 是 stack-1 默认值。

| 栈 | UI | CP | Agent | Runtime | PG |
|---|---|---|---|---|---|
| stack-1 | 12630 | 12631 | 12632 | 12633 | 12634 |
| stack-2 | 12640 | 12641 | 12642 | 12643 | 12644 |
| stack-3、stack-4 | 12650、12660 段 | 同段派生 | 同段派生 | 同段派生 | 同段派生 |
| stack-5 到 stack-8 | 12700 起分段 | 同段派生 | 同段派生 | 同段派生 | 同段派生 |

```powershell
mise run dev:stack -- --stack 2
node scripts/stack-run.mjs env-json --stack 2
```

按需起栈，不追求常驻双栈。并行开发仍以四模块常驻分支为主。stack-1 路径不变；stack-2 及以上落在 `.xihe-stacks/<n>/{workspaces,logs,state}`。非法或未登记的 stack id 会在启动时立即失败，不会回退默认栈。

端口事实源在本仓 `scripts/lib/stack-ports.mjs`，上层工作区只是镜像，两侧必须同批修改。迁移号、迁移不可变和迁移测试覆盖这三道门都不接入 `validate`；先确保命令能正常响应，再挂进流水线。

### 3.6 打包产物

打包路径面向“双击安装包，服务自启，访问 localhost”的分发形态，不是日常开发路径：

```powershell
node packages/pkg/launcher.mjs start --install <安装目录>
node packages/pkg/launcher.mjs status --stack 1 --json
node packages/pkg/launcher.mjs stop
node packages/pkg/build-installer.mjs
```

启动顺序是契约：PG TCP → CP `/actuator/health` 返回 200 → Agent → Runtime → UI。每一步都用 readiness probe 加显式 timeout，不允许固定 sleep。

`launcher.mjs` 是开发与冒烟用 supervisor，不负责 first-run；产品首启由随包 Java Launcher 负责。
产物只落 `.tmp/pkg/`，已被 git 忽略，不入库。开发机上 `launcher.mjs status` 把 `mise run dev` 监听报成
`foreignListeners` 是正确回答，不是故障。NSIS 安装器壳尚未验证；当前可用路径是 stage 加 Java Launcher。

## 4. 调试一条真实链路

全栈调试从 `mise run dev` 开始。热循环目标是改一行后 30 秒内在 dev 通道看到效果；验证通道仍保持 per-sha 构建根。

### 4.1 手工验证聊天链路

按顺序走一遍最短链路，能快速分清是认证、工作区、会话还是流式传输出了问题：

1. `POST /api/v1/auth/login` 取 `accessToken`。
2. `GET /api/v1/auth/me` 取当前 workspace。
3. `GET /api/v1/workspaces/{id}/agents` 选一个 principal。
4. `POST /api/v1/sessions` 建会话，必须带 `agentPrincipalId`。
5. `GET /api/v1/sessions/{id}/branches` 取 root branch。
6. 保持 `GET /api/v1/events?sessionId=` 的 SSE 连接。
7. `POST /api/v1/chat` 带 session、branch、content；token 与 done 从 SSE 返回。

常见故障按下面的表定位：

| 现象 | 排查方向 |
|---|---|
| 404 | 路由统一用 `/api/v1` 公开面、`/internal/v1` 服务间面 |
| SSE 401 | 先登录刷新 token；401 后 UI 会清 token 跳登录，不要循环重试 |
| `409 SSE_SUBSCRIPTION_REQUIRED` | 先建 SSE 订阅，再发 chat |
| `done` 后 SSE 关闭 | 只有断开、删除会话或不可写时才 complete |
| 流式卡首字符 | hint token 走追加；无 hint 走 parser 替换 |
| 日志泄露 | 检查 `litellm.suppress_debug_info`、日志脱敏和 `scan-log-secrets.mjs` |

### 4.2 一键 verify

```powershell
$env:XIHE_VERIFY_PASSWORD = '<admin 密码>'
mise run xihe -- verify --stack 2 --email admin@xihe.local --workspace <wsId> --yes
```

`--stack`、`--email`、`--workspace` 必填；CLI 不会回退使用登录响应里的 workspace。
A 档全部必过；B 档只要求聊天受理并返回 `runId`。
退出码含义是：0 成功，1 失败，2 缺目标或凭据，4 B 档前置缺失，5 run 等待超时。
verify 会创建 principal、session、chat run，并真实调用模型，因此必须使用隔离栈和测试 workspace。

### 4.3 两种起栈入口的区别

`mise run dev` 与 `dev:stack` 不只是前后台差别：

| 入口 | 前台或后台 | 写 lease | 用途 |
|---|---|---|---|
| `mise run dev` | 前台 | 否 | 日常开发，随终端退出 |
| `dev:stack` | detached | 是 | 跨 turn 存活，供 E2E 与并行工作 |

用 `mise run dev` 起过一轮后再看 `dev-stack status`，可能报 `orphan` 或死 pid；这是正常状态，执行 `acquire` 认领即可。

`--stack` 有两种语义：`dev-stack` 收栈号，`cp-build-clean` 收目录名。写错时后者可能静默空转。

### 4.4 dev-stack 租约

`.xihe-stacks/<n>/lease.json` 记录“这个栈是谁起的”。判断健康时事实优先于意图：端口、进程、PG、心跳都对得上才算健康。

- 退出码 0 表示健康；1 表示非 healthy、gc 有候选或 stop 有残留；2 表示参数或环境错误。
- 同一代 pid 死了会合成一条 `lease-incarnation-stale`；端口不监听、心跳过期、声明失配会各自点名。
- `cp-version-mismatch` 与 `lease-cold` 只打印，不拦 healthy。
- 单服务重启后先看新旧 pid；不是服务故障就执行 `acquire` 重写租约。
- 心跳是“最近一次事实全绿后刷新的时间”，不是进程存活时长；禁止用守护进程定时续租。
- `version: 2` 严格等值；升级 v3 必须同批迁移读取侧。

### 4.5 dev 管理员密码

密码来源优先级是：显式 OS env > `.local/dev/admin-password` > `.env` 链首次种子 > 生成并持久化。

`.env` 链只负责首次种子；已有持久文件后，改 `.env.local` 不再生效。轮换用 `mise run reset-admin`，成功后把同一个值写回持久文件。日志只打 source、file、persisted，不打印密码值、长度或 hash。

裸起 CP 且没有设置密码时，`DataSeeder` 会随机生成，任何通道都不披露；必须用 `reset-admin` 设置已知密码。账号行不存在时先按 §2.1 建行，再 reset。

### 4.6 springdoc 调试面

`spec/protocol/http/openapi.yaml` 是 wire 契约的唯一 SSOT；`/v3/api-docs` 与 Swagger UI 只是调试产物。出厂默认关闭：`XIHE_SPRINGDOC_ENABLED=false`。本地要打开时：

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

它是调试面，不是契约面：不收录 `/internal/**`，也比 live mapping 少报路由。对账一律用 `RouteContractParityTest`。

## 5. 测试入口

### 5.1 默认入口

```powershell
mise run test
mise run lint
mise run check:types
mise run validate
```

`test` 是串行聚合：ui → agent → cp → runtime:lib → cli，任一失败即停。并行版 `test:parallel` 只用于快速探测，不作为验收判据。

`lint` 是 keep-going 聚合器：第一道门红也会继续跑完，最后给出逐门 PASS/FAIL 与耗时。门数以 `node packages/xhkit/src/cli.mts gate list` 为准，不在文档抄固定数字。

`check:types` 覆盖 UI `typecheck` 与 e2e spec，通常耗时 20 到 40 秒。`validate` 也是 keep-going 聚合器：门段全部跑，test 放串行末段；任何一段红都使整体非 0。

### 5.2 按模块测试

| 面 | 命令 | 备注 |
|---|---|---|
| UI 单测 | `cd packages/ui; pnpm test:unit` | Vitest + jsdom |
| UI lint | `cd packages/ui; pnpm run lint` | 只覆盖 UI 包 |
| UI 增量 | `mise run test:ui:changed` | 收尾默认，report-only |
| CP 单测 | `mise run test:cp` | 默认 H2，不跑 docker-frozen |
| CP 基线 | `mise run test:cp:baseline` | 失败集合必须是已知基线的子集 |
| Agent | `mise run test:agent` | 默认排除 integration |
| Runtime | `mise run test:runtime` | 只跑 `--lib` |
| 仓根脚本 | `mise run test:cli` | 显式清单，新增测试要同批登记 |
| 集成 | `mise run test:integration` | T2；T3 需要 Docker |
| host E2E | `mise run test:e2e:host` | 自举隔离栈与独立构建 target |
| mock 快车道 | `mise run test:mock:smoke` | `XIHE_UI_PORT` 必须显式设置 |
| 夹具自测 | `mise run test:e2e:fixtures` | 不起栈，秒级 |

### 5.3 门与执行者

| 门 | 判据 | 执行面 |
|---|---|---|
| `check:config-schema` | 生成物与 CP schema 一致 | `mise run lint` |
| `lint:cp` | Checkstyle 全部规则按 error | `mise run lint` |
| `lint:agent` | mypy 对 `src/` 真实阻断 | `mise run lint` |
| `lint:runtime` | clippy `-D warnings` 加长度门 | `mise run lint` |
| `check:length-gates` | 四模块长度门都在 | `mise run lint` |
| `lint:i18n` | zh/en 键集合、占位符、静态引用 | `mise run lint` |
| `check:form-validation` | 受控输入接共享校验器 | `mise run lint` 与包级 lint |
| `check:filetree-ia` | 文件面板位置契约 | `mise run lint` 与包级 lint |
| `check:docs-gates` | 文档索引、字节、表格 | monitor 轮询，不进 validate |
| `check:dev-i18n-drift` | 中英 DEV 编号对称差与登记面 | report-only |

新增门时必须同时登记 owner、执行面和自测。只交付脚本而没有执行入口的，按真孤儿处理。

### 5.4 CP 构建目录参数

CP 的 `-Dxihe.target.dir` 必须用正斜杠。Git Bash 会把反斜杠路径转义成 `H:` 加控制或私用区字符，
Maven 随后把它当成仓内相对目录，生成 `packages/control-plane/H…` 构建树。

直接在 PowerShell 调用时，值必须整体引在一个参数里：

```powershell
cd packages/control-plane
mvn -o -q "-Dxihe.target.dir=C:/zeotmp/cp-build-a" test-compile
```

从 Git Bash 或其它 shell 调用时，先过 `scripts/cp-mvn.ps1`；它读取 POM 中唯一一条 guard 正则，
在启动 Maven 前拒绝反斜杠、控制字符、私用区字符、第二个冒号和多段相对路径：

```powershell
cd packages/control-plane
& ../scripts/cp-mvn.ps1 -TargetDir C:/zeotmp/cp-build-a test-compile
```

裸 `mvn` 同样不能绕过：POM 的 `validate` 阶段先执行 Enforcer guard，再执行 Checkstyle，因此非法值会在
任何输出目录创建前失败。默认 `target/` 路径不激活该 profile，普通构建行为不变。

回归包含参数校验与裸 `mvn validate` 反证：

```powershell
node --test ../scripts/__tests__/cp-mvn.test.mjs
```

## 6. Rust 构建缓存

构建产物位置由 `XH_CARGO_TARGET_ROOT` 决定，本机值写 gitignored 的 `mise.local.toml`。布局是 `<root>/{main,stack-N,e2e}`；linked worktree 再加一层 worktree 名。

优先级为 `CARGO_TARGET_DIR` > `XH_CARGO_TARGET_ROOT` > 旧推导。`.cargo/config.toml` 是生成物，由 `scripts/worktree-env.ps1` 写入 `target-dir`。换盘时只改 `mise.local.toml` 或环境变量，再重跑环境脚本。

`clean:runtime-sweep` 只作用于当前解析出的单个 target；`--maxsize` 无单位时按 MiB 计。水位是：≤12GB 正常，12 到 15GB 观察，≥15GB 告警，≥20GB 强制。`mise run clean` 是永久删除入口，不进回收站；执行前先停服务和构建。

## 7. 版本 bump

核心参考模块独立版本，权威来源只有各自 manifest；业务代码不出现版本字面量。
Go/MoonBit 研究实现使用各自 manifest，不进入主线 release version。

| 模块 | 权威来源 | 派生方式 |
|---|---|---|
| UI | `packages/ui/package.json` | Vite define |
| CP | `packages/control-plane/pom.xml` | `pom.properties` |
| Agent | `packages/agent/pyproject.toml` | `importlib.metadata` |
| Runtime | `packages/runtime/Cargo.toml` | `CARGO_PKG_VERSION` |

1. 选模块与 semver，只改该 manifest。
2. 需要时让工具刷新锁文件。
3. 在根 `CHANGELOG.md` 的 Unreleased 增条目。
4. 跑 `node packages/xhkit/src/gates/check-versions.mts`。
5. 重启该模块，核对 `/version` 与系统状态显示一致。

`GET /api/v1/version` 返回 `stackId`、`releaseChannel`、`startedAt`、`commit` 与各模块版本；不含 `modules.ui`。没有构建期注入时显示“未注入”，不伪造 commit。

## 8. 提交与开发期数据

### 8.1 提交信息

首行不带 emoji，不以句号结尾，也不要用“更新”“修改”“调整”“优化”“处理”“完善”“整理”开头。body 用裸段名 `改动:`、`判据:`、`引用:`，只写为什么与怎么验，不重复 diff。

合并分支前先跑 `node packages/xhkit/src/gates/check-commit-msg.mts --range develop..<branch> --enforce`。白名单只接受已进 develop、不可改写的既成事实，每条必须带 reason。

### 8.2 worktree

A03 的 PLAN 隔离实施复用固定池槽位。只有池内全忙且用户明确授权时才新建，并同批登记池表 `.local/xh-d28/worktree-pool.md`。

### 8.3 开发期数据

XH 尚未上线，本地和隔离栈的开发数据可以丢弃。schema 变更可以直接清库重建，不写回填脚本，不做双读双写，也不保留新旧快照兼容。

这条规则只适用于开发期数据；发布产物、备份、证据和仓库历史不在此列。清库前必须声明目标栈与库身份，避免误清他人 lane。
