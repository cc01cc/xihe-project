/**
 * session participants 夹具的登录/工作区/principal 准备与记录表。
 *
 * <p>由 `session-participants.spec.ts` 拆分而来。
 */
import path from "node:path";
import { test, expect, type Page } from "@playwright/test";
import { LONG_TIMEOUT_MS } from "../../timeouts";
import { spState } from "./session-participants-state";
// timeout-exempt: long E2E step(s); budget is LONG_TIMEOUT_MS (default 30 s)

export const RUN_ID = process.env.XIHE_E2E_RUN_ID || `headed-0623-${Date.now()}`;
export const RUN_DIR = path.resolve(process.cwd(), "../../.tmp/xh-headed-0623/runs", RUN_ID);
export const SHOTS_DIR = path.join(RUN_DIR, "shots");
export const GOLDPATH_EMAIL = process.env.XIHE_E2E_GOLDPATH_EMAIL ?? "";
export const GOLDPATH_PASSWORD = process.env.XIHE_E2E_GOLDPATH_PASSWORD ?? "";

/**
 * 走查 testid 清单：
 * - `asserted`：本 spec 真的断言过，`file:line` 指向源码里确实存在的那一行；
 * - `exists-unasserted`：源码存在但本 spec 未断言（写清为什么走不到）；
 * - `blocked`：依赖的能力/数据尚未具备，真机无法稳定造出。
 */
export type TestIdStatus = "asserted" | "exists-unasserted" | "blocked";

export const RECORDED_TESTIDS: Array<{
    id: string;
    scene: string;
    status: TestIdStatus;
    note: string;
}> = [
    {
        id: "workspace-dock-toggle",
        scene: "S1",
        status: "asserted",
        note: "packages/ui/src/features/workspace/components/WorkspaceWorkbench.vue（主列页签行尾的右栏开合图标；task-137 后打开 members 面板的唯一入口，`aria-pressed` = 右栏展开态）",
    },
    {
        id: "dock-tab-members",
        scene: "S1",
        status: "asserted",
        note: `packages/ui/src/features/workspace/components/WorkspaceDock.vue:173（\`dock-tab-\${tab.id}\` 通用规则）`,
    },
    {
        id: "session-participants-panel",
        scene: "S1–S4",
        status: "asserted",
        note: "packages/ui/src/features/workspace/components/SessionParticipantsPanel.vue:136（面板根节点）",
    },
    {
        id: "participants-empty",
        scene: "S1",
        status: "asserted",
        note: "SessionParticipantsPanel.vue:137/168（无会话用 EmptyNoSession 文案）",
    },
    {
        id: "participant-row-*",
        scene: "S2",
        status: "asserted",
        note: `ParticipantRow.vue:141（\`participant-row-\${participantId}\`）`,
    },
    {
        id: "participant-initials-*",
        scene: "S2",
        status: "asserted",
        note: "ParticipantRow.vue:149（首字母头像）",
    },
    {
        id: "participant-kind-badge-*",
        scene: "S2",
        status: "asserted",
        note: "ParticipantRow.vue:166（`data-participant-kind`）",
    },
    {
        id: "participant-role-badge-*",
        scene: "S2",
        status: "asserted",
        note: "ParticipantRow.vue:173（`data-session-role`）",
    },
    {
        id: "participant-model-*",
        scene: "S2",
        status: "asserted",
        note: "ParticipantRow.vue:243（仅 AGENT 有 defaultModelProvider/Name）",
    },
    {
        id: "participant-mention-*",
        scene: "S3",
        status: "asserted",
        note: "ParticipantRow.vue:251（提及按钮）",
    },
    {
        id: "participant-remove-*",
        scene: "S4",
        status: "asserted",
        note: "ParticipantRow.vue:264（移除按钮，两次点击确认）",
    },
    {
        id: "participant-disabled-badge-*",
        scene: "S4",
        status: "asserted",
        note: "ParticipantRow.vue:196（D23-26 soft disable 后行仍在）",
    },
    {
        id: "speak-as-bar",
        scene: "S5",
        status: "asserted",
        note: "packages/ui/src/features/workspace/chat/components/InputArea.vue:399（speakAs=true 才渲染；false 时整块不渲染）",
    },
    {
        id: "speak-as-select",
        scene: "S5",
        status: "asserted",
        note: "InputArea.vue:407（候选 = selfOwned && !disabledAt，option 数 === API 归约结果）",
    },
    {
        id: "chat-send-button",
        scene: "S5",
        status: "asserted",
        note: "InputArea.vue:159（工具栏按钮描述符里的 data-testid；发送动作入口）",
    },
    {
        id: "message-item",
        scene: "S7",
        status: "asserted",
        note: "packages/ui/src/features/workspace/chat/components/MessageItem.vue:195（带 data-message-role 属性，可区分 user/assistant）",
    },
    {
        id: "participant-mention-badge-*",
        scene: "S6",
        status: "asserted",
        note: "packages/ui/src/features/workspace/components/ParticipantRow.vue:163（mentionCount>0 才渲染）",
    },
    {
        id: "participants-forbidden",
        scene: "—",
        status: "blocked",
        note: "SessionParticipantsPanel.vue:150。真机需要「无 view 权限的账号」，本 spec 只有一个 bootstrap 账号；不假造账号 ⇒ not covered",
    },
    {
        id: "participants-loading",
        scene: "—",
        status: "exists-unasserted",
        note: "SessionParticipantsPanel.vue:144。真机上请求极快，稳定捕获 loading 窗口不可靠（组件测试已覆盖）",
    },
    {
        id: "participants-empty-none",
        scene: "—",
        status: "blocked",
        note: "SessionParticipantsPanel.vue:168 的 EmptyNone 分支。会话一定带 PRIMARY（D23-13），无法造出「参与者为空」的会话 ⇒ not covered",
    },
];

export type StepRecord = {
    id: string;
    step: string;
    url: string;
    assertion: string;
    screenshot: string;
    status: "asserted" | "not-covered";
};

export const steps: StepRecord[] = [];
export const notCovered: Array<{ id: string; reason: string }> = [];
export const consoleLog: string[] = [];
export const failedTests: string[] = [];
export const skippedTests: string[] = [];

export function recordStep(
    entry: Omit<StepRecord, "screenshot" | "status">,
    shotName: string,
    status: StepRecord["status"] = "asserted",
): void {
    steps.push({ ...entry, screenshot: path.join("shots", shotName), status });
}

/** 截图只在**断言通过之后**调用：截图 = 已证实的事实。 */
export async function shot(
    page: Page,
    { id, name, assertion }: { id: string; name: string; assertion: string },
): Promise<void> {
    spState.shotSeq += 1;
    const fileName = `${String(spState.shotSeq).padStart(2, "0")}-${name}.png`;
    await page.screenshot({ path: path.join(SHOTS_DIR, fileName), fullPage: true });
    recordStep({ id, step: name, url: page.url(), assertion }, fileName);
}

export function recordNotCovered(id: string, reason: string): void {
    notCovered.push({ id, reason });
    recordStep({ id, step: id, url: "", assertion: `NOT COVERED: ${reason}` }, "", "not-covered");
    test.info().annotations.push({ type: "not-covered", description: `${id}: ${reason}` });
}

export function attachPageDiagnostics(page: Page): void {
    page.on("console", (message) => {
        if (message.type() === "error") consoleLog.push(`[console.error] ${message.text()}`);
    });
    page.on("pageerror", (error) => consoleLog.push(`[pageerror] ${error.message}`));
    page.on("requestfailed", (request) => {
        const reason = request.failure()?.errorText ?? "unknown";
        if (reason !== "net::ERR_ABORTED") {
            consoleLog.push(`[requestfailed] ${request.method()} ${request.url()} :: ${reason}`);
        }
    });
}

/**
 * 读 token：**优先用 storageState**，不在页面上 `evaluate(localStorage)`。
 *
 * 原因：`page.evaluate` 访问 `localStorage` 要求当前文档是合法 origin；在 S2–S4 里
 * 新测试拿到的 `page` 还停在 `about:blank`（本测试尚未导航），直接 evaluate 会抛
 * `SecurityError: Access is denied for this document`（真机实测）。
 * storageState 由浏览器侧导出，不依赖当前文档。
 */
export async function tokenOf(page: Page): Promise<string> {
    const state = await page.context().storageState();
    for (const origin of state.origins ?? []) {
        const entry = origin.localStorage?.find((item) => item.name === "xihe-token");
        if (entry?.value) return entry.value;
    }
    // 兜底：只有在文档已经是 http(s) origin 时才 evaluate（否则同一 SecurityError）。
    const url = page.url();
    if (url.startsWith("http://") || url.startsWith("https://")) {
        const token = await page.evaluate(() => localStorage.getItem("xihe-token"));
        expect(token, "the UI must have persisted a token").toBeTruthy();
        return token!;
    }
    throw new Error(
        `no persisted xihe-token for this browser context (current url: ${url}); ` +
            "the login step must run before a scene on a fresh page",
    );
}

export async function loginViaForm(
    page: Page,
    identifier: string,
    password: string,
): Promise<void> {
    await page.goto("/login", { waitUntil: "load" });
    await page.locator("#identifier").fill(identifier);
    await page.locator("#password").fill(password);
    const loginResponse = page.waitForResponse(
        (response) =>
            new URL(response.url()).pathname === "/api/v1/auth/login" &&
            response.request().method() === "POST",
    );
    await page.locator("button[type=submit]").first().click();
    const response = await loginResponse;
    expect(response.status(), `login form must authenticate (${await response.text()})`).toBe(200);
    await expect
        .poll(() => page.evaluate(() => Boolean(localStorage.getItem("xihe-token"))), {
            timeout: LONG_TIMEOUT_MS,
            intervals: [250, 500],
        })
        .toBe(true);
}
