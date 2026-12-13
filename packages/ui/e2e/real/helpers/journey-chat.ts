/**
 * journey 夹具的会话发送、Run 终态与会话就绪步骤。
 *
 * <p>由 `journey.ts` 拆分而来。
 */
import { expect, type APIRequestContext, type Locator, type Page } from "@playwright/test";
import { classifySendAttempt, isSendBudgetExhausted } from "../../../src/lib/sendEvidence";
import { CP_URL } from "./journey-core";
import { realLaneConnectionConfig, ensureRealChatBinding } from "./journey-binding";

export async function ensureChatBinding(page: Page, sessionId: string): Promise<void> {
    // Real lane — no fake LLM fixture exists, so build the equivalent
    // real connection from the runner-provided identity (node-side only).
    const realLane = realLaneConnectionConfig();
    if (realLane) {
        await ensureRealChatBinding(page, sessionId, realLane);
        return;
    }
    // Bound sessions dispatch through the connection, so the
    // fixture connection must point at a reachable OpenAI-compatible endpoint.
    // The host runner serves one for every mode (fake-llm fixture).
    const fakeLlmPort = process.env.XIHE_FAKE_LLM_PORT;
    const baseUrl = fakeLlmPort
        ? `http://127.0.0.1:${fakeLlmPort}/openai/v1`
        : "https://provider.invalid/v1";
    const outcome = await page.evaluate(
        async ({ sid, baseUrl: chatBaseUrl }) => {
            // read-only: 只读回读 session / provider-connections 判断绑定与 READY 状态（GET，无写入）。
            // fixture-only: 真栈无 fake LLM 夹具，建立并校验 chat provider binding 属夹具准备；
            // 绑定完成后被测聊天行为仍走产品 UI。末尾的 PATCH 会话绑定是夹具语义的风险位（建立期
            // 写操作，无 UI 等价路径），只标注不改实现，真栈回归必须覆盖，不得当产品路径证据。
            const token = localStorage.getItem("xihe-token") ?? "";
            const headers: Record<string, string> = {
                Authorization: `Bearer ${token}`,
                "Content-Type": "application/json",
            };
            const session = await (await fetch(`/api/v1/sessions/${sid}`, { headers })).json();
            if (session?.providerConnectionId) {
                // A bound Session is only chat-ready when the connection
                // body itself reports READY. An id, HTTP 200, or an earlier verify
                // response is not readiness evidence (CP has no GET /{id}, so the
                // status comes from the list view).
                const boundList = await (
                    await fetch("/api/v1/provider-connections", { headers })
                ).json();
                const boundConnection = (
                    (boundList?.connections ?? []) as Array<{ id: string; status?: string }>
                ).find((item) => item.id === session.providerConnectionId);
                if (!boundConnection) {
                    return `bound-connection-missing:${String(session.providerConnectionId)}`;
                }
                return boundConnection.status === "READY"
                    ? "bound"
                    : `bound-not-ready:${String(boundConnection.status)}`;
            }
            const list = await (await fetch("/api/v1/provider-connections", { headers })).json();
            type ConnectionView = {
                id: string;
                providerId: string;
                revision: number;
                enabled: boolean;
                status: string;
                operation?: string;
                manualModels?: string[];
            };
            const modelName = session?.modelName || "wire-model";
            let connection: ConnectionView | undefined = (
                (list?.connections ?? []) as ConnectionView[]
            ).find((item) => item.enabled && item.status === "READY" && item.operation === "chat");
            if (!connection) {
                const created = await fetch("/api/v1/provider-connections", {
                    method: "POST",
                    headers,
                    body: JSON.stringify({
                        providerId: "custom-openai-compatible",
                        apiTypeId: "openai-chat-completions",
                        apiTypeVersion: 1,
                        // The fake LLM enforces its provider
                        // key (`sk-fake-openai-key`, same source as the Agent env);
                        // any other value makes bound dispatch fail with
                        // LLM_CREDENTIALS_INVALID before the model call.
                        apiKey: "sk-fake-openai-key",
                        connectionKey: "e2e-chat",
                        label: "E2E chat binding",
                        scope: "USER",
                        modelDiscovery: "manual",
                        manualModels: [modelName],
                        baseUrl: chatBaseUrl,
                    }),
                });
                if (!created.ok) return `create ${created.status} ${await created.text()}`;
                const createdConnection = (await created.json()) as ConnectionView;
                const verified = await fetch(
                    `/api/v1/provider-connections/${createdConnection.id}/verify`,
                    { method: "POST", headers },
                );
                if (!verified.ok) return `verify ${verified.status} ${await verified.text()}`;
                connection = ((await verified.json()) as { connection: ConnectionView }).connection;
                // Verify returns HTTP 200 even for non-READY outcomes, so
                // the body status is the only trustworthy gate before dispatch.
                if (connection.status !== "READY") {
                    return `verify-not-ready:${String(connection.status)}`;
                }
            }
            // Manual discovery gates dispatch on the registered model set.
            if (!(connection.manualModels ?? []).includes(modelName)) {
                const patched = await fetch(`/api/v1/provider-connections/${connection.id}`, {
                    method: "PATCH",
                    headers,
                    body: JSON.stringify({
                        manualModels: [...(connection.manualModels ?? []), modelName],
                        expectedRevision: connection.revision,
                    }),
                });
                if (!patched.ok) return `models ${patched.status} ${await patched.text()}`;
                connection = (await patched.json()) as ConnectionView;
            }
            const bound = await fetch(`/api/v1/sessions/${sid}`, {
                method: "PATCH",
                headers,
                body: JSON.stringify({
                    providerConnectionId: connection.id,
                    modelProvider: connection.providerId,
                    modelName,
                    connectionRevision: connection.revision,
                }),
            });
            if (!bound.ok) return `bind ${bound.status} ${await bound.text()}`;
            return "bound-now";
        },
        { sid: sessionId, baseUrl },
    );
    if (outcome !== "bound" && outcome !== "bound-now") {
        throw new Error(`ensureChatBinding failed: ${outcome}`);
    }
}

/**
 * 用 **Node 侧** 计时给任意 Playwright 操作封顶。
 *
 * 为什么不用操作自带的 `timeout` 选项：run7b / run7c 实测显示 `page.waitForTimeout`
 * （浏览器侧计时）在页面卡住时**永不返回**；`locator.inputValue()` 这类读值调用在元素
 * 被卸载后会**无限等元素出现**（它默认没有 timeout）。只要有一处这样挂住，外层再多的
 * 轮次上限也用不上 —— 900 s 测试预算会被单次调用吃光。
 */
export function withDeadline<T>(work: Promise<T>, ms: number, label: string): Promise<T> {
    return new Promise<T>((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error(`${label} exceeded ${ms}ms`)), ms);
        work.then(
            (value) => {
                clearTimeout(timer);
                resolve(value);
            },
            (error: unknown) => {
                clearTimeout(timer);
                reject(error);
            },
        );
    });
}

/** Node 侧等待：不依赖页面是否响应。 */
export function nap(ms: number): Promise<void> {
    return new Promise<void>((resolve) => setTimeout(resolve, ms));
}

/**
 * Is the send button un-clickable right now?
 *
 * run7b 的教训：只读 `isEnabled()` 会把「被浮层遮住 / 命中点不是按钮」误判成可点，
 * 于是守卫以为「该再点一次」，把预算全花在等一个根本点不到的按钮上（把 900s 烧光）。
 *
 * 三层判定，任一命中即视为点不动：
 *  1. 显式禁用语义：`disabled` 属性或 `aria-disabled="true"`；
 *  2. 遮挡：按钮中心 `elementFromPoint` 命中的不是按钮自身（尺寸为 0 也算）；
 *  3. 可操作性：Playwright 的 `trial` 点击 —— 不产生真实点击，只回答「此刻能不能点」。
 */
export async function probeSendBlocked(send: Locator): Promise<boolean> {
    if (await send.isDisabled().catch(() => false)) return true;
    const ariaDisabled = await send.getAttribute("aria-disabled").catch(() => null);
    if (ariaDisabled === "true") return true;
    const covered = await send
        .evaluate((el) => {
            const rect = el.getBoundingClientRect();
            if (rect.width === 0 || rect.height === 0) return true;
            const hit = document.elementFromPoint(
                rect.left + rect.width / 2,
                rect.top + rect.height / 2,
            );
            return !hit || !(hit === el || el.contains(hit));
        })
        .catch(() => false);
    if (covered) return true;
    return await send
        .click({ trial: true, timeout: 3_000 })
        .then(() => false)
        .catch(() => true);
}

/**
 * Send a chat message with the three known robustness hazards handled:
 *  - 新建对话 switches sessions asynchronously and clears the input — retry
 *    the fill until the send button reflects the non-empty input;
 *  - a click before the SSE stream component hydrates returns null from
 *    sendMessage and never POSTs — retry until there is
 *    **observable send evidence** (bubble count grew / bubble visible /
 *    input cleared), not just "the click did not throw";
 *  - a disabled or overlapped button makes `click` wait forever
 *    (900s test budget burnt) — probe clickability first,
 *    and cap the whole routine with a bounded budget.
 */
export async function sendChat(page: Page, text: string): Promise<void> {
    const bound = page.url().match(/\/chat\/([0-9a-f-]{36})/i);
    if (bound) {
        await withDeadline(ensureChatBinding(page, bound[1]), 20_000, "ensureChatBinding").catch(
            () => {},
        );
    }
    const input = page.locator('[data-testid="chat-input"]'),
        send = page.locator('[data-testid="chat-send-button"]');
    // Each retry re-fills: a stale Vue mount (session switch / remount after
    // ensureChatReady) can drop the earlier input event, leaving the button
    // disabled with DOM value set but no v-model update.
    for (let i = 0; i < 6; i++) {
        await withDeadline(input.click({ timeout: 5_000 }), 7_000, "chat-input click").catch(
            () => {},
        );
        await withDeadline(input.fill(text, { timeout: 10_000 }), 12_000, "chat-input fill").catch(
            () => {},
        );
        if (await send.isEnabled().catch(() => false)) break;
        await nap(1000);
    }
    await expect(send).toBeEnabled({ timeout: 15000 }); // timeout-exempt: long（发送可用性轮询）
    await withDeadline(
        page.locator("[data-sonner-toast]").first().waitFor({ state: "detached", timeout: 8000 }),
        10_000,
        "sonner-toast detach",
    ).catch(() => {});
    const bubbles = page.locator('[data-slot="message"][data-align="end"]');
    // 判据是 **可观测发送证据三选一** —— ① 消息条数严格增长 ② 新气泡真实可见 ③ 输入框文本已离开。
    // 只认「新气泡可见」会在 CP 已 `event=run_question_asked`（消息确实发出、ask_user 真被调用）
    // 但气泡没及时渲染时再点一次，卡在点不动的按钮上直到测试超时。
    // 同时整段加**总预算**：预算耗尽必须抛错，不允许「没抛异常就算过」。
    const baseline = await bubbles.count().catch(() => 0);
    const startedAt = Date.now();
    for (let i = 0; i < 10; i++) {
        if (isSendBudgetExhausted(Date.now() - startedAt)) {
            throw new Error(
                `sendChat budget exhausted without observable send evidence (baseline=${baseline}, attempts=${i}, elapsed=${Date.now() - startedAt}ms)`,
            );
        }
        // The session may appear only after the first click (UI auto-create),
        // so re-resolve and bind the active session on every attempt.
        const active = page.url().match(/\/chat\/([0-9a-f-]{36})/i);
        if (active) {
            // ensureChatBinding 内部是 page.evaluate(fetch(...))，没有内建超时：
            // 一次挂住就能吃掉整轮预算（run7c 实测）。
            await withDeadline(
                ensureChatBinding(page, active[1]),
                20_000,
                "ensureChatBinding",
            ).catch(() => {});
        }
        const bubbleCount = await withDeadline(bubbles.count(), 5_000, "bubble count").catch(
            () => baseline,
        );
        const bubbleVisible = await withDeadline(
            bubbles.nth(baseline).isVisible(),
            5_000,
            "bubble visible probe",
        ).catch(() => false);
        // 不要在 locator 上读输入框：`inputValue()` 默认**不设超时**，发送后输入区若被
        // 卸载就会无限等元素出现（run7c 实测：attempt=1 点完后 attempt=2 再没出现过）。
        // 页面级求值不等待特定元素 —— 元素不在就返回 null，配合 deadline 不会挂住。
        const pendingText = await withDeadline(
            page.evaluate(() => {
                const el = document.querySelector<HTMLTextAreaElement>(
                    '[data-testid="chat-input"]',
                );
                return el ? el.value : null;
            }),
            7_000,
            "chat-input read",
        ).catch(() => null);
        // 读不到（元素被卸载 / 求值超时）一律保守视为「未清空」，宁可多观察也不误判已发出。
        const inputCleared = pendingText === null ? false : !pendingText.includes(text);
        const sendBlocked = await withDeadline(probeSendBlocked(send), 12_000, "send probe").catch(
            () => false,
        );
        const verdict = classifySendAttempt({
            baselineCount: baseline,
            bubbleCount,
            bubbleVisible,
            inputCleared,
            sendBlocked,
        });
        console.log(
            `[send-retry-guard] attempt=${i + 1} action=${verdict} baseline=${baseline} count=${bubbleCount} bubbleVisible=${bubbleVisible} inputCleared=${inputCleared} sendBlocked=${sendBlocked}`,
        );
        if (verdict === "sent") {
            // 已发出：尽力给乐观气泡一点落地时间，但**不把可见性当退出门** ——
            // 那正是旧判据的病根（ask_user 场景下人类等待期很长，气泡可能迟迟不到）。
            await withDeadline(
                bubbles.nth(baseline).waitFor({ state: "visible", timeout: 15_000 }), // timeout-exempt: long（乐观气泡落地）
                17_000,
                "optimistic bubble wait",
            ).catch(() => {});
            return;
        }
        if (verdict === "blocked") {
            // 点不动且没有任何证据：再点也是空点，只观察、不消耗点击预算。
            await nap(1000);
            continue;
        }
        // 有界点击：即使按钮在点击瞬间转 disabled 也只等 10s，不再无限挂起；
        // 外层再用 Node 侧 deadline 兜一层 —— Playwright 的 timeout 依赖 CDP 往返，
        // 页面主线程卡死时它同样可能迟迟不返回。
        const clickTimedOut = await withDeadline(
            send.click({ timeout: 10_000 }),
            12_000,
            "send click",
        )
            .then(() => false)
            .catch(() => true);
        if (clickTimedOut) {
            console.log(`[send-retry-guard] attempt=${i + 1} action=click-timeout`);
        }
        await nap(500);
    }
    throw new Error(
        `send never produced observable send evidence (baseline=${baseline}, elapsed=${Date.now() - startedAt}ms)`,
    );
}

/**
 * Wait until the session's latest operation reaches a terminal state.
 *
 * Wait for the newest ChatRun visible in the domain-owned audit projection.
 */
export async function awaitLatestChatRunCompleted(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId?: string,
): Promise<void> {
    await expect
        .poll(
            async () => {
                const res = await request.get(
                    `${CP_URL}/api/v1/audit/entries?type=chat_run&size=5${workspaceId ? `&workspaceId=${encodeURIComponent(workspaceId)}` : ""}`,
                    { headers },
                );
                if (!res.ok()) return "unavailable";
                const body = (await res.json()) as {
                    entries?: Array<{ status?: string }>;
                };
                const entries = body.entries ?? [];
                if (entries.length === 0) {
                    return "unknown";
                }
                return entries[0]?.status ?? "unknown";
            },
            { timeout: 60_000, intervals: [2_000] }, // timeout-exempt: llm-stream（chat run 终态轮询，门上限 60 s）
        )
        .toMatch(CHAT_RUN_TERMINAL);
}

export const CHAT_RUN_TERMINAL = /^(succeeded|failed|partial|cancelled|ambiguous)$/;

/**
 * Wait until THIS ChatRun reaches a terminal state.
 *
 * Wait for a specific ChatRun by its domain ID.
 */
export async function awaitOperationCompletedForRun(
    request: APIRequestContext,
    headers: Record<string, string>,
    runId: string,
): Promise<void> {
    await expect
        .poll(
            async () => {
                const res = await request.get(`${CP_URL}/api/v1/chat/runs/${runId}`, {
                    headers,
                });
                if (!res.ok()) return "unavailable";
                const body = (await res.json()) as { status?: string };
                return body.status ?? "unknown";
            },
            { timeout: 60_000, intervals: [500, 1000, 2000] }, // timeout-exempt: llm-stream（chat run 终态轮询，门上限 60 s）
        )
        .toMatch(CHAT_RUN_TERMINAL);
}

/**
 * Recover from the brand-new-user empty state ("暂无活动会话"): auto session
 * creation can race CP readiness on cold starts, so 新建会话 is the real
 * user path out of it.
 */
export async function ensureChatReady(page: Page): Promise<void> {
    const chatInput = page.locator('[data-testid="chat-input"]');
    if (!(await chatInput.isVisible({ timeout: 10000 }).catch(() => false))) {
        const newChat = page.getByRole("button", { name: "新建会话" }).first();
        if (await newChat.isVisible().catch(() => false)) {
            await newChat.click();
        } else {
            await page.reload({ waitUntil: "load" });
        }
    }
    await expect(chatInput, "chat input visible on workspace page").toBeVisible({ timeout: 30000 }); // timeout-exempt: first-render（首屏 composer 可见）
}
