# runtime fixtures

## job-handle-conformance.json

- 出处：`one/plans/archive/PLAN-0390-XH-execution-job-backends/fixture/job-handle-conformance.json`
- 关系：逐字节副本（LF、2762 B），两份 sha256 相同
- sha256：`1c7c9d6f00e37191ab1b9d264bc51e0a103f1a7152f6504fdb13c97f5d4d3eba`
- 为什么放仓内：`job_engine_route_tests_b.rs::conformance_fixture()` 原先只从
  `CARGO_MANIFEST_DIR` 向上找 `plans/archive/…`，而那个路径只存在于 one 仓；
  A03 单独 clone 或 `git archive` 出来的树永远找不到它（task-1337）。
- 解析顺序（`conformance_fixture()`）：`XIHE_JOB_CONFORMANCE_FIXTURE` →
  本目录 → 向上找 `plans/archive/…` → 都没有则 panic（fail-closed 不变）。
- 更新方式：上游改动后重新逐字节复制本文件，并同批更新这里的 sha256。
