import { expect, type Page } from "@playwright/test";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import {
    ADMIN_IDENTIFIER,
    CHAT_INPUT_DEADLINE_MS,
    ONE_ROOT_PATH,
    OUT_FILE,
    PASSWORD_FILE,
    READY_PROBE_STEP_MS,
    SESSION_SURFACE_DEADLINE_MS,
    type Theme,
} from "./contracts";

/** 按主题累积写盘：light 与 dark 分两条 test 跑，后跑的不能覆盖先跑的读数。 */
export function persist(theme: Theme, records: unknown[]): void {
    mkdirSync(path.dirname(OUT_FILE), { recursive: true });
    let existing: { generatedAt?: string; themes?: Record<string, unknown[]> } = {};
    try {
        existing = JSON.parse(readFileSync(OUT_FILE, "utf8")) as typeof existing;
    } catch {
        /* 首次运行或旧格式：重建 */
    }
    const themes = { ...(existing.themes ?? {}), [theme]: records };
    writeFileSync(
        OUT_FILE,
        `${JSON.stringify({ generatedAt: new Date().toISOString(), themes }, null, 2)}\n`,
        "utf8",
    );
}

/** 口令运行时读入（不进日志、不进参数、不进截图、不进 fixture）。
 *  host 车道上 e2e-host 每跑随机生成口令并经 XIHE_E2E_ADMIN_PASSWORD 注入子进程
 *  （scripts/e2e-host.mjs:361/:2189/:3035）⇒ env 优先、文件回落；
 *  不进 host 车道的直跑真栈仍走 .local/dev/admin-password。 */
function readAdminPassword(): string {
    const fromEnv = (process.env.XIHE_E2E_ADMIN_PASSWORD ?? "").trim();
    const useEnv = fromEnv.length > 0;
    const password = useEnv ? fromEnv : readFileSync(PASSWORD_FILE, "utf8").trim();
    // 只断言"非空"，绝不回显口令本身。
    expect(
        password.length,
        `口令来源 ${useEnv ? "XIHE_E2E_ADMIN_PASSWORD" : path.relative(ONE_ROOT_PATH, PASSWORD_FILE)} 为空`,
    ).toBeGreaterThan(0);
    return password;
}

export async function loginViaForm(page: Page): Promise<void> {
    const password = readAdminPassword();
    await page.goto("/login", { waitUntil: "load" });
    await page.locator("#identifier").fill(ADMIN_IDENTIFIER);
    await page.locator("#password").fill(password);
    const [response] = await Promise.all([
        page.waitForResponse(
            (res) =>
                new URL(res.url()).pathname === "/api/v1/auth/login" &&
                res.request().method() === "POST",
        ),
        page.locator('button[type="submit"]').first().click(),
    ]);
    expect(response.status(), "登录接口应 200").toBe(200);
    await expect
        .poll(() => page.evaluate(() => Boolean(localStorage.getItem("xihe-token"))), {
            timeout: 10_000,
        })
        .toBe(true);
}

/** 走 CP 只读 API 挑「有消息」的会话（GET /api/v1/workspaces + sessions + branches + messages?limit=1）。
 *  瞬态 `Failed to fetch`（导航/上下文切换打断 evaluate）重试 3 次，每次重新装载 /workspace。 */
async function discoverSession(
    page: Page,
): Promise<{ workspaceId: string; sessionId: string; title: string | null }> {
    let lastError = "";
    for (let attempt = 1; attempt <= 3; attempt += 1) {
        try {
            // read-only: 全部为 GET（workspaces/sessions/branches/messages），只用于挑选有消息的会话
            const picked = (await page.evaluate(async () => {
                const token = localStorage.getItem("xihe-token") ?? "";
                const H: Record<string, string> = { authorization: "Bearer " + token };
                const diag: string[] = [];
                const wsRes = await fetch("/api/v1/workspaces", { headers: H });
                diag.push("workspaces:" + wsRes.status + ":token=" + (token ? token.length : 0));
                if (!wsRes.ok) return { error: "workspaces " + wsRes.status, diag };
                const wsBody = (await wsRes.json()) as
                    | { id: string; name?: string }[]
                    | { workspaces?: { id: string; name?: string }[] };
                const workspaces = Array.isArray(wsBody) ? wsBody : (wsBody.workspaces ?? []);
                for (const workspace of workspaces) {
                    const sRes = await fetch("/api/v1/sessions", {
                        headers: { ...H, "X-Workspace-Id": workspace.id },
                    });
                    diag.push("sessions:" + sRes.status + ":" + workspace.id.slice(0, 8));
                    if (!sRes.ok) continue;
                    const sessions =
                        ((await sRes.json()) as { sessions?: { id: string; title?: string }[] })
                            .sessions ?? [];
                    diag.push("count:" + sessions.length);
                    for (const session of sessions.slice(0, 40)) {
                        const brRes = await fetch("/api/v1/sessions/" + session.id + "/branches", {
                            headers: H,
                        });
                        if (!brRes.ok) {
                            diag.push("branches:" + brRes.status);
                            continue;
                        }
                        const branchId = (
                            (await brRes.json()) as { items?: { branchId?: string }[] }
                        ).items?.[0]?.branchId;
                        if (!branchId) continue;
                        const mRes = await fetch(
                            "/api/v1/sessions/" +
                                session.id +
                                "/messages?branchId=" +
                                branchId +
                                "&limit=1",
                            { headers: H },
                        );
                        if (!mRes.ok) {
                            diag.push("messages:" + mRes.status);
                            continue;
                        }
                        const body = (await mRes.json()) as unknown;
                        const messages = Array.isArray(body)
                            ? body
                            : ((body as { messages?: unknown[] }).messages ?? []);
                        if (messages.length > 0) {
                            return {
                                workspaceId: workspace.id,
                                sessionId: session.id,
                                title: session.title ?? null,
                            };
                        }
                    }
                }
                return { error: "no session with messages", diag: diag.slice(0, 12) };
            })) as
                | { workspaceId: string; sessionId: string; title: string | null }
                | { error: string; diag?: string[] };
            if ("sessionId" in picked && picked.sessionId) return picked;
            lastError = JSON.stringify(picked);
        } catch (error) {
            lastError = error instanceof Error ? error.message : String(error);
        }
        if (attempt < 3) await page.goto("/workspace", { waitUntil: "load" });
    }
    throw new Error("会话发现失败（重试 3 次）：" + lastError);
}

/** 首屏就位探针（task-19）：按 READY_PROBE_STEP_MS 步长轮询到 deadline。
 *  命中返回 true、到 deadline 返回 false（调用方决定 fail 还是只记账）。deadline 写成
 *  `Date.now() + 常量` 形态 —— 静态门（check-e2e-timeouts.mjs）认作显式声明；单次 waitFor 恒
 *  ≤5s，不越 10s action 上限，也就不需要 timeout-exempt。 */
export async function waitReadyFor(
    page: Page,
    selector: string,
    state: "attached" | "visible",
    deadlineMs: number,
): Promise<boolean> {
    const deadline = Date.now() + deadlineMs;
    while (Date.now() < deadline) {
        const remaining = deadline - Date.now();
        try {
            await page
                .locator(selector)
                .first()
                .waitFor({ state, timeout: Math.min(READY_PROBE_STEP_MS, remaining) });
            return true;
        } catch {
            /* 本步未就位：进入下一段，直到 deadline */
        }
    }
    return false;
}

/** 打开一个已有消息的会话页并返回其 URL：已知 URL 就直达，未知才走 API 发现。
 *  不点侧栏 —— 点侧栏会开出多个容器页签，多页签 SSE 订阅会弹订阅上限横幅并污染顶带读数。 */
export async function openChatSurface(page: Page, target: string | null): Promise<string> {
    const surfaceReady = async (timeoutMs: number): Promise<boolean> => {
        try {
            await page
                .locator('[data-testid="message-scroller-viewport"]')
                .first()
                .waitFor({ state: "attached", timeout: timeoutMs });
            await page
                .locator('[data-testid="chat-input"]')
                .waitFor({ state: "visible", timeout: Math.min(timeoutMs, 15_000) });
            return page.url().includes("/session/");
        } catch {
            return false;
        }
    };
    // 已知会话 URL 就直达：少一次 /workspace 装载 = 少一个 SSE 订阅，零横幅基线更稳
    if (target) {
        await page.goto(target, { waitUntil: "load" });
        if (await surfaceReady(15_000)) return page.url();
    }
    await page.goto("/workspace", { waitUntil: "load" });
    const picked = await discoverSession(page);
    await page.goto("/workbench/" + picked.workspaceId + "/session/" + picked.sessionId, {
        waitUntil: "load",
    });
    const surfaceOk = await waitReadyFor(
        page,
        '[data-testid="message-scroller-viewport"]',
        "attached",
        SESSION_SURFACE_DEADLINE_MS,
    );
    expect(surfaceOk, "会话页应渲染消息视口（" + String(picked.title) + "）").toBe(true);
    const inputOk = await waitReadyFor(
        page,
        '[data-testid="chat-input"]',
        "visible",
        CHAT_INPUT_DEADLINE_MS,
    );
    expect(inputOk, "会话页应出现 chat-input").toBe(true);
    return page.url();
}

/** 零横幅基线（task-98 ①）：运行态 SSE 订阅上限横幅是测试产物，出现即污染顶带读数。
 *  先等它自行消失（旧 page 已关，服务端订阅数应回落），还不行就 reload 一次再等；
 *  仍未消失则由读数记账（chromeNotice），不判红。 */
async function waitForNoticeGone(page: Page, waitMs: number): Promise<boolean> {
    const notice = page.locator('[data-testid="sse-subscriber-limit-notice"]');
    if ((await notice.count()) === 0) return true;
    try {
        await notice.first().waitFor({ state: "detached", timeout: waitMs });
        return true;
    } catch {
        return false;
    }
}

export async function ensureZeroNotice(
    page: Page,
): Promise<{ cleared: boolean; reloaded: boolean }> {
    if (await waitForNoticeGone(page, 4_000)) return { cleared: true, reloaded: false };
    await page.reload({ waitUntil: "load" });
    // 探针本身不抛：reload 后没回到会话页时，由后续读数与断言的 fail 暴露（原 try/catch 语义保留）
    await waitReadyFor(page, '[data-testid="chat-input"]', "visible", CHAT_INPUT_DEADLINE_MS);
    // 残留订阅要等服务端心跳超时才回收（实测 reload 后 8s 仍可能挂着）⇒ 放宽到 20s 再判
    return { cleared: await waitForNoticeGone(page, 20_000), reloaded: true };
}
