# 评测夹具（evaluation fixtures）

本目录是评测与测试侧的确定性夹具：远程 MCP 服务、脚本化假 LLM、最小 OAuth 端点，以及 lane 编排脚本。
它们不属于生产面：没有生产代码引用，没有外部副作用，计数只在内存里。

## 1. MCP fixture server

`mcp-fixture-server.mjs` 提供一条可注入的合成工具面，用来在真实工具调用路径上评测
`failure_budget` 这类判据。

| 工具 | 行为 |
|---|---|
| `always_failing` | 每次调用都返回 `isError: true` 与确定性 JSON；用于驱动 loop detection 级联（2 warn / 3 refuse / 5 → `RUN_NO_PROGRESS`） |

不暴露 `apply_patch`：它是既有 system tool（Gateway-public、require_approval）。
「工具存在但未授权」应通过 system `tools/list` 加 approval/deny 事实证明，而不是造一个同名假工具。

```bash
node packages/agent/evaluation/fixtures/mcp-fixture-server.mjs
node packages/agent/evaluation/fixtures/smoke-mcp-fixture.mjs   # 自检
```

| env | 默认 | 说明 |
|---|---|---|
| `XIHE_EVAL_MCP_PORT` | `12761` | 监听端口（避开 12630–12634） |
| `XIHE_EVAL_MCP_BIND` | `127.0.0.1` | 绑定地址 |
| `XIHE_EVAL_MCP_ACCESS_TOKEN` | 空 | 设置后要求 `Authorization: Bearer <token>`；空 = 不校验（仅本机） |

只读证据端点：`GET /__eval/state` → `{toolsListed, calls, alwaysFailingCalls, rejectedAuth}`。

## 2. 为什么用 remote HTTP 而不是 stdio

stdio MCP 会话由 Runtime 在 **workspace 容器内**以 `exec attach` 承载
（`packages/runtime/src/mcp_session.rs`）。当前 Docker 只保留 PostgreSQL 一个容器，
host 模式下没有 workspace 容器，stdio fixture 不可达；remote HTTP MCP 是 host 模式唯一可注入的
合成工具面。

remote 路线有两条硬约束：

1. `PUT /api/v1/workspaces/{id}/mcp-config` 对 remote 条目只保留 `url`，headers 被丢弃；
2. Runtime 的 `remote_mcp` 强制非空 Bearer，token 只能来自 CP 的 OAuth broker。

所以绑定时走与 UI e2e 相同的 OAuth 路径（原 `packages/xhkit/src/e2e-host.mts`，xhkit 包已退役；现入口是 `packages/xihe-cli` 的 host E2E 的 `XIHE_FAKE_MCP_*`
配合 `fake-oauth-server.mjs`）。不要试图在 `mcpServers` 里塞 `headers`。

## 3. 确定性 lane

`lane-setup.mjs` 把评测栈变成可重复环境：启动假 LLM、OAuth、MCP 三个 fixture，
seed CP 的 principal、grant、tool-face 与临时 provider connection，切换 instance `llm-provider`
与 workspace `runMaxTurns`，授权 remote MCP，并可直接跑评测 CLI。

```bash
node packages/agent/evaluation/fixtures/lane-setup.mjs setup
node packages/agent/evaluation/fixtures/lane-setup.mjs status
node packages/agent/evaluation/fixtures/lane-setup.mjs run --lane invariant --rounds 3
node packages/agent/evaluation/fixtures/lane-setup.mjs teardown
```

`setup` 的临时变更在 `teardown` 时恢复或删除：

| 变更 | teardown 处置 |
|---|---|
| provider connection `eval-fake-llm` | 删除 |
| instance `llm-provider` profile | 恢复原值（原本为空则清空） |
| workspace `agent-runtime.runMaxTurns` | 恢复原值（默认 25） |
| eval session/run | 删除 |
| remote MCP OAuth 授权 | 撤销 |
| principal 直授 grant / workspace 绑定 | 删除 / 解绑 |

设计保留项（没有删除 API）：principal 行（下次 setup 按名字回收复用）、tool-face 行、OAuth server 注册。
fixture 进程在 teardown 时停止。`XIHE_DEV_ADMIN_PASSWORD` 只从 env 读取，不落 argv、不打印。

| env | 默认 | 说明 |
|---|---|---|
| `XIHE_EVAL_CP_URL` | `http://127.0.0.1:12651` | 评测用 CP |
| `XIHE_EVAL_ADMIN_EMAIL` | `admin@xihe.local` | 管理员账号 |
| `XIHE_DEV_ADMIN_PASSWORD` | 必填 | 只从环境读取 |
| `XIHE_EVAL_MCP_PORT` / `LLM_PORT` / `OAUTH_PORT` | `12761` / `12762` / `12763` | fixture 端口 |
| `XIHE_EVAL_LLM_MODEL` | `eval-fake-model` | 脚本模型名 |
| `XIHE_EVAL_CONNECTION_KEY` | `eval-fake-llm` | 临时 provider connection 的 key |
| `XIHE_EVAL_RUN_MAX_TURNS` | `2` | invariant 预算触发值 |
| `XIHE_EVAL_MCP_BIND` | `0.0.0.0` | CP 只接受 `host.docker.internal` 的明文 HTTP，仍强制 Bearer |

`fake-llm-server.mjs` 按提示词脚本化返回文本或 `always_failing` 调用，只读计数器在
`GET /__eval/state`；`oauth-fixture-server.mjs` 提供 CP 绑定 remote MCP 所需的最小 OAuth 端点。
二者与 MCP fixture 共用 `XIHE_EVAL_MCP_ACCESS_TOKEN`。

`run` 子命令把 `XIHE_EVAL_PROVIDER` / `XIHE_EVAL_MODEL` / `XIHE_EVAL_AGENT_PRINCIPAL` /
`XIHE_EVAL_TOKEN` / `XIHE_EVAL_TOOL_SURFACE` 透传给评测 CLI。

## 4. 自检

三条 fixture 自检都是 L0，不依赖栈，成功退出 0：

```bash
node packages/agent/evaluation/fixtures/smoke-fake-llm.mjs
node packages/agent/evaluation/fixtures/smoke-oauth-fixture.mjs
node packages/agent/evaluation/fixtures/smoke-mcp-fixture.mjs
```

`smoke-mcp-fixture.mjs` 在随机端口起服务，跑
`health → initialize → tools/list → tools/call(always_failing) → state`，
断言工具可见、失败可复现、计数递增，然后关闭进程。

## 5. 边界

- 仅在评测与测试侧使用；不得登记进生产 workspace 配置或 e2e-host 的默认 fixture 集。
- 端口与路径不写死宿主绝对路径；评测运行目录（`.local/evaluation/**`）Git-ignored。
