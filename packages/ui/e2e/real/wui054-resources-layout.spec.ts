/**
 * WUI-054 真栈回归：工作区资源页不得把 AppLayout 主栏压成个位数像素。
 *
 * 用独立测试用户与 direct_attach 工作区，只断言壳层几何；资源面板内容不属于本用例。
 * 运行方式（隔离 host 栈优先）：
 *   XIHE_E2E_PROFILE=host XIHE_E2E_BROWSER_CHANNEL=chrome-beta \
 *   pnpm exec playwright test --config e2e/playwright.config.ts \
 *   e2e/real/wui054-resources-layout.spec.ts --retries=0
 */
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import { generateE2EPassword } from "./helpers/password";
import { ensureWorkspace } from "./helpers/workspace";
import { EXPECT_TIMEOUT_MS } from "../timeouts";
import { waitForAnimationFrames } from "../helpers/frame-gate";

const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;

interface Auth {
    accessToken: string;
    workspaceId: string;
}

interface ShellGeometry {
    mainWidth: number;
    navWidth: number;
    innerWidth: number;
    scrollWidth: number;
}

let auth: Auth;

async function register(request: APIRequestContext): Promise<Auth> {
    const response = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: {
            email: `wui054-layout-${Date.now()}@test.local`,
            password: process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword(),
            name: "WUI-054 Layout",
        },
    });
    expect(response.status(), await response.text()).toBe(201);
    const body = (await response.json()) as { accessToken: string };
    return {
        accessToken: body.accessToken,
        workspaceId: await ensureWorkspace(request, body.accessToken),
    };
}

async function installAuth(page: Page, value: Auth): Promise<void> {
    await page.addInitScript(
        ({ token, workspaceId }) => {
            localStorage.setItem("xihe-token", token);
            localStorage.setItem("xihe-user", JSON.stringify({ workspaceId }));
            localStorage.setItem(
                "xihe-workspace",
                JSON.stringify({ id: workspaceId, name: "Default Workspace" }),
            );
            localStorage.setItem(
                "xihe-layout-global",
                JSON.stringify({ navOpen: true, navWidth: 280 }),
            );
            localStorage.setItem("xihe-global-rail", JSON.stringify({ open: false, width: 192 }));
        },
        { token: value.accessToken, workspaceId: value.workspaceId },
    );
}

async function measure(page: Page): Promise<ShellGeometry | null> {
    return page.evaluate(() => {
        const main = document.querySelector<HTMLElement>("main#main-content");
        const nav = document.querySelector<HTMLElement>('[data-testid="sidebar"]');
        if (!main || !nav) return null;
        return {
            mainWidth: main.getBoundingClientRect().width,
            navWidth: nav.getBoundingClientRect().width,
            innerWidth: window.innerWidth,
            scrollWidth: document.documentElement.scrollWidth,
        };
    });
}

async function measureStable(page: Page): Promise<ShellGeometry> {
    const deadline = Date.now() + EXPECT_TIMEOUT_MS;
    let previous: ShellGeometry | null = null;
    while (Date.now() < deadline) {
        const current = await measure(page);
        if (
            current &&
            previous &&
            Math.abs(current.mainWidth - previous.mainWidth) < 0.5 &&
            Math.abs(current.navWidth - previous.navWidth) < 0.5 &&
            current.innerWidth === previous.innerWidth &&
            current.scrollWidth === previous.scrollWidth
        ) {
            return current;
        }
        previous = current;
        await waitForAnimationFrames(page);
    }
    throw new Error(
        "壳层几何在 " +
            EXPECT_TIMEOUT_MS +
            " ms 内未稳定；最后一次测量 = " +
            JSON.stringify(previous),
    );
}

test.describe.configure({ retries: 0 });

test.beforeAll(async ({ request }) => {
    auth = await register(request);
});

for (const viewport of [
    { width: 1600, height: 1253 },
    { width: 1366, height: 768 },
] as const) {
    test(`@host WUI-054 resources ${viewport.width}x${viewport.height} keeps the main column usable`, async ({
        page,
    }) => {
        await page.setViewportSize(viewport);
        await installAuth(page, auth);
        await page.goto(`/workbench/${auth.workspaceId}/resources`);
        await expect(page.getByTestId("workspace-resources-view")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });

        const geometry = await measureStable(page);
        const detail =
            "mainWidth=" +
            geometry.mainWidth.toFixed(1) +
            " navWidth=" +
            geometry.navWidth.toFixed(1) +
            " innerWidth=" +
            geometry.innerWidth +
            " scrollWidth=" +
            geometry.scrollWidth;
        console.log(`[wui054/real] ${viewport.width}x${viewport.height}`, JSON.stringify(geometry));

        expect(geometry.mainWidth, "主栏宽应 > 800px；" + detail).toBeGreaterThan(800);
        expect(geometry.navWidth, "侧栏宽应 < 360px；" + detail).toBeLessThan(360);
        expect(geometry.scrollWidth, "页面不得横向溢出；" + detail).toBeLessThanOrEqual(
            geometry.innerWidth + 1,
        );
    });
}
