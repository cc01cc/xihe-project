# P2 measurement archive (task-2166)

这些文件从 `e2e/real/` 移入本目录，保留可追溯的原始测量/观测夹具。

来源与替代：

- `bl382-session-scale.spec.ts`：PLAN-0682 会话规模采样。证据/读数留档，不是产品契约门。
- `loop-observation.spec.ts`：PLAN-0493 原始 tool-call 序列观测。研究采样，不是用户路径门。
- `run-budget-calibration.spec.ts`：PLAN-0492 token 校准采样。基准生成，不是每轮 host 门。

归档文件以 `.spec.ts.txt` 保存（原文件名为去掉 `.txt` 的路径），因此
Playwright 不扫描、e2e TypeScript 门也不编译；恢复时去掉 `.txt` 后缀并放回
`e2e/real/`。

保留边界：真正的行为断言由既有 UI/CP 套件持有；这里不新增或改写断言。
