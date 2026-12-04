# Go CP HTTP conformance slice（task-1760 续）

> 研究轨，不阻塞 MVP；Java 仍是唯一主线。本文只记录 Go 研究切片可复核的读数，
> 不代表生产 CP 已实现，也不改 OpenAPI、Java CP 或生产 DB。

代码位置：`A03-xihe/packages/control-plane-go/`。

## 本轮做了什么

- `internal/conformance` 加载器加严格校验：重复 JSON 键、尾随 JSON、未知字段、
  重复用例名、非 `/` 开头路径、未知方法、越界状态码均在任何请求前拒绝。
- HTTP fixture 从 7 例扩到 12 例，新增：错误 Bearer、大小写 Bearer、405、
  非法 request-id 替换、公开 health 忽略畸形 Authorization。
- 新增 `RunResult` 与 `cmd/xh-go-cp-http-conformance`，逐例输出 PASS/FAIL，
  不再只返回第一个失败。
- 新增 `conformance/results/moonbit-skip-matrix.json`，把 Go/MoonBit 分域状态
  以显式 SKIP 记录，避免把未实现误记为 PASS。

## 可复核读数

```text
go test ./... -count=1
ok internal/authconformance
ok internal/buildinfo
ok internal/conformance
ok internal/eventconformance
ok internal/httpapi
ok internal/ragprobe
cmd/*: no test files

go vet ./...
exit 0

gofmt -l .
clean

go run ./cmd/xh-go-cp-http-conformance -manifest conformance/fixtures/http-basic.json -out conformance/results/http-basic.json
http conformance: total=12 pass=12 fail=0

go run ./cmd/xh-go-cp-auth-conformance -fixtures ../../spec/fixtures/auth-policy
fixtureCases=60 probes=1 pass=58 knownGap=3 fail=0

go run ./cmd/xh-go-cp-event-conformance -fixtures ../../spec/events
total=25 pass=25 knownGap=0 skip=0 fail=0

go test ./internal/eventconformance -run 'TestAutomationOutbox' -v
6/6 PASS（共享 dedupe 夹具 / 成功幂等 / 8 次退避后 dead-letter / 取消 / 终态不可重开）
```

RAG 本轮未跑：`XH_GO_CP_RAG_TEST_DSN` 不存在；已有结果文件是历史读数，
不能当本轮复跑证据。当前 Go/MoonBit 分域状态见
`conformance/results/moonbit-skip-matrix.json`。

新增 `internal/eventconformance/automation.go` 是 `spec/events §9` 的纯内存参考模型，
没有数据库、worker、clock 或 goroutine；测试只冻结契约语义，不接生产队列。
它仍不是 producer/consumer/retry 的运行时验证。

## 与 Java 契约的差异

- Go system 面的响应 DTO 是手写件；OpenAPI 的 health/status/version 200 响应
  没有命名 schema，无法生成跨语言共享类型。
- Go 静态 Bearer 只是本地研究门，不是 CP JWT 校验；auth-policy 的 58 PASS
  是夹具级语义，不是 HTTP 中间件 parity。
- HTTP fixture 是 Go 研究面自己的负向契约；Java CP 的真实路由不存在 1:1 的
  501 占位，不能把 12/12 当成 Java/Go HTTP parity。

## 明确未验证

- Go RAG 探针本轮未复跑（无隔离 DSN）。
- 真实 OpenAPI 生成物与当前 HEAD 的漂移门未在本轮复跑。
- 没有 producer/consumer/retry 的 event 运行时验证；event 读数是 schema、dedupe
  夹具级，加上纯内存 outbox 语义测试。
- MoonBit BCrypt 未覆盖；atom decisions 21 个非 canonical 语义用例已覆盖，canonical 仍未覆盖。其 HTTP 结果中
  `auth-lowercase-bearer` 是显式 SKIP，不是 PASS。

## 旧结论纠正

`docs/research/multilingual-conformance-runner.md` 写“MoonBit 尚未实现
JWT/RAG/event”，这对 RAG/event 仍成立，但对 JWT 已过期：MoonBit 的
`conformance/results/jwt-fixtures.json` 本轮为 26/26 PASS。该文其余缺口结论
（统一 manifest、SKIP 轴、RAG/event 运行时）仍有效。

## 2026-12-04 复跑补充

本节覆盖上面“RAG 本轮未跑”和“JWT 26/26 PASS”两条旧口径。

- Go RAG：用一次性 `pgvector/pgvector:pg17` 容器取 DSN，探针自建自删随机库，
  `19 PASS / 0 SKIP / 0 FAIL`；PostgreSQL `17.10`、pgvector `0.8.5`、
  `productionSchemaWritten=false`。结果在
  `conformance/results/rag-data-plane.json`。
- Go event：`go run ./cmd/xh-go-cp-event-conformance` 为
  `total=25 pass=25 knownGap=0 skip=0 fail=0`。
- Go 全量：`go test ./...` 与 `go vet ./...` 均 exit 0。
- MoonBit：`moon check --deny-warn` exit 0；`moon test` 为 `37/37`；
  JWT 夹具是 `24 PASS + 2 KNOWN_GAP + 0 FAIL`，不是 26 PASS。
- MoonBit event 已有内存实现：`7 PASS + 2 SKIP`，SKIP 是 Postgres runtime
  与并发 worker；persistence/pgvector 只有探针级结果，不算完整 RAG。
- `conformance/results/moonbit-skip-matrix.json` 已刷新为 version 2，
  按域记录 `PASS`、`PARTIAL`、`SKIP` 并引用逐域结果文件。

Java 仍是唯一主线；上述读数只证明研究切片可复现，不构成生产等价或替代结论。
