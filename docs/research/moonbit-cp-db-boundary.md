# MoonBit CP PostgreSQL/RLS/pgvector 边界

## 结论

- 最小运行探针 PASS：PG17.10、pgvector 0.8.5、768 维近邻查询。
- 探针使用纯 MoonBit `moonbit-community/postgres@0.1.4`，没有 C ABI/FFI。
- 主包仍不持有 DSN，也没有数据库运行时依赖；探针是隔离的 research module。

- 生产采用仍为 `NOT ADOPTED`，`task-1766` 不因本探针自动 delivered。
- TLS、SCRAM、独立非 superuser 登录、连接池并发、XH Flyway schema 仍未验证。
- 跨语言矩阵与完整成本结论见
  [moonbit-cp-compatibility-cost.md](moonbit-cp-compatibility-cost.md)。

## 冻结环境

- A03 HEAD：`a169e373bf46aa4b4f0c7c74ad1e711fdc8467e3`。
- 工具链：`moon 0.1.20261126 (ccd306a 2026-11-26)`、
  `moonc v1.0.0-rc1+3c0520448`、`moonrun 0.1.20261126 (ccd306a 2026-11-26)`。
- PostgreSQL：`17.10 (Debian 17.10-1.pgdg12+1)`，x86_64。
- pgvector：`0.8.5`。
- 验证日期：2026-12-04。

## 探针路径

- 源码：`probes/pg-probe/cmd/main/main.mbt`。
- module：`probes/pg-probe/moon.mod`，依赖
  `moonbit-community/postgres@0.1.4` 与 `moonbitlang/async@0.22.11`。
- SQL fixture：`conformance/fixtures/pg-probe.sql`。

- runner：`scripts/pg-probe.ps1`。
- 结果：`conformance/results/pg-probe.json`。
- `moon build --release --target native cmd/main` PASS；artifact
  `probes/pg-probe/_build/native/release/build/cmd/main/main.exe`，1,308,672 bytes。
- 构建报告 99 个依赖弃用 warning、0 error；没有新增 C 编译或链接步骤。

## 实测读数

runner 在既有测试容器的唯一临时数据库中执行，完成后按前缀删除：

```text
PG_PROBE_OK commit=1 rollback=0 visible_a=1 visible_b=1 cross_denied=true \
vectors=2 dims=768 hnsw_index=1 nearest=one
```

- `connect=true`：真实 TCP 连接到 PostgreSQL。
- `txCommit=1`：显式事务提交后的行存在。
- `txRollback=0`：回滚后的行不存在。

- `visible_a=1`、`visible_b=1`：`FORCE RLS` 按 `app.workspace_id` 分别只看到 1 行。
- `crossWorkspaceDenied=true`：workspace A context 写入 workspace B 被 policy 拒绝。
- `vectorRows=2`：768 维 upsert 后两行。

- `vectorDims=768`：`vector_dims` 读数。
- `hnswIndex=1`：`probe_embedding_l2` HNSW 索引存在。
- `nearest=one`：pgvector `<->` 近邻查询返回预期行；未断言执行计划一定走 HNSW。

## 明确边界

- RLS 使用同一连接上的 `SET ROLE cp_probe_app`，不是独立登录会话。
- 本地容器使用 plaintext/trust 连接，未验证 TLS 或 SCRAM-SHA-256。
- 未验证连接池并发、取消、超时、重连和错误分类。

- 未重放 XH Flyway schema，未验证 `document_chunks`、RLS policy 全集、配额或 audit。
- 探针依赖只在隔离 module 中；主 `moon.mod` 未增加 PostgreSQL 依赖。
- 没有引入 libpq、C ABI 或 FFI，因此不存在需要登记的 DLL 分发路径。

## 复现

```powershell
cd A03-xihe/packages/control-plane-moonbit
./scripts/pg-probe.ps1
```

默认使用 `xihe-stack-8-postgres-1`，可用 `-Container` 指定其他 PG17 + pgvector
容器。runner 会拒绝非 `moon_probe_1766_` 前缀的数据库名，并在 `finally` 中删除
临时库。

## 采用条件

若要把 MoonBit 作为生产 CP 候选，至少还需：

1. 独立非 superuser 登录与 TLS/SCRAM 验证。
2. 连接池并发、取消、超时、重连和事务失败传播。
3. 真实 Flyway schema、RLS policy、配额、audit 与异常路径。
4. 维护成本、二进制大小、依赖供应链和跨语言 conformance 的正式评估。
