# Java、Go、MoonBit 同一 CP 契约实现经验（task-1769）

> 结论先行：Java CP 仍是唯一生产基线与状态 owner；Go 是当前证据最完整的
> 研究实现，但只在固定契约切片上通过；MoonBit 是可以复用的 fixture/探针平台，
> 但仍为 `NOT ADOPTED`。三者都不是同一个“已完成的 CP”，不能把局部 PASS
> 写成生产等价。
>
> 本文只做统一对照与证据索引。Go 细节见
> [go-cp-openapi-codegen.md](go-cp-openapi-codegen.md)、
> [go-cp-http-conformance-slice.md](go-cp-http-conformance-slice.md)；
> MoonBit 细节见
> [moonbit-cp-http-slice.md](moonbit-cp-http-slice.md)、
> [moonbit-cp-db-boundary.md](moonbit-cp-db-boundary.md)、
> [moonbit-cp-compatibility-cost.md](moonbit-cp-compatibility-cost.md)。

## 1. 证据基线与状态定义

- A03 冻结提交：`94dc3649740a131e971e117dcc5c7bb8975632fb`。
- 观察日期：2026-12-04；平台：Windows x64。
- Java：`packages/control-plane/pom.xml`，Java 25、Spring Boot 4.2.0。
- Go：`packages/control-plane-go/go.mod`，Go 1.27.3。
- MoonBit：`moon 0.1.20261126`、`moonc v1.0.0-rc1+3c0520448`、
  `moonrun 0.1.20261126`。
- 数据库探针：PostgreSQL 17.10、pgvector 0.8.5。

当前工作树含其他 lane 的未提交改动；本文只读取已提交源码、卡面和
`conformance/results/*.json`，没有在共享脏树上重新取产品读数。

本文使用三种状态，不能用一种状态替代另一种：

| 状态 | 定义 | 可否写成生产结论 |
| --- | --- | --- |
| 设计 | 契约、接口或方案已写出，但没有执行结果 | 不可以 |
| 已落地 | 有源码、命令和结果文件，且结果与冻结输入对应 | 只可写“该切片已落地” |
| 未验证 | 没有源码、没有执行，或结果未绑定当前 HEAD | 不可以 |

另外区分“PASS”与“生产可用”：

| 结果 | 含义 |
| --- | --- |
| `PASS` | 某个固定 fixture 或隔离探针通过 |
| `KNOWN_GAP` | 已知与 Java 冻结行为相同，但不是完整契约 |
| `KNOWN_DIFF` | 已登记的实现差异，未静默忽略 |
| `SKIP` / `UNSUPPORTED` | 没有实现或没有执行，不计入 PASS |

## 2. 结果文件与可复核读数

### 2.1 Go

| 域 | 结果文件 | 读数 | 证据等级 |
| --- | --- | --- | --- |
| HTTP | `packages/control-plane-go/conformance/results/http-basic.json` | 12 total，12 PASS，0 FAIL | 已落地，固定 HTTP fixture |
| auth-policy | `.../auth-policy.json` | 61 total，58 PASS，3 KNOWN_GAP，0 FAIL | 已落地，JWT/BCrypt/atom fixture |
| event catalog | `.../event-catalog.json` | 25 total，25 PASS，0 FAIL | 已落地，catalog/schema/semantics/dedupe |
| RAG data plane | `.../rag-data-plane.json` | 13 total，13 PASS，0 FAIL | 隔离库探针 |
| trigger outbox | `.../trigger-outbox.json` | 17 total，17 PASS，0 FAIL | 隔离库探针 |
| trigger runtime | `.../trigger-runtime.json` | 23 total，21 PASS，0 FAIL，2 UNSUPPORTED | 隔离库探针 |

Go 的 auth 结果由 60 个 fixture case 加 1 个长密码探针组成。两个 JWT
`KNOWN_GAP` 分别是 issuer/audience 未校验和缺少 `exp` 仍接受；另一个是
BCrypt 73 字节密码与 72 字节哈希的已知截断不对称。这些是冻结基线中的
已知差异，不能改写成安全通过。

Go trigger runtime 的两个 `UNSUPPORTED` 是 `webhook.received` 和
`workspace.file.changed`：前者没有 HTTP ingress、签名、时间窗、nonce 和
receipt/event 同事务；后者没有 durable source event identity。它们被显式
记录为未支持，不是静默丢弃。

### 2.2 MoonBit

| 域 | 结果文件 | 读数 | 证据等级 |
| --- | --- | --- | --- |
| HTTP smoke | `packages/control-plane-moonbit/conformance/results/http-basic.json` | 17 cases + 3 negatives 全 PASS | 真实 listener |
| JWT | `.../jwt-fixtures.json` | 26 total，24 PASS，2 KNOWN_GAP，0 FAIL | 共享 auth fixture |
| Go HTTP compatibility | `.../go-http-compat.json` | 12 total，8 PASS，4 KNOWN_DIFF，0 FAIL | 对 Go manifest 的真实请求 |
| PostgreSQL/RLS/pgvector | `.../pg-probe.json` | connect、commit、rollback、RLS、768 维向量、HNSW 索引 PASS | 隔离数据库探针 |

MoonBit 的 4 个 HTTP `KNOWN_DIFF` 已明确登记：

- 服务标识分别为 `xh-go-cp-research` 与 `xh-moonbit-cp-research`。
- Go 拒绝含空格的 request-id，MoonBit 按 Java 基线保留非空且不超过
  128 字符的值。
- MoonBit 没有生成式 route catalog，未实现的 POST 返回 405，而 Go
  的生成路由返回 501。
- 未实现的 GET 返回 404，而生成路由返回 501。

MoonBit 的 JWT `KNOWN_GAP` 与 Go 相同：issuer/audience 未校验、缺少
`exp` 仍接受。它没有 BCrypt、canonical atom 或完整 JWT 中间件。

### 2.3 结果文件的时间边界

结果 JSON 是已提交证据，但不是所有文件都由 A03 `94dc...` 生成：

- Go auth 结果由 `1c2a06d9` 引入；Go RAG 结果由 `5d40af66` 引入；
  Go trigger runtime 结果由 `00e72ab8` 引入。
- MoonBit JWT 与 PG 结果由 `47f92435`、`c1d8f9c0` 引入；结果载荷自己记录的
  commit 是 `b8a6e792`。
- 因此本文的“已落地”只表示结果文件在冻结提交中仍可复核，不表示
  2026-12-04 的 `94dc...` 已重新跑过所有探针。

## 3. 八个维度的对照

| 维度 | Java | Go | MoonBit | 结论 |
| --- | --- | --- | --- | --- |
| 契约来源 | OpenAPI/Java 类型与业务实现 | 同一 OpenAPI，`oapi-codegen` 生成 | 手写三个 system DTO 与 fixture reader | Go 最接近契约驱动；MoonBit 只覆盖切片 |
| 并发 | 生产 CP 的成熟并发与事务语义 | 真实 worker loop、`FOR UPDATE SKIP LOCKED`、租约和并发 claim | 单连接串行 accept，没有 keep-alive/并发压测 | Go 已落地并发语义；MoonBit 未验证 |
| 错误 | `ProblemDetailsHandler` 与全局错误映射 | `ProblemDetails`、recover、sentinel error、501 占位 | 应用层显式 `problem()`，无框架 middleware | 形状可复用，错误分类和边界仍不等价 |
| 类型/生成 | OpenAPI 是 canonical，Java 是 owner | 449 chi routes 生成；未实现 handler 保留 501 | 无 OpenAPI codegen，手写响应 DTO | Go 的生成链路最完整；MoonBit 差异可解释 |
| 工具链/打包 | Maven/JDK/JAR，生产打包链路 | Go 单二进制；Windows service 入口；SCM 注册未验证 | moon 工具链、原生二进制；无安装器/service | Go 交付形态较成熟；MoonBit 成本高 |
| 可观测性 | 日志、指标、追踪由生产 CP 提供 | JSON `slog`、health/status/version；完整 metrics/tracing 未验证 | stdout、health/status/version；无结构化 observability | 研究实现均不能冒充生产可观测性 |
| Agent 生态 | Agent/Runtime/MCP/SSE 已接入 | 只有 `notify_human`，其余 action fail closed | 无 Agent/Runtime/MCP/SSE | 两者都不能替代 Java CP |
| 测试成本 | Java 契约测试作为基线 | 多个 CLI + 隔离 PG probe；结果分域 | PowerShell runners、固定 fixture、工具链重 | 统一 runner 仍未完成 |

## 4. 并发与事务

### 4.1 Go

Go 的 `internal/triggerruntime` 不是只读模型：

- `Producer.Publish` 在同一事务写事件、订阅和 delivery。
- `Worker.ClaimBatch` 使用 `FOR UPDATE SKIP LOCKED` 领取待处理或过期租约。
- `Worker.ExecuteClaimed` 在 action 前重新检查租约、订阅启用状态和
  automation depth。
- `notify_human` 的副作用与 delivery 结算在同一事务完成。
- `wake_agent`、`start_agent_run`、`start_workspace_job` 因为缺少
  Consumer-owned Agent/Job port，明确以 `action_not_implemented` fail closed。

相关源码：

- `packages/control-plane-go/internal/triggerruntime/runtime.go`
- `packages/control-plane-go/internal/triggerruntime/action.go`
- `packages/control-plane-go/internal/triggerdb/**`

已测的并发面包括连续 worker loop、独占 claim、过期租约回收、取消和重试。
未测的是 Java worker 的等价实现、active-human reauthorization，以及真实
Agent/Job 动作端口。

### 4.2 MoonBit

MoonBit 的 `packages/control-plane-moonbit/app.mbt` 是一连接一请求的
串行 accept 循环，没有 keep-alive 复用，也没有并发压测。`moonbitlang/async`
提供 async HTTP server 不等于本切片已证明高并发、连接池或长连接行为。

MoonBit 的 PG 探针在隔离库中验证了 commit、rollback 和 `FORCE RLS`，
但 RLS 使用同一连接上的 `SET ROLE`；独立非 superuser 登录、连接池并发、
取消、超时、重连和事务错误传播仍是 `UNVERIFIED`。

### 4.3 Java

Java CP 仍是生产基线。本文没有在脏工作树上重新跑 Java 事务与 worker
全量测试，因此不能把 Go/MoonBit 的局部事务读数外推成 Java parity。

## 5. 错误模型

### 5.1 Java

Java 生产实现以 `ProblemDetailsHandler` 和 domain exception 为基线。
错误码、HTTP 状态、requestId 和审计由 Java CP 统一拥有。

### 5.2 Go

Go 的 `packages/control-plane-go/internal/httpapi/problem.go` 统一输出
`application/problem+json`，并保留 `X-Request-ID`。`recoveryMiddleware`
会把 panic 转成 500 ProblemDetails。业务层使用 `fmt.Errorf` 包装和
sentinel error，再在 HTTP 层映射成 ProblemDetails。

这证明“错误 envelope 和基本恢复”可落地；没有证明所有 Java domain error、
权限错误、审批错误和审计语义都已一比一映射。未实现生成路由仍返回 501，
未知路由返回 404，和 MoonBit 的 405/404 差异已登记。

### 5.3 MoonBit

MoonBit 在 `app.mbt` 中显式构造 ProblemDetails，保留 header/body 的
requestId 一致性，并拒绝未授权请求。它没有框架级 problem middleware，
也没有完整业务错误目录。错误模型可以复用于 fixture，但不能替代 Java 的
全局错误语义。

## 6. 类型与生成

### 6.1 Go

`packages/control-plane-go/scripts/generate.ps1` 使用固定版本
`oapi-codegen` 读取 `spec/protocol/http/openapi.yaml`，生成：

- `packages/control-plane-go/internal/openapi/api.gen.go`
- 全量模型和 449 条 chi routes
- 未实现的生成 handler 保留 501

`SessionIsolation` 的命名冲突通过
`packages/control-plane-go/config/session-isolation.overlay.yaml` 中的
Go 专用 `x-go-name` 解决，canonical spec 没有被反向修改。

一个真实缺口是 health/status/version 的 200 响应在 OpenAPI 中没有命名
schema，所以 Go 生成器只能生成路由，响应 DTO 仍是手写件。跨语言共享
响应类型前应先由契约 owner 补命名 schema。

### 6.2 MoonBit

MoonBit 没有 OpenAPI codegen。`app.mbt` 只为 health/status/version
手写 DTO；事件目录和 auth fixture 由独立 reader 读取。它没有生成式
route catalog，因此无法像 Go 一样把“已生成但未实现”的 operation 统一
映射为 501。

这不是简单地“补一个生成器”就能解决：MoonBit 目前也没有业务 handler、
SSE/WebSocket 或完整的 JSON Schema 验证链。

## 7. 工具链与打包

### 7.1 Go

Go 研究切片的当前可复核读数来自
`packages/control-plane-go/README.md`：

- `go build -trimpath -ldflags "-s -w"`：约 13.14 MiB。
- 默认构建：约 18.89 MiB。
- 首次冷构建约 2,307 ms；缓存构建约 680 ms。
- 启动到首次 `/api/v1/health`：三次为 510、526、621 ms，中位数 526 ms。
- 稳定 working set：15.18–15.23 MiB；private memory：50.18–51.32 MiB。

Windows service 入口有源码和 Windows-only 生命周期单测，但实际 SCM
注册、安装服务后的 start/stop、退出码观测仍未验证。单二进制不等于
可安装产品，也不等于已有升级、回滚或 Windows 服务集成。

### 7.2 MoonBit

MoonBit HTTP release artifact 实测 624,128 bytes；PG 探针 release artifact
当前为 1,310,208 bytes。包内 `.toolchain` 实测约 7,379 files、
373,262,648 bytes（约 356 MiB）。早前文档记录的 PG artifact
1,308,672 bytes 与当前构建存在小差异，说明构建产物读数必须绑定具体
构建，不应把旧数字当当前证明。

工具链安装还受 latest 通道和精确版本校验约束；`moon add` 在本机曾遇到
schannel/TLS early EOF，探针依赖通过本地 workspace 组装。当前没有
安装器、Windows 服务、签名、升级或跨平台发布路径。

### 7.3 Java

Java CP 是 JAR/JRE 交付，当前报告没有在同一条件下重新测 jar 体积或
启动内存。卡面历史数字只能作为历史指针，不能作为本轮 Go/Java 对比结论。

## 8. 可观测性

| 能力 | Go | MoonBit |
| --- | --- | --- |
| health/status/version | 已实现，`status` 标记 research/degraded | 已实现，`status` 标记 research/degraded |
| 结构化日志 | `log/slog` JSON | stdout/有限文本 |
| requestId | 生成、透传、ProblemDetails 带出 | 生成、透传、ProblemDetails 带出 |
| RAG durable audit | 隔离探针覆盖 | 未验证 |
| metrics/tracing | 未验证 | 未实现 |
| 生产告警/日志轮转 | 未验证 | 未实现 |

Go 的 RAG 探针包含 durable audit、审计不含正文和跨 workspace 拒绝；
这只能说明该隔离探针面可用，不能说明完整 CP 的可观测性已齐。

## 9. Agent 生态与动作边界

Go 的 `ActionRegistry` 只执行 `notify_human`。`wake_agent`、
`start_agent_run`、`start_workspace_job` 在没有 Consumer-owned Agent/Job
domain port 时返回 `action_not_implemented`，而不是伪造 Run 或 Job。
这是正确的 fail-closed 边界，但也意味着 Go 目前不能承担 Agent 自动化。

MoonBit 主包没有 Agent、Runtime、MCP、SSE 或业务 handler；它也没有
provider/credential/workspace 权限链。两者都不能直接替换 Java CP 的
Agent 生态。

## 10. 测试成本

### 10.1 Go

代表性命令：

```powershell
go test ./...
go vet ./...
go run ./cmd/xh-go-cp-http-conformance -manifest conformance/fixtures/http-basic.json -out conformance/results/http-basic.json
go run ./cmd/xh-go-cp-auth-conformance -fixtures ..\..\spec\fixtures\auth-policy -out conformance/results/auth-policy.json
go run ./cmd/xh-go-cp-event-conformance -fixtures ..\..\spec\events -out conformance/results/event-catalog.json
```

RAG 与 trigger 需要显式隔离 DSN；没有 DSN 时必须写 SKIP，不能把历史
结果当本轮通过。

### 10.2 MoonBit

代表性命令：

```powershell
cd packages/control-plane-moonbit
./scripts/build.ps1
./scripts/smoke.ps1 -SkipBuild
./scripts/jwt-conformance.ps1
./scripts/go-http-compat.ps1 -SkipBuild
./scripts/pg-probe.ps1
```

MoonBit 的暖态构建与测试很快，但工具链和依赖源码体积大；每个 runner
都有自己的 PowerShell 入口和结果格式。当前仍是“分语言 runner”，没有
一套统一 manifest/executor 的跨语言 conformance。

### 10.3 矩阵漂移已修正（2026-12-04）

旧版矩阵把 MoonBit 记为"无 JWT/atom/RAG/PG"，并把 Go RAG 记为 SKIP，
与逐域结果文件矛盾。该文件已刷新到 version 2，逐域引用结果 JSON 并标注
`PASS`、`PARTIAL`、`SKIP`，不再用单一状态概括整条实现。

刷新后的读数：Go 的 http `12/12`、auth-policy `58 PASS / 3 KNOWN_GAP`、
event `25/25`、RAG `19/19`（PostgreSQL 17.10 + pgvector 0.8.5，一次性库）、
trigger-outbox `17/17`、trigger-runtime `21 PASS / 2 UNSUPPORTED`。
MoonBit 的 http `17/17`、JWT `24 PASS / 2 KNOWN_GAP`、event `7 PASS / 2 SKIP`、
persistence/pgvector 为探针级 `PARTIAL`。

RAG 的 `19` 是 `rag-data-plane.json` 的逐 case 数；旧文件是 13，差值为新增的
upsert、embedding profile 分区、stats、跨 workspace delete、run-bound lease
与 hash-only lease 六个 case。
矩阵仍是研究投影，不能替代逐域结果文件，也不能作为 Java CP 等价证据。

## 11. 成本边界与建议

### Go：继续研究，暂不生产

优势：

- 同一 OpenAPI 生成类型和路由，生成链路最完整。
- HTTP、auth、event、RAG、trigger 五个域都有独立结果文件。
- 单二进制、启动和资源读数可复核。
- 失败路径大多有显式 501/UNSUPPORTED/KNOWN_GAP，不是静默成功。

未满足的生产条件：

- 生产 JWT/权限中间件，而不是静态 research bearer。
- Java worker/action 完整 parity 与 active-human reauthorization。
- 真实 Agent/Job domain action port，而不是 `action_not_implemented`。
- webhook/file ingress 的签名、幂等、持久事件身份。
- 完整可观测性、安装器、Windows SCM 注册、升级/回滚。
- 与 Java 同条件性能、稳定性和运维对比。

### MoonBit：保留研究价值，`NOT ADOPTED`

可复用：

- 共享 JWT fixture 的加载与拒绝原因比对。
- HTTP ProblemDetails、requestId 和跨实现差异登记。
- PostgreSQL/RLS/pgvector 最小探针与临时库清理模式。

不满足的生产条件：

- OpenAPI codegen 与完整 route catalog。
- 业务 handler、SSE/WebSocket、连接池并发和 keep-alive。
- TLS/SCRAM、独立账号、连接池、取消/超时/重连。
- BCrypt、canonical atom、完整 JWT 中间件。
- 结构化日志、metrics、tracing、安装器和服务托管。

### Java：唯一生产基线

本轮没有任何证据支持把 Java CP 替换为 Go 或 MoonBit。正确的使用方式是：

1. 以 Java 契约和生产行为为 owner。
2. Go 继续做固定切片的 conformance 和性能研究。
3. MoonBit 继续做 fixture、ProblemDetails、JWT 和 PG 边界探针。
4. 只有统一 runner、完整 action port 和同条件验收完成后，才讨论生产候选。

## 12. 复现与证据边界

- 本文没有修改 `spec/`、`packages/`、`cards/`、测试或根仓。
- 本文没有重新启动 Java、Go 或 MoonBit 服务；结果数字来自已提交结果文件
  和语言 README/研究文档。
- 结果文件落盘时间不同，不能把不同 commit 的读数拼成一个“同一时刻全绿”。
- 任何新的结论必须重新绑定同一个 HEAD、同一组 fixture、同一数据库和
  同一构建命令。
