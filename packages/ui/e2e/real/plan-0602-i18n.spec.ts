// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import { generateE2EPassword } from "./helpers/password";
import { ensureWorkspace } from "./helpers/workspace";
import { LONG_TIMEOUT_MS } from "../timeouts";

/**
 * PLAN-0602 runtime language switch — the 7-item checklist from
 * `plans/PLAN-0602-XH-i18n-runtime-switch/evidence/m1-language-switch.md` §4, made executable.
 *
 * External-stack mode (no port or account is hardcoded here):
 *   XIHE_E2E_EXTERNAL_SERVER=1        reuse the running UI (playwright.config webServer gate)
 *   XIHE_UI_PORT                      UI port — the ONLY source of the Playwright baseURL
 *   XIHE_CP_BASE_URL | XIHE_CP_PORT   CP origin, used only to register the throw-away fixture user
 *   XIHE_E2E_PASSWORD                 optional shared password for that fixture user
 *
 * The suite needs no ADMIN credentials: it registers a fresh USER through the public API and seeds the
 * UI auth context, so a shared stack can run it without handing out an admin ticket. When the CP
 * contract is absent every test skips with an actionable message.
 *
 * Item → test mapping:
 *   1 fresh boot stays zh-Hans · 5 switch back to zh-Hans → freshBootIsChineseAndSwitchingBackRestoresIt
 *   2 switch to English syncs three sinks               → switchingToEnglishSyncsI18nHtmlLangAndStorage
 *   3 reload keeps English (no zh flash)                → reloadBootsStraightIntoEnglish
 *   4 reopening in another tab keeps English            → secondTabInheritsPersistedEnglish
 *   6 hand-written fr-FR falls back and is cleaned       → invalidPersistedLocaleFallsBackAndIsCleaned
 *   7 390px viewport keeps the switcher usable           → switcherStaysUsableAtMobileWidth
 */

const CP_ORIGIN = resolveCpOrigin(),
    PASSWORD = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword(),
    USER_PREFERENCE_PAGE = "/settings/user/user-preference";

/**
 * 经设置页切换语言：打开 user-preference 面板的 language 下拉，按 SUPPORTED_LOCALES 顺序点选项。
 * 选项序由 SSOT 派生（zh-Hans 第 0、en 第 1），断言不依赖文案（切换后文案本身会随 locale 变）。
 */
function resolveCpOrigin(): string {
    const explicit = process.env.XIHE_CP_BASE_URL,
        port = process.env.XIHE_CP_PORT;
    if (explicit) return explicit.replace(/\/$/, "");
    return port ? `http://localhost:${port}` : "";
}

function missingContract(): string {
    if (!process.env.XIHE_UI_PORT) return "Set XIHE_UI_PORT to the shared stack UI port";
    if (!CP_ORIGIN) return "Set XIHE_CP_BASE_URL (or XIHE_CP_PORT) to the shared stack CP origin";
    return "";
}

interface FixtureUser {
    token: string;
    workspaceId: string;
    identity: { id: string; email: string; name: string; role: string };
}

async function registerFixtureUser(request: APIRequestContext): Promise<FixtureUser> {
    const email = `plan0602-${Date.now()}-${Math.floor(Math.random() * 10_000)}@test.local`,
        response = await request.post(`${CP_ORIGIN}/api/v1/auth/register`, {
            data: { email, password: PASSWORD, name: "i18n fixture" },
        }),
        body = (await response.json()) as {
            accessToken: string;
            workspaceId: string;
            user: { id: string; email?: string; name?: string; role?: string };
        };
    expect(response.status(), `register -> ${JSON.stringify(body)}`).toBe(201);
    return {
        token: body.accessToken,
        workspaceId: await ensureWorkspace(request, body.accessToken),
        identity: {
            id: body.user.id,
            email: body.user.email ?? email,
            name: body.user.name ?? "i18n fixture",
            role: body.user.role ?? "USER",
        },
    };
}

/** Seeds the UI auth/workspace context (same storage shape as the app writes on login). */
async function seedContext(page: Page, user: FixtureUser): Promise<void> {
    await page.addInitScript(
        ({ token, ws, identity }) => {
            localStorage.setItem("xihe-token", token);
            localStorage.setItem("xihe-user", JSON.stringify(identity));
            localStorage.setItem(
                "xihe-workspace",
                JSON.stringify({ id: ws, name: "Default Workspace" }),
            );
            sessionStorage.setItem(
                "xihe-workspace",
                JSON.stringify({
                    id: ws,
                    name: "Default Workspace",
                    workspaceRole: "OWNER",
                    ownerId: "x",
                }),
            );
        },
        { token: user.token, ws: user.workspaceId, identity: user.identity },
    );
}

// (a) demote — task-2166：六条纯 i18n 持久化/回闪/移动宽度断言已迁到
// `e2e/mock/settings-ui-contract.spec.ts`（同一组件 SUT，不需要 CP/Agent/Runtime 真链）。
// 真链保留最小 smoke：注册 fixture 用户、打开 user-preference、证明语言控件可用。
test.describe("@host PLAN-0602 runtime language switch", () => {
    let user: FixtureUser;

    test.beforeAll(async ({ request }) => {
        if (missingContract()) return;
        user = await registerFixtureUser(request);
    });

    test.beforeEach(() => {
        const missing = missingContract();
        test.skip(Boolean(missing), missing);
    });

    test("real stack opens the user-preference language control", async ({ page }) => {
        await seedContext(page, user);
        await page.goto(USER_PREFERENCE_PAGE, { waitUntil: "load" });
        await expect(page.getByTestId("config-select-user-preference-language")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
    });
});
