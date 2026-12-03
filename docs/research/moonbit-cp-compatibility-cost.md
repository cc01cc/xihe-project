# MoonBit CP 兼容性与成本结论（task-1768）

> 结论先行：MoonBit 研究切片可以复现 JWT fixture、HTTP ProblemDetails、
> 最小 PostgreSQL/RLS 和 pgvector 探针，但仍为 `NOT ADOPTED`，当前不能作为
> Java CP 的生产等价实现。

## 环境与证据

- A03 HEAD：`a169e373bf46aa4b4f0c7c74ad1e711fdc8467e3`。
- MoonBit：`moon 0.1.20261126`、`moonc v1.0.0-rc1+3c0520448`。

- PostgreSQL：17.10；pgvector：0.8.5；Windows x64。
- 主包测试：32/32 PASS。

- JWT fixture：26 total，24 PASS，2 KNOWN_GAP，0 FAIL。
- HTTP smoke：17 cases + 3 negatives，20/20 PASS。

- Go HTTP parity：12 total，8 PASS，4 KNOWN_DIFF，0 FAIL。
- PG probe：connect、commit、rollback、RLS、768 维向量和 HNSW 索引 PASS。

证据入口：

- `packages/control-plane-moonbit/conformance/results/jwt-fixtures.json`
- `packages/control-plane-moonbit/conformance/results/http-basic.json`
- `packages/control-plane-moonbit/conformance/results/go-http-compat.json`
- `packages/control-plane-moonbit/conformance/results/pg-probe.json`
- `docs/research/moonbit-cp-http-slice.md`
- `docs/research/moonbit-cp-db-boundary.md`

## 兼容矩阵

合约与错误模型：

| 维度 | Java | Go | MoonBit | 判定 |
| --- | --- | --- | --- | --- |
| auth/JWT | 生产基线 | 58 PASS / 3 gap | 24 PASS / 2 gap | 部分复用 |
| HTTP envelope | ProblemDetails | 12/12 HTTP | 20/20 smoke | 形状复用 |
| Go HTTP parity | 非本轮对象 | 对照方 | 8 PASS / 4 diff | 显式差异 |
| 错误模型 | 全局映射 | ProblemDetails | ProblemDetails + ClientError | 部分复用 |

数据面与交付：

| 维度 | Java | Go | MoonBit | 判定 |
| --- | --- | --- | --- | --- |
| 事务/RLS | JDBC + Flyway | 研究实现，未复测 | 最小探针 PASS | 仅探针 |
| pgvector | 生产 schema | 研究实现，未复测 | 768 维探针 PASS | 仅探针 |
| 打包 | JAR + JRE | 单二进制 | 624 KiB / 1.25 MiB | 不可发布 |
| 工具链 | Maven/JDK | Go toolchain | moon + 356 MiB | 成本偏高 |

运行边界：

| 维度 | Java | Go | MoonBit | 判定 |
| --- | --- | --- | --- | --- |
| 可观测性 | 日志/指标/追踪 | 研究切片 | 仅 stdout | 未支持 |
| 并发/超时 | 成熟实现 | 未复测 | 单连接串行 | 未验证 |

## 设计

- 目标是用共享 fixture 验证可观察兼容性，不建设第二控制平面。
- 代码只在 MoonBit 研究包内；PG 探针使用隔离 module 和临时数据库。
- 不修改 Java/Go/UI/OpenAPI，不接入生产认证、生产连接池或安装器。
- 结果统一写 `conformance/results/*.json`，差异必须显式分类。

## 已落地

### Auth

- 当前 HEAD `a169e373b`；主包 32/32 测试 PASS。
- JWT fixture 26 total，24 PASS，2 KNOWN_GAP，0 FAIL。
- HS256、签名、`exp`/`nbf` 边界、`tv`、`sv`、账号状态、UUID subject 与
  `role` claim 忽略行为通过。
- `issuer/audience` 未校验，缺少 `exp` 仍接受；两项保持 `KNOWN_GAP`。
- Bearer 研究门是普通字符串比较，不可用于生产认证。

### HTTP

- HTTP smoke 17 cases + 3 negatives 全 PASS。
- Go HTTP parity 12 total，8 PASS，4 KNOWN_DIFF，0 FAIL。
- health/status/version、Bearer scheme 大小写、ProblemDetails 和 requestId 通过。
- 未生成 route catalog：非 GET 返回 405，未实现 GET 返回 404；Go 对应场景返回 501。
- request ID 字符集保留 Java 口径；Go 会拒绝含空格值。

### 数据面

- PG17.10 + pgvector 0.8.5；探针 `PASS`。
- 纯 MoonBit driver 可编译并连接 PG17.10；事务提交和回滚读数符合预期。
- `FORCE RLS` 在 workspace A/B 隔离，跨 workspace 写入被拒绝。
- 768 维 upsert、HNSW 索引存在和 `<->` 近邻查询 PASS。
- 当前结果：`commit=1`、`rollback=0`、`visible_a=1`、`visible_b=1`、
  `cross_denied=true`、`vectors=2`、`dims=768`、`hnsw_index=1`、`nearest=one`。

## 成本读数

源码与体积：

| 项目 | 读数 |
| --- | --- |
| 包内源码 | 40 files / 159 KiB |
| 主包依赖源码 | 551 files / 2.03 MiB |
| PG 探针依赖源码 | 1,019 files / 5.09 MiB |
| 包内 MoonBit 工具链 | 7,379 files / 356 MiB |
| 用户 `.moon` 总量 | 7,417 files / 356.6 MiB |

构建产物：

| 项目 | 读数 |
| --- | --- |
| HTTP release artifact | 624,128 bytes |
| PG probe release artifact | 1,310,208 bytes |
| PG probe 构建 warning | 99 dependency warnings |

首轮/重复运行耗时：

| 命令 | 首轮 | 重复 |
| --- | --- | --- |
| 主包 `moon check` | 2.066 s | 0.068 s |
| 主包 `moon test` | 3.432 s | 0.127 s |
| JWT conformance | 1.311 s | 0.263 s |
| HTTP smoke | 1.308 s | 1.474 s |
| Go HTTP parity | 0.703 s | 0.752 s |
| PG probe | 2.362 s | 1.732 s |

成本结论：

- 编译与测试在暖态很快，适合固定 fixture 的快速回归。
- 工具链和依赖源码体积远大于业务源码与最终二进制。
- `moon add` 在本机遇到 schannel/TLS early EOF；探针依赖通过本地 workspace 组装。
- 当前没有安装器、服务托管、签名、升级或跨平台打包路径。
- PG 探针需要 Docker 测试容器；HTTP 需要 PowerShell runner 和真实 listener。

## 不支持

- 完整 OpenAPI route set、业务 handler、SSE、WebSocket。
- 结构化日志、metrics、tracing、durable audit。
- BCrypt、canonical atom、issuer/audience、强制 `exp`、密钥轮换。
- 安装器、Windows 服务、签名、升级和跨平台发布。

## UNVERIFIED

- TLS、SCRAM、独立非 superuser 登录。
- 连接池并发、取消、超时、重连和错误分类。
- XH Flyway schema、`document_chunks`、完整 RLS policy、配额。
- 高并发、keep-alive、长连接、大规模 pgvector 和 HNSW recall/性能。
- 与 Java/Go 的同条件性能、稳定性和运维成本对比。

## 决策

- `NOT ADOPTED`：不作为生产 CP 等价实现，不作为第二状态源。
- `NOT WIRED`：不进入 Java、Go、Agent、Runtime、UI、安装器或 workspace gate。
- `RESEARCH REUSABLE`：fixture、runner、ProblemDetails 和 PG 探针模式可复用。
- 若重新评估，先补 TLS/SCRAM、独立账号、连接池并发、真实 schema 和可观测性。

## task-1768 卡面读数

- HEAD：`a169e373bf46aa4b4f0c7c74ad1e711fdc8467e3`。
- 结论：`NOT ADOPTED`，MoonBit 不作为生产 CP 等价实现。
- auth：26 例，24 PASS，2 KNOWN_GAP，0 FAIL。
- HTTP：17 cases + 3 negatives 全 PASS；Go parity 8 PASS + 4 KNOWN_DIFF。

- PG：PG17.10 + pgvector 0.8.5；事务、RLS、768 维近邻与 HNSW 索引 PASS。
- 成本：工具链 356 MiB；源码 159 KiB；artifact 609 KiB / 1.25 MiB。

- 未验证：TLS/SCRAM、独立账号、连接池、并发、Flyway、完整 schema、可观测性。
- 证据：`docs/research/moonbit-cp-compatibility-cost.md`。
