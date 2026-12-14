---
title: DEV-020 - 测试策略与入口
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 20
status: active
created: 2026-07-10
updated: 2026-12-14
doc_type: standard
---

# DEV-020: 测试策略与入口

测试分四层：单元证明模块边界内正确，集成证明模块按同一份契约协作，E2E 证明真实进程与浏览器能走通，契约测试证明两侧对同一个 schema。四层不能互相替代，绿一层只说明那一层的对象通过。

本册是测试话题的单一入口：分层、目录、命令、判据、隔离、评测、门与假绿排查都在这里。
命令以 `mise.toml` 的 `[tasks.*]` 为准，不抄用例数与门数（`mise tasks` 现查）。

适用范围：改代码前后选层补测、跑验收、判读失败归属。环境与栈见 DEV-002，文档规则见 DEV-030。

## 1. 分层总览

| 层 | 证明什么 | 主入口 |
|---|---|---|
| 单元 | 模块边界内逻辑 | `mise run test` |
| 集成 | 跨模块契约 | `mise run test:integration:t2` |
| E2E | 真实进程与浏览器链路 | `mise run test:mock` |
| 契约 | 两侧对同一 schema | 门 `check:openapi` |

默认只跑受影响子集；全量只在三个触发点：卡面验收判据全绿、跨层契约合并前、发布或归档前。「默认不跑」不等于「已覆盖」。

## 2. 单元层

### 2.1 四模块矩阵

| 模块 | 框架 | 测试位置 | 入口 |
|---|---|---|---|
| UI | Vitest + jsdom | `packages/ui/src/**/*.spec.ts` | `mise run test:ui` |
| CP | JUnit 5 + Mockito | `packages/control-plane/src/test/java/` | `mise run test:cp` |
| Agent | pytest + pytest-asyncio | `packages/agent/tests/unit/` | `mise run test:agent` |
| Runtime | cargo test | `packages/runtime` 的 `*_test.rs` | `mise run test:runtime:lib` |

### 2.2 分层规则

- UI 用 `vitest run` 扫 `src/**/*.spec.ts` 并排除 `e2e/**`；setup 先 `src/test-setup.ts`，再 `src/tests/setup.ts`。
- UI 单测脚本名后直接跟 spec 路径，禁写 `--`：pnpm 会把 `--` 拼进命令，vitest 丢掉过滤条件跑全量且零告警。
- CP 用 H2 内存库只测非 JSONB；JSONB 实体必须 Testcontainers PostgreSQL，H2 不暴露 JSONB 问题。
- CP surefire 默认 `forkCount=2`、`reuseForks=true`、`-Xmx2g`；`docker-frozen` 组默认排除，`-Dgroups=docker-frozen` 才恢复。
- Agent pytest 默认 `-m "not integration"`；漏标 `integration` 的集成文件由 `tests/unit/test_integration_markers.py` 拦下。
- Runtime 单元用 `cargo test --lib`，不启容器；需要 Docker 的用例走 `#[ignore]` 或 feature 门控。
- mock 只替代边界之外的依赖；`console.warn` 不能替代用户可见错误；新测试用顶层 import。

### 2.3 判据

- 覆盖率目标：UI ≥70%、CP ≥80%、Agent ≥80%、Runtime ≥70%；缺口以覆盖率报告为准，本册不记快照。
- UI 稳定：同 commit 同机 `CI=1` 串行 3 轮，文件数、用例数、failed 一致，skipped 恒等，Duration 极差 ≤5%。
- 顺序依赖：先 `--maxWorkers=1` 隔离，再 `--sequence.shuffle` 至少 3 个种子全绿。
- mock 绿只是本模块在该替身下正确，不能当集成、E2E 或终态证据。

## 3. 集成层

| 层 | 范围 | 环境 |
|---|---|---|
| T1 | 单模块内部 | 纯 mock |
| T2 | 跨模块接口契约 | 真实进程或受控 stub |
| T3 | 多模块真实通信 | Docker compose 栈 |

T2 由三处实现：

- CP：`mvn test -Dtest="crossmodule/*"`，WireMock 打桩外部进程。
- Agent：`uv run pytest tests/integration/test_cp_stub_integration.py`。
- Runtime：`cargo test --test cp_stub_integration_test`。

T3 由 `mise run test:integration:t3` 起 postgres、control-plane、agent、runtime 四个容器，轮询健康后跑真实用例；退出时无条件 `docker compose down`。
`mise run test:integration` 等于 t2 加 t3；T3 需要 Docker，不进默认 `test` 聚合。

断言判据：

- T2 至少一条真实进程链路（HTTP、SSE 或数据库），断言落在 body、Content-Type、端点路径与状态码；只断状态码会放过契约漂移。
- mock URL 必须与 OpenAPI 路径一致：公开面 `/api/v1`，服务间 `/internal/v1`。
- 失败留四项：脱敏请求/响应摘要、服务日志片段、commit 与环境、是否预存失败。

契约源只指路，不抄字段：

- HTTP：`spec/protocol/http/src/` 是模块化源，`spec/protocol/http/openapi.yaml` 是 bundle 产物。
- SSE：`spec/protocol/event-stream.md`；MCP：`spec/protocol/mcp.md`；会话：`spec/session/`；配置：`config-schemas/*.json`。

## 4. E2E 层

### 4.1 车道

| 车道 | 入口 | 覆盖 |
|---|---|---|
| mock | `mise run test:mock` | UI 状态与路由 |
| mock 单 spec | `pnpm exec playwright test --config e2e/playwright.config.ts` | 同上，定位快 |
| host profile | `XIHE_E2E_PROFILE=host` | 按 `@host` 标记筛选 |
| real provider | `e2e/real/*.spec.ts` | 真实模型调用 |

UI 侧命令都在 `packages/ui` 下执行；`test:e2e` 与 `test:e2e:nav-click` 是包内脚本。

### 4.2 规则

- mock 车道不起后端：vite 由 `webServer` 起，后端请求由 Playwright `route` 拦截；`reuseExistingServer: false` 不复用别人的服务器。
- `XIHE_UI_PORT` 未设时用非 stack 端口 12750；显式设置必须避开 stack 段（12630–12634、12640–12644 等）。
- mock 车道跑 `chain-proof.setup.ts`：`globalSetup` 用真实请求自证链路，与期望不符即红。
- 真实栈验收先起栈，再设 `XIHE_E2E_EXTERNAL_SERVER=1` 与 `XIHE_E2E_PROFILE=host`，对已起栈跑 `@host` 或 `e2e/real` 的 spec。
  **2026-12-14 修正**：`mise run test:e2e:host:real` 曾调已退役的 `scripts/e2e-host.mts`；现改为对已起的栈直驱 Playwright（内部设 `XIHE_E2E_PROFILE=host` + `XIHE_E2E_EXTERNAL_SERVER=1`、`--retries=0`）。先用 `mise run dev` 起栈，再 `mise run test:e2e:host:real -- e2e/real/<spec>.spec.ts`。
- real 车道需要 `XIHE_E2E_REAL_XIAOMI_KEY` 与 `XIHE_E2E_REAL_ROUTE`（`native` 或 `openai-compat`）；真实模型产生费用，只做专项。
- real 车道的方向性服务凭据不在 `.env` 链里：它们在 `.xihe-stacks/<n>/secrets.env`
  （`scripts/lib/stack-secrets.mts:17,30` 按栈生成），只有 `scripts/stack-run.mts:239`
  会注入 CP / Agent / Runtime 进程。
- Playwright 继承的是 `xihe` CLI 的 env（`.env` → `.env.$XIHE_ENV` → `.env.local`，
  `packages/xihe-cli/index.mts:28`），因此拿不到 `XIHE_AGENT_API_TOKEN`、
  `XIHE_RUNTIME_INBOUND_TOKEN`、`XIHE_RUNTIME_SERVICE_TOKEN`。
- 跑 real 车道前必须自行从该栈的 `secrets.env` 把这三项导出到当前 shell；
  否则调内部面的 spec 会因缺 token 直接 fail-closed。
- 检测到真实 provider 凭据时 trace 自动关闭，截图只留失败，避免请求体进证据。
- config 的 `retries` 默认 1；flaky 必须修或打印出现次数，不得靠重试静默转绿。
- fake LLM 只证明受控 provider 的行为；mode 门控 spec 缺夹具前提时，skip 会腐烂成「报表像通过」。
- 浏览器只用 Chrome Beta；有头模式全机单窗口串行，跑完即关。

### 4.3 视觉回归与证据

- 截图基线只在 Linux 比对；Windows 上的「通过」等于没比对，报告须写「Linux lane 未跑」。
- 每轮证据独立归档 `<日期>-<批次>/`：`README.md`、`readings.json`、`shots/`、`logs/`。
- README 回答四问：哪轮哪个 commit、什么视口、通过/失败/跳过各多少、Linux lane 是否真跑。

## 5. 测试数据与隔离

- `config/test-lanes.json` 是 p0/nightly 选择与墙钟预算的事实源：`artifactRoot` 为 `.local/test-lanes`，nightly 各 4 分片，单车道 >600s 告警、>1200s 判失败。
- 预算按整条调用计，不是单用例超时；超时后按输出的 resume 命令续跑，不重头。
- CP 一个输出目录只能有一个写者：并行用 `-Dxihe.target.dir=<abs-dir>`（值整体引成一个参数、只用正斜杠），或 `-Dxihe.build.suffix=-b`。
- `mise run test:cp` 自己取单树锁并拒绝并发；fork 期发现 target 被替换时 exit 4，按环境冲突处理，不当回归。
- CP 每个 fork 独占 Spring 上下文与 Testcontainers PG；本轮容器带 `xihe.cp.test.run-id` 标签，收尾核对残留。
- 并发 E2E 车道必须隔离产物：`XIHE_MOCK_OUTPUT_DIR` 换 artifact 目录、`XIHE_MOCK_REPORT_FILE` 换报告；共用 `test-results/` 会互删，失败信息里没有任何断言。
- 评测与集成只用合成或脱敏数据；原始输入输出只落 git-ignored 的输出目录，报告不含正文与工具参数。
- 工作区与栈数据按 stack id 分根，测试不复用日常数据库；需要重建时按 DEV-002 的重置路径。

## 6. Agent 评测与 LLM 确定性

数据在 `packages/agent/evaluation/`，执行代码在 `src/xihe_agent/evaluation/`；当前契约 v2，v1 只读留档，已发布的数据与 gate 不原地改；命令在该包下执行。

### 6.1 命令

```powershell
uv run python -m xihe_agent.evaluation validate
uv run python -m xihe_agent.evaluation run --lane behavior --attempts 5 --output-dir .local/evaluation/<runId>
uv run python -m xihe_agent.evaluation gate --report <a.json> --report <b.json> --baseline <b.json>
```

评测产生 token 费用，只在隔离环境跑，不并入提交门。

### 6.2 契约

- dataset v2 逐行一例：`task_id`、`assertion_class`（invariant / behavior）、`attempts`、`input.messages`、`hard_assertions`、工具白/黑名单；坏行显式失败，不静默跳过。
- report 记本轮事实：runId、dataset hash、provider/model、逐例结果、汇总计数、token 与成本；同数据、同模型、同参数应得同一通过布尔。
- gate 只读 report：`hard_assertion_zero_failure`（invariant 零失败）、`behavior_rate_min`（5 试 4 成，有效样本 <3 判 `infra_insufficient`）、`expected_task_status`；报告超 `P14D` 判 `report_stale`。
- lane 生命周期由 `evaluation/fixtures/lane-setup.mjs` 管：`setup | behavior-setup | status | run | teardown`；teardown 还原实例 profile 并删除评测会话，管理员口令只从 env 读。
- gate 未接 CI，`--baseline` 只接受单份报告；缺 baseline 的阈值判 `baseline_required_for_threshold`。

### 6.3 确定性分层

| 层 | 做法 |
|---|---|
| invariant | 必须全过，不依赖模型措辞 |
| behavior | N 次尝试看分布，不看单次 |
| snapshot | 只比稳定结构，不比全文 |
| live | 真实模型，专项，不进默认验收 |

把 invariant 与 behavior 混成一条二值断言，最常见的结果就是 flaky 门。

## 7. 门与执行者

门清单唯一源是 `mise.toml` 的 `[tasks.*]`；门数、档位与 report-only 名单用 `mise tasks` 现查，不在本册抄写。

| 入口 | 语义 |
|---|---|
| `mise run test` | 串行聚合 ui → agent → cp → runtime:lib → scripts → cli，任一失败即停 |
| `mise run lint` | keep-going 聚合语言、scripts 与 secret 门 |
| `mise run validate` | keep-going 跑全部门，test 不在其中 |
| `mise run validate:full` | validate 加 ci 门、`test:runtime` 与 `test:integration` |

- 测试相关门以执行器输出为准：`check:types` 跑 `vue-tsc`、e2e 类型与 API 类型漂移，不等于 `mise run typecheck`。
- 结构性失败或「什么都没扫到」是 exit 2，不是通过。
- 基线只许缩小；修好的条目必须从基线删除。
- 不得为聚合变绿降低判据；紧急绕过必须显式开关、默认 false、留审计，且只限 hotfix。
- 只有脚本、没有执行入口、owner 与自测的门，按真孤儿处理。

## 8. 常见假绿与排错

| 现象 | 先查 |
|---|---|
| 全绿但零用例 | `-Dtest` 拼错、surefire 零执行 |
| 报告早于 HEAD | 旧树判新树 |
| 只跑了部分用例 | `test.only` 收窄 |
| mock 用例假红 | 先看 `[page-failures]` 与公共桩 |
| 并发跑互删产物 | 共用 `test-results/` |
| CP fork 期缺类 | 并发构建替换 target |
| 偶发失败已转绿 | `retries` 掩盖 |
| Windows 视觉通过 | Linux 基线没跑 |

排错顺序：先看本轮证据（日志、读数、actual/diff），再看门与基线，最后才怀疑产品逻辑。

## 9. 参考

- `mise.toml` — 测试任务与聚合关系。
- `scripts/gates/` — 各门的执行实现。
- `packages/ui/e2e/README.md` — mock 车道、报告与公共桩。
- `packages/agent/evaluation/README.md` — 数据集、gate 与 lane 边界。
