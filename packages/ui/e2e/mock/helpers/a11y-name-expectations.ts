/**
 * task-762 基线差分台账（EXPECTED_BASELINE_DELTAS）。
 *
 * <p>由 `a11y-name-snapshot.spec.ts` 拆分而来。
 */
import type { ExpectedFaceDeltas } from "./a11y-name-fixtures";

export const EXPECTED_BASELINE_DELTAS: Record<string, ExpectedFaceDeltas> = {
    // 空台账 = 基线**就是**当前真值。
    //
    // 2026-12-14 用 `XIHE_A11Y_SNAPSHOT_UPDATE=1` 重生成 8 面基线（含此前缺的
    // ②聊天 / composer、③TO 指派、⑥审批浮层），台账里的 106 条「待生效改名」全部折进基线，
    // 因此这里清零。后续若要改可访问名：先让本 spec 红（列出漂移），把改名审完再决定是
    // 更新基线还是补一条 delta —— 不要用 delta 台账长期承载未落地的改名（那就成了第二真源）。
};
