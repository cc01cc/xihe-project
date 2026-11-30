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

> 定位：从安装、起栈到验证一条真实链路的最短路径。
> 配置管理见 DEV-003，日志见 DEV-004，测试策略见 DEV-020/021/022。
> 具体读数与事故过程放 `evidence/`；本文只留当前命令、判据与边界。

## 1. 项目结构

```text
xihe/
├── packages/
│   ├── ui/                    # Vue 3 + Vite + Tailwind + reka-ui
│   ├── control-plane/         # Java 25 + Spring Boot 4 + Maven
│   ├── agent/                 # Python 3.12 + LangChain/LangGraph + uv
│   └── runtime/               # Rust 1.97.1 edition 2024 + cargo
├── docs/i18n/{zh-Hans,en}/    # 公开文档；编号规则见 DEV-030
├── scripts/                   # dev-host、reset-admin、扫描与门脚本
├── docker/images/workspace/   # workspace 容器镜像
├── mise.toml                  # 工具链与跨模块任务
└── docker-compose.yml         # 只用于 PostgreSQL
```

- UI 依赖在 `packages/ui/` 内用 pnpm 管理；根 `pnpm-workspace.yaml` 只约束包范围与构建白名单。
- 任务统一入口是 `mise run`。

## 2. 环境与安装

```powershell
mise install
mise run setup
```

- `.env` / `.env.dev` / `.env.test` / `.env.prod` 已入库，只含非敏感占位值；本机覆盖写 gitignored 的 `.env.local`。
- 工具链版本以 `mise.toml` 为准；Docker 只用于 PostgreSQL，WSL2 只作 Docker 后端。
- 本仓库可单独 clone：`mise run check:standalone` 验证不依赖上层 ONE 工作区。
- 端口默认值的事实源是 `scripts/lib/stack-ports.mjs`；ONE 侧 `config/ports.mjs` 只是镜像。
- Checkpoint 存储默认 `git`；`self` 只允许在 dev/staging 且显式 `XIHE_CHECKPOINT_SELF_ACK=1` 时开启。

模块级依赖命令：

| 模块 | 命令 |
|---|---|
| UI | `cd packages/ui; pnpm install` |
| Agent | `cd packages/agent; uv sync --all-extras` |
| CP | `cd packages/control-plane; mvn dependency:resolve` |
| Runtime | `cd packages/runtime; cargo fetch` |

### 2.1 首跑建号

默认不建号：`cp.bootstrap.seed-admin=${XIHE_SEED_ADMIN:false}`。空库时 `/api/v1/auth/bootstrap-status` 返回
`{"initialized":false}`，UI 进 `/onboarding`，首个注册账号承担管理员职责。

| 场景 | 开关 | 结果 |
|---|---|---|
| 全新安装 | 不设或 `false` | 0 账号，走 onboarding |
| 开发/测试/演示 | `true` | `admin@xihe.local` 可登录 |

```powershell
$env:XIHE_SEED_ADMIN = 'true'
$env:XIHE_DEV_ADMIN_PASSWORD = '<足够强的密码>'
mise run dev:host
```

种子里有两处幂等：命中邮箱就复用、不覆盖密码。补建账号后再撤掉开关重启一次。
`reset-admin` 只做 UPDATE，账号行不存在时 exit 3，不是这条补救的替代。

dev 车道在操作者未显式设置 `XIHE_SEED_ADMIN` 时会补 `true`；想复现全新安装，显式设 `false`。

## 3. 运行模式

### 3.1 模式 A：`dev:host` 日常开发

```powershell
mise run dev:host
mise run dev:host:check
```

启动顺序：PostgreSQL → CP、Runtime、UI 并行；Agent 等 CP readiness 后再起。
CP 等不到时显式失败并打印日志路径，不会把 Agent 起成 degraded。

- PostgreSQL 在 Docker，其余服务原生；PG 只绑回环，dev 允许空口令，prod 仍必填。
- 启动前跑 `mise run check:runtime-target`；FORCE 线会阻止启动。
- 默认不导入配置，也不创建 Provider Connection；需要时显式跑 `dev:host:import-config`。
- `dev:host` 不加载 `.env.dev`；内部服务 token 需自行注入，或用 `scripts/dev-host.ps1 -Start`。
- 未导入 `llm-provider` profile 时，聊天返回 503 `LLM_NOT_CONFIGURED`；配置导入只接受纯 JSON。
- Session 自带 root branch；发聊天前必须有活跃 SSE 订阅；Bearer 900s 过期，token 不入库。
- Runtime 的 `XIHE_WORKSPACE_HOST_ROOT` 是进程级宿主存储基目录；workspace 路径由它派生。
- `/health` 是 liveness；`/ready` 不等待全部 Sandbox 物化，workspace 首次操作时懒物化。

**构建新鲜度**：`health UP` 不等于跑的是当前代码。重启前先看
`mise run dev:host:status` 的 `verdict`，只有 `fresh` 可信。

| verdict | 处理 |
|---|---|
| `fresh` | 可启动 |
| `stale` / `missing` | 默认先 clean compile；确需旧类加 `--no-rebuild` |
| `dirty` | 按非 fresh 处理 |

构建目录按栈和 commit 隔离；清理用 `mise run dev:host:cp-build:clean`，默认 dry-run。
外部复用栈跑 E2E 时，runner 会断言 CP build commit 与期望值一致。

常用命令：

| 命令 | 说明 |
|---|---|
| `mise run xihe -- --help` | 查看 CLI |
| `mise run dev:host:status` | 构建新鲜度与服务健康 |
| `mise run dev:host:import-config` | 显式导入非密钥配置 |
| `mise run dev:host:provider-init` | 创建或复用 Provider Connection |
| `mise run dev:host:stop` | 停 PG；先 Ctrl+C 停原生任务 |
| `mise run dev:host:watch` | 健康监督与故障重启 |
| `mise run dev:reset` | 默认 dry-run；显式重置才备份重建 |
| `mise run reset-admin` | 重置 dev 管理员密码 |

### 3.2 模式 A2：detached 全栈

`dev:host` 是前台的，终端结束会回收服务。需要跨 turn 存活时用 supervisor：

```powershell
node scripts/dev-stack.mjs start --stack 4 --with-pg
node scripts/dev-stack.mjs status --stack 4
node scripts/dev-stack.mjs stop --stack 4
```

- 等服务四个 HTTP ready，默认 300s；失败退出码 2，并指向 `.xihe-stacks/<n>/logs/*.err.log`。
- 日志与 pid 在 `.xihe-stacks/<n>/`；`--json` 给机器可读输出。
- 并行 worktree 必须用不同 stack；`stop` 只杀 wrapper 进程树，不按端口盲杀。
- `start` 自己解析、持久并注入 dev 管理员密码，四服务 ready 后 upsert 进库。

### 3.3 模式 B：Docker Compose（冻结）

服务容器化与 docker 构建从 2026-10-07 起冻结；只有 PostgreSQL 保留容器。
工作区 docker 执行后端自 PLAN-0618 起也冻结，新建工作区只有 `direct_attach`。
不要把 Compose 失败归因于 host v1；workspace/MCP/截图验证必须走 host。

### 3.4 模式 C：单模块宿主测试

CP 可用 H2 起，不依赖 PostgreSQL 或 Docker：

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

### 3.5 模式 D：多栈并行

栈身份由 `XIHE_STACK_ID` 声明；启动器派生端口、PG 库、容器前缀与路径。
本文示例中的 1263x 都是 stack-1 默认值。

| 栈 | UI | CP | Agent | Runtime | PG |
|---|---|---|---|---|---|
| stack-1 | 12630 | 12631 | 12632 | 12633 | 12634 |
| stack-2 | 12640 | 12641 | 12642 | 12643 | 12644 |
| stack-3 / 4 | 12650 / 12660 段 | … | … | … | … |
| stack-5..8 | 12700 起分段 | … | … | … | … |

```powershell
mise run dev:stack -- --stack 2
node scripts/stack-run.mjs env-json --stack 2
```

- 按需起栈，不追常驻双栈；并行开发以四模块常驻分支为主。
- stack-1 路径不变；stack≥2 落 `.xihe-stacks/<n>/{workspaces,logs,state}`。
- 非法或未登记的 stack id 启动即失败，不回退默认栈。
- 端口事实源在本仓 `scripts/lib/stack-ports.mjs`；ONE 侧只是镜像，改一侧必须同批改另一侧。
- 迁移号、迁移不可变、迁移测试覆盖三道门都不接 `validate`；先证明能响，再挂流水线。

### 3.6 模式 E：打包产物

面向「双击安装包 → 服务自启 → localhost」的分发形态，不是日常开发路径。

```powershell
mise run pkg:launcher -- start --install <安装目录>
mise run pkg:launcher -- status --stack 1 --json
mise run pkg:launcher -- stop
mise run pkg:installer
```

- 顺序是契约：PG TCP → CP `/actuator/health` 200 → Agent → Runtime → UI。
- 每一步都是 readiness probe + 显式 timeout，没有固定 sleep。
- `pkg:launcher` 是开发/冒烟 supervisor，不做 first-run；产品首启由随包 Java Launcher 负责。
- 产物只落 `.tmp/pkg/`，gitignored，不入库。
- 开发机上 `status` 把 dev:host 监听报成 `foreignListeners` 是正确回答，不是故障。
- NSIS 安装器壳尚未验证；当前可用路径是 stage + Java Launcher。

## 4. 全栈调试

```powershell
mise run dev:host
```

热循环目标：dev 通道改一行 ≤30s；验证通道保持 per-sha 构建根。

### 4.1 手工验一条链路

1. `POST /api/v1/auth/login` 取 `accessToken`。
2. `GET /api/v1/auth/me` 取当前 workspace。
3. `GET /api/v1/workspaces/{id}/agents` 选一个 principal。
4. `POST /api/v1/sessions` 建会话，必须带 `agentPrincipalId`。
5. `GET /api/v1/sessions/{id}/branches` 取 root branch。
6. 保持 `GET /api/v1/events?sessionId=` 的 SSE 连接。
7. `POST /api/v1/chat` 带 session、branch、content；token/done 从 SSE 返回。

| 陷阱 | 排查 |
|---|---|
| 404 | 路由统一用 `/api/v1` 公开面、`/internal/v1` 服务间面 |
| SSE 401 | 先登录刷新 token；401 后 UI 会清 token 跳登录，不要循环重试 |
| `409 SSE_SUBSCRIPTION_REQUIRED` | 先建 SSE 订阅再 chat |
| `done` 后 SSE 关闭 | 只有断开、删除会话或不可写才 complete |
| 流式卡首字符 | hint token 走追加；无 hint 走 parser 替换 |
| 日志泄露 | `litellm.suppress_debug_info`、日志脱敏、`scan-log-secrets.mjs` |

### 4.2 一键验证

```powershell
$env:XIHE_VERIFY_PASSWORD = '<admin 密码>'
mise run xihe -- verify --stack 2 --email admin@xihe.local --workspace <wsId> --yes
```

- `--stack`、`--email`、`--workspace` 必填；CLI 不回退登录响应里的 workspace。
- A 档全部必过；B 档只要求聊天受理并返回 `runId`。
- 退出码：0 成功；1 失败；2 缺目标或凭据；4 B 档前置缺失；5 run 等待超时。
- 会创建 principal、session、chat run，并真实调用模型；用隔离栈与测试 workspace。

### 4.3 dev:host 与 dev:stack 的差别

| 入口 | 前台/后台 | 写 lease | 用途 |
|---|---|---|---|
| `dev:host` | 前台 | 否 | 日常开发，随终端退出 |
| `dev:stack` | detached | 是 | 跨 turn 存活，供 E2E 与并行工作 |

用 `dev:host` 起过一轮再看 `dev-stack status`，可能报 `orphan` 或死 pid；这是正常状态，
执行 `acquire` 认领即可。

`--stack` 有两种语义：`dev-stack` 收栈号；`cp-build-clean` 收目录名。写错时后者可能静默空转。

### 4.4 dev-stack 租约

`.xihe-stacks/<n>/lease.json` 记录「这栈是谁起的」。判据是事实压过意图：
端口、进程、PG、心跳核得上才算健康。

- 退出码：0 健康；1 非 healthy、gc 有候选、stop 有残留；2 参数或环境错误。
- pid 那一代合成一条 `lease-incarnation-stale`；端口不监听、心跳过期、声明失配各自点名。
- `cp-version-mismatch` 与 `lease-cold` 只打印，不拦 healthy。
- 单服务重启后先看新旧 pid；不是服务故障就 `acquire` 重写租约。
- 心跳是最近一次事实全绿后刷新的时间，不是进程存活时长；禁止守护进程定时续租。
- `version: 2` 严格等值；升级 v3 必须同批迁移读取侧。

### 4.5 dev 管理员密码

来源优先级：显式 OS env > `.local/dev/admin-password` > `.env` 链首次种子 > 生成并持久。

- `.env` 链只做首次种子；已有持久文件后改 `.env.local` 不再生效。
- 轮换用 `mise run reset-admin`；成功后把同一个值写回持久文件。
- 日志只打 source / file / persisted，不打印密码值、长度或 hash。
- 裸起 CP 且未设密码时，`DataSeeder` 走随机生成，任何通道都不披露；必须 `reset-admin` 设已知密码。
- 账号行不存在时先按 §2.1 建行，再 reset。

### 4.6 springdoc 调试面

`docs/api/openapi.yaml` 是 wire 契约唯一 SSOT；`/v3/api-docs` 与 Swagger UI 只是调试产物。
出厂默认关闭：`XIHE_SPRINGDOC_ENABLED=false`。本地要开时：

```powershell
$env:XIHE_SPRINGDOC_ENABLED = 'true'
mise run dev:host
```

| 路径 | 关闭 | 开启 |
|---|---|---|
| `/v3/api-docs` | 404 | 200 |
| `/v3/api-docs.yaml` | 404 | 200 |
| `/swagger-ui/index.html` | 404 | 200 |
| `/swagger-ui.html` | 404 | 302 |

它是调试面不是契约面：不收录 `/internal/**`，也比 live mapping 少报路由；
对账一律用 `RouteContractParityTest`。

## 5. 测试入口

### 5.1 默认入口

```powershell
mise run test
mise run lint
mise run check:types
mise run validate
```

- `test` 是串行聚合：ui → agent → cp → runtime:lib → cli，失败即停。
- 并行版 `test:parallel` 只用于快速探测，不作验收判据。
- `lint` 是 keep-going 聚合器：首门红也跑完，末尾给逐门 PASS/FAIL 与耗时。
- 门数以 `node scripts/lint-run.mjs --list` 为准，不在文档抄数。
- `check:types` 覆盖 UI `typecheck` 与 e2e spec，约 20–40s。
- `validate` 是 keep-going 聚合器：门段全跑，test 串行末段；任一红则整体非 0。

### 5.2 分模块命令

| 面 | 命令 | 备注 |
|---|---|---|
| UI 单测 | `cd packages/ui; pnpm test:unit` | Vitest + jsdom |
| UI lint | `cd packages/ui; pnpm run lint` | 只覆盖 UI 包 |
| UI 增量 | `mise run test:ui:changed` | 收尾默认，report-only |
| CP 单测 | `mise run test:cp` | 默认 H2，不跑 docker-frozen |
| CP 基线 | `mise run test:cp:baseline` | 失败集合 ⊆ 已知基线才过 |
| Agent | `mise run test:agent` | 默认排除 integration |
| Runtime | `mise run test:runtime` | 只跑 `--lib` |
| 仓根脚本 | `mise run test:cli` | 显式清单，新增测试要同批登记 |
| 集成 | `mise run test:integration` | T2；T3 需 Docker |
| host E2E | `mise run test:e2e:host` | 自举隔离栈与独立构建 target |
| mock 快车道 | `mise run test:mock:smoke` | `XIHE_UI_PORT` 必须显式设置 |
| 夹具自测 | `mise run test:e2e:fixtures` | 不起栈，秒级 |

### 5.3 门与执行者

| 门 | 判据 | 执行面 |
|---|---|---|
| `check:config-schema` | 生成物与 CP schema 一致 | `mise run lint` |
| `lint:cp` | Checkstyle 全部规则按 error | `mise run lint` |
| `lint:agent` | mypy 对 `src/` 真实阻断 | `mise run lint` |
| `lint:runtime` | clippy `-D warnings` + 长度门 | `mise run lint` |
| `check:length-gates` | 四模块长度门都在 | `mise run lint` |
| `lint:i18n` | zh/en 键集合、占位符、静态引用 | `mise run lint` |
| `check:form-validation` | 受控输入接共享校验器 | `mise run lint` 与包级 lint |
| `check:filetree-ia` | 文件面板位置契约 | `mise run lint` 与包级 lint |
| `check:gate-executors` | 真孤儿门为 0 | `mise run lint` |
| `check:docs-gates` | 文档索引、字节、表格 | monitor 轮询，不进 validate |
| `check:dev-i18n-drift` | 中英 DEV 编号对称差与登记面 | report-only |

新增门时必须同时登记 owner、执行面与自测；只交付脚本没有执行入口的，按真孤儿处理。

## 6. Rust 构建缓存

构建产物位置由 `XH_CARGO_TARGET_ROOT` 决定，本机值写 gitignored 的 `mise.local.toml`。
布局是 `<root>/{main,stack-N,e2e}`；linked worktree 再加一层 worktree 名。

优先级：`CARGO_TARGET_DIR` > `XH_CARGO_TARGET_ROOT` > 旧推导。

- `.cargo/config.toml` 是生成物，由 `scripts/worktree-env.ps1` 写入 `target-dir`。
- 换盘只改 `mise.local.toml` 或环境变量，再重跑环境脚本。
- `clean:runtime-sweep` 只作用于当前解析出的单个 target；`--maxsize` 无单位按 MiB 计。
- 水位：≤12GB 正常；12–15GB 观察；≥15GB 告警；≥20GB 强制。
- `mise run clean` 是永久删除入口，不进回收站；先停服务/构建。

## 7. 版本 bump

四个模块独立版本，权威来源只有各自 manifest；业务代码不出现版本字面量。

| 模块 | 权威 | 派生 |
|---|---|---|
| UI | `packages/ui/package.json` | Vite define |
| CP | `packages/control-plane/pom.xml` | `pom.properties` |
| Agent | `packages/agent/pyproject.toml` | `importlib.metadata` |
| Runtime | `packages/runtime/Cargo.toml` | `CARGO_PKG_VERSION` |

1. 选模块与 semver，只改该 manifest。
2. 需要时让工具刷新锁文件。
3. 在根 `CHANGELOG.md` 的 Unreleased 增条目。
4. 跑 `node scripts/check-versions.mjs`。
5. 重启该模块，核对 `/version` 与系统状态显示一致。

`GET /api/v1/version` 返回 `stackId`、`releaseChannel`、`startedAt`、
`commit` 与各模块版本；不含 `modules.ui`。没有构建期注入时显示「未注入」，不伪造 commit。

## 8. 提交与开发期数据

### 8.1 提交信息

- 首行不带 emoji、不以句号结尾、不用「更新/修改/调整/优化/处理/完善/整理」开头。
- body 用裸段名 `改动:` / `判据:` / `引用:`，只写为什么与怎么验，不重复 diff。
- 合并分支前先跑 `node scripts/check-commit-msg.mjs --range develop..<branch> --enforce`。
- 白名单只接受已进 develop、不可改写的既成事实，每条必须带 reason。

### 8.2 worktree

A03 的 PLAN 隔离实施复用固定池槽位；只有池内全忙且用户明确授权才新建，
并同批登记池表 `.local/xh-d28/worktree-pool.md`。

### 8.3 开发期数据

XH 尚未上线，本地/隔离栈的开发数据可丢弃：schema 变更可直接清库重建，
不写回填脚本、不做双读双写、不保留新旧快照兼容。

- 仅限开发期数据；发布产物、备份、证据与仓库历史不在此列。
- 清库前必须声明目标栈与库身份，避免误清他人 lane。
