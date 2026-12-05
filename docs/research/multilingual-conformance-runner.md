# 多语言 CP conformance runner 研究（task-1792）

> 结论先行：现有 Go `authconformance` 已具备统一 runner 的核心骨架，可直接扩展为
> `run-a03-conformance` 的语义；HTTP、RAG、event 三类夹具格式尚未统一，不能宣称已有
> 一套跨语言 runner。研究期建议「一个 manifest + 分域 executor + 显式 SKIP」，
> 不接生产门，不 dual-write。

## 1. 盘点范围

- 冻结基线：A03 `1d6c0d0eb48458138963d481b5112d85c6454f76`。
- 只读核对：`packages/control-plane-go/`、`packages/control-plane-moonbit/`、
  `spec/` 与 `docs/research/`。
- 工作树含他人 scratchpad 与 UI WIP；本轮未改 `packages/control-plane/**`、
  `packages/agent/**`、`packages/ui/**`、`packages/runtime/**`、`packages/pkg/**`。

## 2. 可复用能力

| 资产 | 已有能力 | 证据等级 |
| --- | --- | --- |
| `packages/control-plane-go/internal/authconformance` | 严格加载 `spec/fixtures/auth-policy/`；拒绝重复键/未知字段/版本漂移；分域执行并输出 fixture SHA-256 | 已落地 |
| `packages/control-plane-go/cmd/xh-go-cp-auth-conformance` | 独立 CLI，支持 `-fixtures` 与 `-out`，按 `fail>0` 非零退出 | 已落地 |
| `packages/control-plane/src/test/.../AuthPolicyFixtureContractTest` | Java 侧消费同一 auth-policy fixture，当前 4 tests / 0 fail | 已落地 |
| `packages/control-plane-go/internal/conformance` | HTTP 用例 manifest + `httptest` 驱动，支持状态码、Content-Type、指定头、JSON 点路径 | 已落地 |
| `packages/control-plane-go/conformance/fixtures/http-basic.json` | 7 条 Go HTTP 用例，含公开/鉴权/Problem/501/404 | 已落地 |
| `packages/control-plane-moonbit/conformance/fixtures/http-basic.json` | 6 条 MoonBit HTTP/Problem/envelope 用例，独立 PowerShell runner | 已落地 |
| `spec/fixtures/rag/rag-seed.json` | RAG canonical IDs、分区 tuple、RLS 与审计正反例 | 已落地 |
| `spec/events/` | 8 个事件、10 个 schema fixture、3 个 dedupe case，Node `verify.mjs` 可通过 | 已落地 |
| `spec/persistence/` | 112 表 manifest、迁移哈希、RLS 目标态，Node verify 与 RAG fixture 绑定 | 已落地 |

### 2.1 Go 实测

```text
go test ./internal/authconformance ./internal/conformance
ok  internal/authconformance (cached)
no test files  internal/conformance

go run ./cmd/xh-go-cp-auth-conformance -out <temporary-result-path>
fixtureCases=60 probes=1 pass=58 knownGap=3 fail=0
```

`conformance/results/auth-policy.json` 冻结了每例结果与 fixture SHA-256；
`verify.mjs` 报告版本 1、JWT 26、BCrypt 12、Atom 22。

`go test ./...` 本轮通过；`internal/httpapi` 与 `internal/buildinfo` 为
`ok (cached)`，`cmd/*` 与 `internal/openapi` 为 `[no test files]`。
`go vet ./...` 本轮 exit 0。

### 2.2 Java 与 Node 实测

```text
mvn -o -q test -Dtest=AuthPolicyFixtureContractTest
Tests run: 4, Failures: 0, Errors: 0, Skipped: 0

node spec/fixtures/auth-policy/verify.mjs
auth-policy fixture check PASS

node spec/events/verify.mjs
event contract check PASS
events=8 fixtures=10 dedupeCases=3 schemaRefs=157
```

Node `verify.mjs` 只做契约形状与引用检查，不执行 Go/Java 语义；
它不是跨语言 runner。Java 的 4 个测试覆盖 JWT、BCrypt、Atom 与 fixture
版本一致性，不等于每一个 case 都单独报告。

### 2.3 MoonBit event-automation 契约切片

在 `packages/control-plane-moonbit` 新增纯内存 outbox 契约模型与独立 runner：

```powershell
./scripts/event-conformance.ps1
```

该 runner 直接读取共享 `spec/events/fixtures/manifest.json`，执行 3 个
`dedupeCases`，并补 4 个纯语义用例：2s 起指数退避、第 8 次失败进入
`dead_letter`、pending 取消后不可 claim、succeeded 终态不可再取消。结果写入
`packages/control-plane-moonbit/conformance/results/event-automation.json`。

2026-12-04 目标 HEAD `cf2f21a5` 读数；生成时工作树非 clean，结果文件记录了
`worktreeDirty=true` 与状态条目数，且不含其他 lane 的源码内容：

| 项目 | 读数 |
| --- | --- |
| 总用例 | 9 |
| PASS | 7 |
| SKIP | 2 |
| FAIL | 0 |
| DB / 端口 | 未使用 |
| 生产 schema 写入 | 否 |

两个 `SKIP` 分别是真实 PostgreSQL outbox runtime 与并发 worker loop；
MoonBit 当前只有纯模型，不能把 `SKIP` 当 `PASS`。本轮没有创建数据库、角色或
监听器，因此无清理对象；搬运的只是共享 fixture 的只读解析。

## 3. 缺口

1. **入口不统一**：Go auth 用 `authconformance`，HTTP 用 `internal/conformance`，
   MoonBit 用 PowerShell `smoke.ps1`，RAG/event 只有 Node `verify.mjs`。
2. **fixture 格式不统一**：auth-policy 是 `manifest.json + 三份向量`；
   HTTP 是 `version + cases`；RAG 是 `rag-seed.json`；event 是
   `AsyncAPI + JSON Schema + fixtures/manifest.json`。没有共同顶层描述。
3. **SKIP 语义缺失**：MoonBit 尚未实现 JWT/RAG/event；当前 smoke 只测 HTTP。
   没有显式 `SKIP` 结果，无法把「MVP 未实现」和「已实现但失败」区分。
4. **状态轴未统一**：`auth-policy` 有 PASS/KNOWN_GAP/FAIL，
   HTTP runner 只有 PASS/FAIL，MoonBit 有 PASS/FAIL/negatives。
   没有统一的 `SKIP` 与 `NOT_IMPLEMENTED`。
5. **RAG fixture 不是可执行 runner**：`seed.sql` 只面向隔离 PostgreSQL；
   Go/MoonBit 没有对应 DB 适配器，Java 当前也只读 fixture 形状。
6. **event 只有 schema 校验**：没有 producer/consumer/retry/dedupe 的运行时
   语义执行；AsyncAPI 不能替代实际 outbox 行为验证。
7. **OpenAPI 生成前置未闭合**：`packages/control-plane-go/config/spec.sha256`
   自 `1c2a06d95` 起固定为
   `002a9c94c0565b5db18127103553bc1f073986fcc88f30bea4fb195917f82ef6`。
   HEAD `spec/protocol/http/openapi.yaml` 的 LF 规范化 SHA-256 是
   `066ad6560632ee489c19f6c4342789528d80ac4fa4d7772d324f2c7a7f44efdd`，
   两者不一致；工作树 raw SHA-256 为
   `4BB4CA89033935A8ADAF1ADD1D5E778A31A707799434335C9FEFC3B1D00E1F09`。
   `internal/openapi/api.gen.go` 不含 scratchpad 路由；
   不能在脏工作树上把 Go codegen 当 green。
   同批 `check:api-types-drift` 返回 `E_STALE_ARTIFACT`：UI 产物戳
   `4bb4ca…` 与 HEAD 契约 `066ad656…` 不一致。
   HEAD 中 UI 产物戳本身是 `066ad656…`，因此该失败来自未提交的
   OpenAPI WIP，不是本 lane 文档；该门在干净 HEAD 上是否通过仍需复验。
   该结果只表示当前工作树“不能判定为无漂移”，不替其他 lane 作根因结论。
8. **研究期实现度**：Go 只实现 system HTTP 与 auth/policy；MoonBit 只实现
   health/status/version；两者都不是 CP 业务实现，不能把 runner 结果扩写成
   生产一致性。

## 4. 建议 runner 形状

```text
spec/conformance/
  manifest.json
  http/          # 共享请求/响应用例
  auth-policy/   # 复用 spec/fixtures/auth-policy/
  rag/           # 复用 spec/fixtures/rag/
  event/         # 复用 spec/events/fixtures/
```

### 4.1 `manifest.json`

```json
{
  "contract": "xh-conformance",
  "version": 1,
  "domains": {
    "http": {"driver": "http", "fixtures": ["http/basic.json"], "requiredForJava": true},
    "auth-policy": {"driver": "auth-policy", "fixtures": ["../fixtures/auth-policy"], "requiredForJava": true},
    "rag": {"driver": "rag", "fixtures": ["../fixtures/rag"], "requiredForJava": false},
    "event": {"driver": "event", "fixtures": ["../events/fixtures"], "requiredForJava": false}
  },
  "implementations": ["java", "go", "moonbit"]
}
```

实际落点建议放在 `spec/conformance/`，不要复制 `spec/fixtures/auth-policy/`
正文；manifest 只做指针与 required 声明。

### 4.2 executor 接口

每个语言实现只实现一个 `Executor`：

| 方法 | 输入 | 输出 |
| --- | --- | --- |
| `Preflight` | manifest、实现名、能力表 | `READY` 或 `UNSUPPORTED` |
| `RunDomain` | domain、fixture 指针 | `[]CaseResult` |

`CaseResult` 固定字段：

```text
id, domain, status, expected, actual, detail, durationMs
```

`status` 封闭为 `PASS`、`FAIL`、`SKIP`、`KNOWN_GAP`、`UNSUPPORTED`。
`UNSUPPORTED` 与 `SKIP` 都必须计数，不得当作 `PASS`；
摘要必须同时打印 `pass/fail/skip/unsupported/knownGap`。

### 4.3 分域执行语义

| Domain | Java | Go | MoonBit | 说明 |
| --- | --- | --- | --- | --- |
| `http` | 真实 CP/研究切片 | `internal/conformance` | 当前 `smoke.ps1` 可适配 | 统一成同一 manifest，不再复制两套 case |
| `auth-policy` | 复用 `AuthPolicyFixtureContractTest` 语义 | 复用 `authconformance` | 未实现可显式 `SKIP` | 保留 per-case 结果与 fixture SHA |
| `rag` | 隔离 PostgreSQL + seed | 未实现 `SKIP` | 未实现 `SKIP` | 需要单独 DB fixture runner；不要混入 HTTP |
| `event` | schema + outbox 语义 | 先 schema，再 runner | 先 schema，再 runner | 当前只校验 schema，不能声明 runtime parity |

### 4.4 运行边界

- 不接生产门、不 dual-write、不改生产 DB/schema。
- 研究期最多 1 条契约 lane + 1 条语言 lane。
- Java 是基线；Go/MoonBit 未实现必须显式 `SKIP` 或 `UNSUPPORTED`。
- runner 输出写到各包 `conformance/results/`，不得进入安装器。
- 每次读数区分「设计」「已落地」「未验证」。

### 4.5 raw 结果入库口径（task-1976）

可复核的机器结果按精确路径入库：

- `packages/control-plane-go/conformance/results/raw/**/*.json`
- `packages/control-plane-moonbit/conformance/results/raw/**/*.json`

下列本机运行产物继续留在本机，不进入 Git：

- `*.log`（构建、启动、探测与兼容性日志）
- `tmp/` 与 `*.tmp`（中间文件与运行时临时目录）
- `*.jsonl`（当前是原始测试流，不是结构化结果清单）

`.gitignore` 为两个 raw 域的 JSON 增加后缀级放行，并只在这两个域忽略
`*.jsonl`；`*.log`、`tmp/`、`*.tmp` 的既有限制不变。若未来父目录被忽略，
必须先为该父目录增加放行，再用 `git check-ignore -v` 验证子文件。
本条目不改变 Go/MoonBit 代码，也不把研究轨接入 MVP 关键路径。

## 5. 最小落地顺序

1. 只新增 `spec/conformance/manifest.json`，指针复用既有 fixture；
   不复制 auth/rag/event 正文。
2. 在 Go `packages/control-plane-go/internal/conformance` 增加
   `Executor` 与 `run-a03-conformance`，先接 `http` + `auth-policy`。
3. Java 侧复用现有 4 个测试，输出 per-case JSON；不改生产测试栈。
4. MoonBit 在 `conformance/results/` 写 `SKIP` 表，先覆盖
   `auth-policy`、`rag`、`event`，再逐步实现只读切片。
5. RAG 与 event 分别做独立 executor；RAG 必须用隔离库，
   event 先做 schema + dedupe，再做 outbox。

## 6. 本轮结论

| 结论 | 状态 |
| --- | --- |
| 复用 Go `authconformance` 作为 runner 骨架 | 已落地 |
| Java auth-policy 基线可跑 | 已落地 |
| Go HTTP 用例 manifest 可跑 | 已落地 |
| MoonBit HTTP smoke | 未验证（本轮未复跑） |
| 统一 manifest 与 SKIP 语义 | 设计 |
| RAG 跨语言 runner | 未验证 |
| event 运行时语义 runner | 未验证 |
| OpenAPI / Go / UI 生成物对齐 | 未验证 |

不得把「auth-policy 58 PASS」当成「多语言 CP 已一致」；
它只覆盖认证/策略输入与裁决，不覆盖 HTTP 业务、RAG 数据面或事件投递。
