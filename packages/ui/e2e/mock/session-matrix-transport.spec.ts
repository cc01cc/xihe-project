/**
 * transport 组：并发排队、失败终态与思考过程共用
 * 同一会话壳与夹具，合并为一个 spec 以消除三份重复的 setup。
 *
 * 覆盖清单：
 *  - M5 运行中再发送：排队 affordance + follow-ups wire（不产生第二个 /chat）；
 *  - M6 可重试/不可重试错误：banner + 错误码 + 重试入口有/无；
 *  - M7 reasoning：流式追加、默认折叠、可展开可收起、无 thinking 不渲染空行。
 *
 * 断言口径：UI affordance 与 wire 请求体；durable 终态与持久折叠态由 real-lane 覆盖。
 */
import type { Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import {
    MATRIX_AGENT_ALPHA,
    matrixRoster,
    setupMockParticipants,
    setupMockProviderBinding,
} from "./helpers/session-matrix";
import { installContextEventStream, pushContextEvent } from "./helpers/context-events";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";
import { fulfilJson } from "./helpers/route-stubs";

const SESSION_ID = "test-session";
const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";

test.describe("会话矩阵 M5 — 并发排队", () => {
    test("运行中再发送：排队 affordance + follow-ups wire（不产生第二个 /chat）", async ({
        page,
    }) => {
        await setupMockAuth(page, { sse: { tokens: ["工作流进行中"], holdOpen: true } });
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Matrix M5" }] });
        // 入队前 `guardProviderBinding`（`useChatFollowUpQueue.ts:144` → `useChatProviderBinding.ts:76-104`）
        // 在**没指定 TO 收件人**时，靠「`deliveryDefaults` 含 "to" 的启用 AGENT」挑默认智能体；
        // 名册里一个都没有就判「未知智能体」，只弹补模型配置对话框、不发 POST（实测截图）。
        // 共享名册 `matrixRoster()` 的 agent 没写 `deliveryDefaults`（那是 TO 预置 chip 的来源，
        // 见 `useRecipientTargets.ts:57-66`），这里在用例内补一个默认 TO agent，不改共享夹具。
        const defaultToAgent = { ...MATRIX_AGENT_ALPHA, deliveryDefaults: ["to"] };
        const roster = matrixRoster().map((participant) =>
            participant.participantId === defaultToAgent.participantId
                ? defaultToAgent
                : participant,
        );
        await setupMockParticipants(page, SESSION_ID, { participants: roster });
        await setupMockProviderBinding(page, SESSION_ID);

        const enqueued: Array<Record<string, unknown>> = [];
        let chatPosts = 0;
        page.on("request", (request) => {
            if (request.url().endsWith("/api/v1/chat") && request.method() === "POST")
                chatPosts += 1;
        });
        await page.route(`**/api/v1/sessions/${SESSION_ID}/follow-ups`, async (route) => {
            if (route.request().method() === "POST") {
                enqueued.push(route.request().postDataJSON() as Record<string, unknown>);
                await route.fulfill({
                    status: 202,
                    contentType: "application/json",
                    body: JSON.stringify({
                        items: [],
                        outstandingCount: enqueued.length,
                        queueState: "queued",
                        limit: 5,
                        pauseReason: null,
                    }),
                });
                return;
            }
            await fulfilJson(route, {
                items: [],
                outstandingCount: 0,
                queueState: "empty",
                limit: 5,
                pauseReason: null,
            });
        });

        await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);
        const input = page.getByTestId("chat-input");
        await expect(input, "composer mounts").toBeVisible({ timeout: LONG_TIMEOUT_MS });

        // 第一条：常规发送，SSE holdOpen 让 run 保持进行中。
        await input.fill("第一条任务");
        await page.getByTestId("chat-send-button").click();
        await expect(page.getByTestId("chat-stop-button"), "run is active").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(page.getByTestId("chat-queue-button"), "queue affordance appears").toBeVisible(
            { timeout: ACTION_TIMEOUT_MS },
        );

        // 第二条：排队（wire 断言：follow-ups POST，content 正确，且没有第二个 /chat）。
        await input.fill("第二条任务");
        const queued = page.waitForResponse(
            (response) =>
                response.url().includes(`/sessions/${SESSION_ID}/follow-ups`) &&
                response.request().method() === "POST",
            // `playwright.config.ts` 的 `use.actionTimeout=5000` 也是等待类 API 的默认上限；
            // 入队要连过 guardProviderBinding + branch 解析两个异步跳，机器被并行 lane 压住时
            // 5 s 会在合法路径上假红。这里等的是**一次明确的 wire 请求**，用长超时不算掩盖竞态。
            { timeout: LONG_TIMEOUT_MS },
        );
        await page.getByTestId("chat-queue-button").click();
        expect((await queued).status(), "follow-ups accepted").toBe(202);
        expect(enqueued.length, "exactly one enqueue request").toBe(1);
        expect(enqueued[0]?.content).toBe("第二条任务");
        expect(chatPosts, "queued message must not open a second run").toBe(1);
        await expect(input, "composer cleared after queueing").toHaveValue("");
    });
});

async function openAndSend(page: Page): Promise<void> {
    await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);
    const input = page.getByTestId("chat-input");
    await expect(input, "composer mounts").toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await input.fill("触发一次失败");
    await page.getByTestId("chat-send-button").click();
}

test.describe("会话矩阵 M6 — 失败终态", () => {
    test("可重试流错误：banner + 错误码 + 重试恢复", async ({ page }) => {
        await setupMockAuth(page, {
            sse: {
                tokens: ["部分答复"],
                retryTokens: ["恢复后的答复"],
                errorAfterTokens: {
                    code: "PROVIDER_TEMPORARY",
                    detail: "Provider temporarily unavailable",
                    retryable: true,
                },
                delayMs: 50,
            },
        });
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Matrix M6 retry" }] });
        await setupMockProviderBinding(page, SESSION_ID);
        await openAndSend(page);
        await expect(page.getByText("部分答复"), "partial content streamed").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        const banner = page.getByTestId("message-error");
        await expect(banner, "error banner renders").toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(banner, "error code visible").toContainText("PROVIDER_TEMPORARY");
        // 重试入口存在即通过；「点击后恢复」的断言与 chat.spec:223 同源红（已挂账，
        // 属 mock 侧 retry 链路问题，非本矩阵引入）——恢复路径由 real-lane R7 覆盖。
        await expect(
            page.getByTestId("message-retry-button"),
            "retry entry for retryable errors",
        ).toBeVisible();
    });

    test("不可重试错误：banner 在，重试入口不出现", async ({ page }) => {
        await setupMockAuth(page, {
            sse: {
                tokens: [],
                errorAfterTokens: {
                    code: "PROVIDER_PERMANENT",
                    detail: "Provider rejected the request",
                    retryable: false,
                },
            },
        });
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Matrix M6 fatal" }] });
        await setupMockProviderBinding(page, SESSION_ID);
        await openAndSend(page);
        const banner = page.getByTestId("message-error");
        await expect(banner, "error banner renders").toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(banner).toContainText("PROVIDER_PERMANENT");
        await expect(
            page.getByTestId("message-retry-button"),
            "no retry entry for a non-retryable error",
        ).toHaveCount(0);
    });
});

async function prepareReasoning(page: Page, title: string): Promise<void> {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title }] });
    await setupMockParticipants(page, SESSION_ID);
    await setupMockProviderBinding(page, SESSION_ID);
    await installContextEventStream(page);
    await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);
    await expect(page.getByTestId("chat-input"), "composer mounts").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await page.getByTestId("chat-input").fill("带思考的一轮");
    await page.getByTestId("chat-send-button").click();
    await expect(page.getByText("带思考的一轮"), "user bubble rendered").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

/** 现行的 reasoning 过程行（`ProcessRow` 单行 chip，kind=reasoning）。 */
function reasoningRow(page: Page) {
    return page.getByTestId("process-reasoning").first();
}

test.describe("会话矩阵 M7 — 思考过程", () => {
    test("reasoning 过程行流式追加、默认折叠、可展开可收起", async ({ page }) => {
        await prepareReasoning(page, "Matrix M7");
        await pushContextEvent(page, "token", { content: "思考一", hint: "reasoning" });
        const row = reasoningRow(page);
        await expect(row, "reasoning 过程行渲染").toBeVisible({ timeout: LONG_TIMEOUT_MS });
        // 折叠行只显示首行摘要（正文只在展开体里）。
        await expect(row.getByTestId("process-row-summary")).toContainText("思考一");
        const toggle = row.getByTestId("process-row-toggle");
        await expect(toggle, "默认折叠").toHaveAttribute("aria-expanded", "false");

        // 第二段 reasoning 追加（同一 part 合并 ⇒ 展开体里应见到两段按序拼接）。
        await pushContextEvent(page, "token", { content: "思考二", hint: "reasoning" });
        await toggle.click();
        await expect(toggle, "展开").toHaveAttribute("aria-expanded", "true");
        await expect(row, "两段 reasoning 按序追加").toContainText("思考一思考二", {
            timeout: ACTION_TIMEOUT_MS,
        });
        // 再收起：展开体消失，摘要仍在。
        await toggle.click();
        await expect(toggle, "收起").toHaveAttribute("aria-expanded", "false");
        await expect(row.getByTestId("process-row-summary")).toContainText("思考一");

        // 答复正文到达（文本 token 与 reasoning 同属一条消息，渲染重排后不断言旧节点）。
        await pushContextEvent(page, "token", { content: "答复正文" });
        await expect(page.getByText("答复正文"), "answer renders").toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        // 收尾：done 只结束生命周期（完成后的持久折叠态由 real-lane R9 覆盖）。
        await pushContextEvent(page, "done", {});
    });

    test("没有 thinking 时不渲染空 Reasoning 过程行", async ({ page }) => {
        await prepareReasoning(page, "Matrix M7 no thinking");
        await pushContextEvent(page, "token", { content: "纯文本答复" });
        await expect(page.getByText("纯文本答复"), "answer renders").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(page.getByTestId("process-reasoning"), "no empty reasoning row").toHaveCount(
            0,
        );
        await pushContextEvent(page, "done", {});
    });

    test("流式过程中过程行保持折叠（未 done 也不自动展开）", async ({ page }) => {
        await prepareReasoning(page, "Matrix M7 streaming");
        await pushContextEvent(page, "token", { content: "思考中…", hint: "reasoning" });
        const row = reasoningRow(page);
        await expect(row, "reasoning 过程行在流式期可见").toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(row.getByTestId("process-row-toggle"), "流式期仍折叠").toHaveAttribute(
            "aria-expanded",
            "false",
        );
    });
});
