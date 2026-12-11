---
title: DEV-043 - 运行方式与多栈
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 43
status: active
created: 2026-12-11
updated: 2026-12-11
family: DEV-002
doc_type: runbook
---

# DEV-043: 运行方式与多栈

本文是 [DEV-002](DEV-002-developer-guide.md) 拆出的运行方式册，覆盖日常开发、
detached 全栈、单 CP 调试、多栈并行与打包产物。
调试见 [DEV-044](DEV-044-fullstack-debugging.md)，测试入口见
[DEV-045](DEV-045-test-entry-points.md)，构建与版本见
[DEV-046](DEV-046-build-version-and-worktree.md)。

## 1. 日常开发：前台 `mise run dev`

最常用的是前台起栈：

```powershell
mise run dev
mise run dev -- -Check
```

PostgreSQL 跑在 Docker 里，CP、Runtime、UI 原生并行启动；Agent 等 CP readiness
通过后才启动。
CP 一直等不到时会显式失败并打印日志路径，不会把 Agent 悄悄起成降级状态。
PG 只绑回环地址，dev 允许空口令，prod 仍强制要求口令。

`mise run dev` 默认不导入配置，也不创建 Provider Connection。
需要时显式运行 `mise run dev:import-config`。
它不会自动把 `.env.dev` 当成应用配置；服务间凭据由
`packages/xhkit/src/lib/stack-secrets.mts` 按栈生成/读取，并只向每个目标注入它
自己的方向键。
显式覆盖时必须同时提供四把键，部分覆盖会被拒绝；旧 `XIHE_CP_API_TOKEN` 不再读取。

没有导入 `llm-provider` profile 时，聊天会返回 `503 LLM_NOT_CONFIGURED`。
配置导入只接受纯 JSON。
Session 自带 root branch；发聊天前必须有活跃的 SSE 订阅。
Bearer token 使用短 TTL，不写入数据库，并按正常登录流程刷新。

Runtime 的 `XIHE_WORKSPACE_HOST_ROOT` 是进程级宿主存储基目录，workspace 路径由它
派生。
`/health` 只是 liveness；`/ready` 不会等待所有 Sandbox 物化，workspace 首次操作时
才懒物化。

### 构建新鲜度

`health UP` 不等于当前进程跑的是最新代码。
重启前先看 `mise run dev:status` 的 `verdict`：

| verdict | 处理方式 |
|---|---|
| `fresh` | 可以启动 |
| `stale` 或 `missing` | 默认先 clean compile；确需旧类时加 `--no-rebuild` |
| `dirty` | 按非 fresh 处理 |

CP 构建目录按栈和 commit 隔离。
清理旧槽位用 `node packages/xhkit/src/cli.mts dev cp-clean`，默认 dry-run，
加 `-- --apply` 才删除。
外部复用栈跑 E2E 时，runner 会断言 CP build commit 与期望值一致；不匹配或
build-info 不可读都会 fail-fast。

日常会用到的命令：

| 命令 | 用途 |
|---|---|
| `mise run xihe -- --help` | 查看 CLI |
| `mise run dev:status` | 查看构建新鲜度与服务健康 |
| `mise run dev:import-config` | 显式导入非密钥配置 |
| `mise run dev:stop` | 停止 PG；先在终端 Ctrl+C 停原生任务 |
| `node packages/xhkit/src/cli.mts dev watch` | 健康监督与故障重启 |
| `mise run dev:reset` | 默认 dry-run；显式重置才备份重建 |
| `mise run reset-admin` | 重置 dev 管理员密码 |

## 2. 跨轮次存活：`dev:stack` 全栈

`mise run dev` 是前台进程，终端结束就会回收服务。
需要跨 turn 存活时改用 supervisor：

```powershell
node packages/xhkit/src/dev-stack.mts start --stack 4 --with-pg
mise run dev:stack -- --stack 4 --with-pg
node packages/xhkit/src/dev-stack.mts status --stack 4
node packages/xhkit/src/dev-stack.mts stop --stack 4
node packages/xhkit/src/dev-stack.mts stop --stack 4 --with-pg
```

- `start` 会等待四个 HTTP 服务 ready；失败时退出码为 2，并指向
  `.xihe-stacks/<n>/logs/*.err.log`。
- 日志与 pid 都放在 `.xihe-stacks/<n>/`；加 `--json` 可得到机器可读输出。
- `stop` 只杀 pid 文件记录的 wrapper 进程树，不按端口盲杀。
- 并行 worktree 必须使用不同 stack，因为同一 stack 共用 PG 库 `xihe_<n>`。
- xihe 不支持 `--next`，用 `--stack`。
- `start` 会解析、持久化并注入 dev 管理员密码，四个服务 ready 后把账号 upsert
  进数据库。

## 3. 只起 CP：H2 内存库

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

H2 只适合不含 PostgreSQL 特性的 CP 逻辑；涉及 JSONB、Flyway 或 PostgreSQL 行为的
测试仍要走 Testcontainers 或真实 PG。

## 4. 多栈并行

栈身份由 `XIHE_STACK_ID` 声明（`stack-1`..`stack-8`，默认 `stack-1`）。
启动器会据此派生端口、PG 库、容器前缀和路径；模块只读取派生出的
`XIHE_*_PORT` 环境。
下面的 1263x 是 stack-1 默认值。

| 栈 | UI | CP | Agent | Runtime | PG |
|---|---|---|---|---|---|
| stack-1 | 12630 | 12631 | 12632 | 12633 | 12634 |
| stack-2 | 12640 | 12641 | 12642 | 12643 | 12644 |
| stack-3、stack-4 | 12650、12660 段 | 同段派生 | 同段派生 | 同段派生 | 同段派生 |
| stack-5 到 stack-8 | 12700 起分段 | 同段派生 | 同段派生 | 同段派生 | 同段派生 |

```powershell
mise run dev:stack -- --stack 2
node packages/xhkit/src/stack-run.mts env-json --stack 2
```

- stack-1 路径不变；stack-2 及以上落在
  `.xihe-stacks/<n>/{workspaces,logs,state}`。
- 每栈另有 `.xihe-stacks/<n>/secrets.env`，保存三把方向性服务凭据与
  `XIHE_OPERATOR_TOKEN`；CP、Agent、Runtime 只收到自己方向的子集。
- 按需起栈，不追求常驻双栈。
  并行开发仍以四模块常驻分支为主。
- 非法或未登记的 stack id 会在启动时立即失败，不会回退默认栈。
- `mise run dev:stop` 与 `mise run dev:reset` 只作用于当前栈。
- 端口事实源在本仓 `packages/xhkit/src/lib/stack-ports.mts`；上层工作区的
  `scripts/ports.mjs` 只是镜像，两侧必须同批修改。
  `node packages/xhkit/src/cli.mts gate run check:ports` 会校验两侧，镜像缺失时 fail-closed。
- E2E 使用独立构建 target，不要求先停 dev 栈。

cargo target 家族见 [DEV-046](DEV-046-build-version-and-worktree.md)。
`CARGO_TARGET_DIR` 优先于 `XH_CARGO_TARGET_ROOT`；非默认栈自动派生独立 target，
避免两个栈互相覆盖同一个可执行文件。

## 5. 打包产物

打包路径面向"双击安装包，服务自启，访问 localhost"的分发形态，不是日常开发路径：

```powershell
node packages/pkg/launcher.mjs start --install <安装目录>
node packages/pkg/launcher.mjs status --stack 1 --json
node packages/pkg/launcher.mjs stop
node packages/pkg/build-installer.mjs
```

启动顺序是契约：PG TCP → CP `/actuator/health` 返回 200 → Agent → Runtime → UI。
每一步都用 readiness probe 加显式 timeout，不允许固定 sleep。

两个 launcher 职责不同：

- `packages/pkg/launcher.mjs` 是开发与冒烟用 supervisor，不负责 first-run；
  数据目录未初始化时会显式失败。
- 随包 Java Launcher 负责产品首启：解压 PG、`initdb`、生成 secrets、选择数据根、
  bootstrap JDBC 并打开浏览器。

产物只落 `.tmp/pkg/`，已被 git 忽略，不入库。
开发机上 `launcher.mjs status` 把 `mise run dev` 监听报成 `foreignListeners`
并返回 `ok:false`，是正确回答，不是故障。

第二个实例要同时隔离 `app/ports.json` 的五个端口、`LOCALAPPDATA` 数据根和安装目录。
payload 可以用 junction 只读共享。
Windows PostgreSQL 没有 `SO_REUSEADDR`，重复探测后刚失败的端口段不要复用。

已知限制：

- NSIS `Setup.exe` 壳尚未验证；当前可用路径是 stage 加 Java Launcher。
- launcher 仍把 stack-1 与 `xihe_1` 写死；独立数据根保证实例隔离，但正式多栈打包
  需要 launcher 读取 stack id。
- `status` 可能打印"stack is up"却退出 1；以文本判活，不要只看退出码。

## 6. 已冻结的 Docker Compose

全服务 Docker Compose 与 Docker workspace 执行后端当前冻结，日常只保留 PostgreSQL
容器。
workspace、MCP 和截图验证都必须走 host 路径；Compose 启动失败不得归因于 host v1。
