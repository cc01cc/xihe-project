// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
/**
 * PLAN-0659 T1.2：actor 徽标的**真浏览器证据**（mock 车道，无后端）。
 *
 * 覆盖 V2 判据「混主体线程可辨（截图 + DOM 断言）」：
 *  - SSE 事件盖 `participantId` ⇒ 助手消息归因到 Agent Alpha，**身份行**带
 *    `data-actor-principal-id` / `data-actor-kind`（身份断言认 id，不认名字文本）；
 *  - 第二轮把 composer「发送（TO）」栏指向 Agent Beta（task-55 / D-1882③ 之后
 *    **没有「代发身份」入口**，谁作答由 TO 决定）⇒ 服务端把该轮归因到第二个主体，
 *    混主体成立后过程行才挂 actor 徽标（单主体线程不重复刷身份）。
 *
 * 注意：历史消息没有归因（BL-197），所以本 spec 必须走**真实发送 + SSE 事件**，
 * 不能用 `/messages` 历史桩造多主体——那是夹具假装，不是产品行为。
 *
 * 截图落 `XIHE_EVIDENCE_DIR`（见 `helpers/evidence.ts`）。
 */
import { type Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { setupMockParticipants } from "./helpers/session-matrix";
import { captureEvidence } from "../helpers/evidence";
import { closeMonitorDockTab, openMockSession, stubDerivedState } from "./helpers/plan0659";
import { ACTION_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

const SESSION_ID = "test-session";

/** 在 composer「发送（TO）」栏选一个收件人 —— 现行契约里 TO 决定谁作答。 */
async function targetReply(page: Page, name: string): Promise<void> {
    const field = page.getByTestId("to-targets-input");
    await field.fill(name);
    await expect(page.getByTestId("to-targets-menu"), `TO typeahead for "${name}"`).toBeVisible({
        timeout: ACTION_TIMEOUT_MS,
    });
    await field.press("Enter");
    await expect(page.getByTestId("to-targets-chip").first()).toContainText(name);
}

test.describe("PLAN-0659 T1.2 — actor 徽标", () => {
    test.beforeEach(async ({ page }) => {
        // SSE 流盖 participantId=Agent Alpha，并在 token 后补一个 tool_call（过程行证据）。
        await setupMockAuth(page, {
            sse: {
                tokens: ["静态检查已跑完：", "2 个文件中 0 error。"],
                // task-1148：第一轮 alpha、第二轮 beta —— 混主体证据靠「服务端按 TO 归因」，
                // 不再有「代发身份」入口可以把作者改写成某个 agent。
                participantId: ["part-agent-alpha", "part-agent-beta"],
                toolCall: { tool: "read_file", toolCallId: "tc-alpha", arguments: {} },
            },
        });
        await setupMockSessions(page, {
            sessions: [{ id: SESSION_ID, title: "多主体线程" }],
        });
        await setupMockParticipants(page, SESSION_ID);
        await stubDerivedState(page, SESSION_ID);
    });

    test("助手消息归因到 Agent Alpha：身份行 + 工具卡过程行带 actor 徽标；混主体可辨", async ({
        page,
    }) => {
        await openMockSession(page, SESSION_ID);
        await closeMonitorDockTab(page);

        // 第 1 轮：以 Owner One（默认）发言 → SSE 归因给 Agent Alpha 的回复。
        const input = page.getByTestId("chat-input");
        await input.fill("先跑一下静态检查");
        await input.press("Enter");

        // 单主体线程：消息级身份行必须来自**服务端归因**（DOM 断言认 participantId），
        // 但过程行**不挂** actor 徽标 —— 现行契约是「只在混主体线程挂，单主体重复同一身份是噪音」
        // （`MessageList.vue:239-242` `multiActor` + `MessageItem.vue:79` `actorForRows`）。
        // 旧断言在单主体阶段就要徽标，与现行契约相反，故改为「按阶段断言」。
        const identityDot = page
            .locator('[data-testid="message-item"][data-message-role="assistant"]')
            .getByTestId("message-responder-initials")
            .first();
        await expect(identityDot).toHaveAttribute("data-actor-principal-id", "part-agent-alpha");
        await expect(
            page.getByTestId("process-row-actor"),
            "single-principal thread keeps process rows badge-free",
        ).toHaveCount(0);

        // 第 2 轮：把「发送」栏指向 Agent Beta → 服务端归因出现第二个主体。
        await targetReply(page, "Agent Beta");
        await input.fill("Beta 也复核一下这个结论");
        await input.press("Enter");
        await expect(
            page.getByTestId("message-responder").filter({ hasText: "Agent Beta" }),
            "second principal speaks in the same thread",
        ).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        // 混主体成立后：两条 assistant 回复的过程行**都**带 actor 徽标，且各认各的 participantId
        // （不是只在「当前主体」/最后一条上标）。
        const assistantRows = page.locator(
            '[data-testid="message-item"][data-message-role="assistant"]',
        );
        const alphaBadge = assistantRows
            .getByTestId("process-row-actor")
            .filter({ hasText: "Agent Alpha" })
            .first();
        const betaBadge = assistantRows
            .getByTestId("process-row-actor")
            .filter({ hasText: "Agent Beta" })
            .first();
        await expect(alphaBadge, "first principal keeps its badge in a mixed thread").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(alphaBadge).toHaveAttribute("data-actor-kind", "AGENT");
        await expect(alphaBadge).toHaveAttribute("data-actor-principal-id", "part-agent-alpha");
        await expect(betaBadge, "second principal gets its own badge").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(betaBadge).toHaveAttribute("data-actor-principal-id", "part-agent-beta");

        await captureEvidence(page, "t1.2-actor-badge");
    });
});
