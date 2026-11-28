import { describe, expect, it } from "vitest";
import { formatRunDuration, runShortCode } from "../runView";
import { SHORT_ID_LENGTH, shortId } from "../../../../lib/shortId";

/**
 * PLAN-0659 T1.1：run 头的纯展示派生。
 * `runShortCode` 只是展示用短码 —— 这里钉的是"与全站短标识同一口径、稳定、空值安全"，
 * 不把它当身份（身份用 `data-run-id` 全文，见 MessageList/RunGroupHeader）。
 * task-1533 收敛：原先这里钉的是"去横线取 6 位"，是仓里第三套截断口径；现在必须等于
 * `shortId()` 的输出，否则同一个 runId 在 run 头、页签、复制三处又长得不一样。
 */
describe("runView", () => {
    it("runShortCode follows the shared shortId convention and is empty-safe", () => {
        const runId = "3f2a9c11-aaaa-bbbb-cccc-dddddddddddd";
        expect(runShortCode(runId)).toBe(shortId(runId));
        expect(runShortCode(runId)).toHaveLength(SHORT_ID_LENGTH);
        expect(runShortCode("")).toBe("");
        expect(runShortCode(null)).toBe("");
        expect(runShortCode(undefined)).toBe("");
    });

    it("formatRunDuration covers sub-second, seconds and minutes", () => {
        expect(formatRunDuration("2026-11-04T10:00:00.000Z", "2026-11-04T10:00:00.420Z")).toBe(
            "0.4s",
        );
        expect(formatRunDuration("2026-11-04T10:00:00.000Z", "2026-11-04T10:00:12.000Z")).toBe(
            "12s",
        );
        expect(formatRunDuration("2026-11-04T10:00:00.000Z", "2026-11-04T10:01:12.000Z")).toBe(
            "1m12s",
        );
    });

    it("formatRunDuration returns empty when the run has not terminated yet", () => {
        expect(formatRunDuration("2026-11-04T10:00:00.000Z", null)).toBe("");
        expect(formatRunDuration(null, "2026-11-04T10:00:01.000Z")).toBe("");
        expect(formatRunDuration("2026-11-04T10:00:00.000Z", "2026-11-04T09:59:59.000Z")).toBe("");
        expect(formatRunDuration("not-a-date", "2026-11-04T10:00:01.000Z")).toBe("");
    });
});
