# runtime fixtures

## job-handle-conformance.json

跨 job 后端共用的一致性用例集，由 `job_engine_route_tests_b.rs::conformance_fixture()` 读取。

- 关系：与用例集原件逐字节相同（LF 换行，2762 B）。
- sha256：`1c7c9d6f00e37191ab1b9d264bc51e0a103f1a7152f6504fdb13c97f5d4d3eba`
- 为什么放仓内：`conformance_fixture()` 只从 `CARGO_MANIFEST_DIR` 与本目录查找，
  单独 clone 或 `git archive` 出来的树找不到仓外原件。放一份副本，这条一致性面在任何检出上都能跑。
- 解析顺序：`XIHE_JOB_CONFORMANCE_FIXTURE` → 本目录 → 都没有则 panic（fail-closed）。
- 适配器选择：`XIHE_JOB_CONFORMANCE_BACKEND`，缺省 `windows-host`。
- 更新方式：上游用例集改动后重新逐字节复制本文件，并在同一次改动里更新这里的 sha256。
