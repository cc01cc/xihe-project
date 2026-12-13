import { mkdirSync, writeFileSync } from "node:fs";
import path from "node:path";
import { test, expect, type Page } from "@playwright/test";
import {
    WALKTHROUGH_SESSION_ID as SESSION_ID,
    WALKTHROUGH_WORKSPACE_ID as WORKSPACE_ID,
    expectEntryContent,
    expectSurfaceContent,
    installWalkthroughFixtures,
    withClickLog,
    type ClickRecorder,
} from "./newcomer-walkthrough-fixtures";

const WORKSPACE_EVIDENCE_ROOT = path.resolve(
    process.cwd(),
    "../../../internal/A03-xihe/evidence/2026-12-02-ui-newcomer-walkthrough",
);
const WALK_DIR = path.resolve(
    process.cwd(),
    process.env.XIHE_WALK_DIR ?? "../../.tmp/ui-newcomer-walkthrough",
);
const SHOTS_DIR = path.join(WALK_DIR, "shots");
const EVIDENCE_ROOT = process.env.XIHE_WALK_EVIDENCE_DIR ?? WORKSPACE_EVIDENCE_ROOT;

type SurfaceResult = {
    name: string;
    path: string;
    title: string;
    expected: readonly string[];
    contentLength: number;
    error: string | null;
    consoleErrors: string[];
    requestFailures: string[];
    screenshot: string;
};

const surfaces: Array<{ name: string; path: string; expected: readonly string[] }> = [
    {
        name: "workbench-session",
        path: `/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`,
        expected: ["新手会话", "会话"],
    },
    {
        name: "workbench-home",
        path: `/workbench/${WORKSPACE_ID}`,
        expected: ["工作台"],
    },
    {
        name: "workspace-tasks",
        path: `/workbench/${WORKSPACE_ID}/tasks`,
        expected: ["新手走查任务", "新建任务"],
    },
    {
        name: "workspace-decisions",
        path: `/workbench/${WORKSPACE_ID}/decisions`,
        expected: ["新手走查决策", "决策"],
    },
    {
        name: "workspace-environment",
        path: `/workbench/${WORKSPACE_ID}/environment`,
        expected: ["环境"],
    },
    {
        name: "workspace-scheduled",
        path: `/workbench/${WORKSPACE_ID}/scheduled-tasks`,
        expected: ["自动化任务"],
    },
    {
        name: "workspace-resources",
        path: `/workbench/${WORKSPACE_ID}/resources`,
        expected: ["资源", "凭据"],
    },
    {
        name: "workspace-settings",
        path: `/workbench/${WORKSPACE_ID}/settings`,
        expected: ["设置"],
    },
    {
        name: "workspace-members",
        path: `/workbench/${WORKSPACE_ID}/members`,
        expected: ["成员"],
    },
    { name: "global-members", path: "/members", expected: ["成员"] },
    { name: "global-calendar", path: "/calendar", expected: ["新手走查日程", "日历"] },
    {
        name: "global-notifications",
        path: "/notifications",
        expected: ["新手走查公告", "消息"],
    },
    { name: "global-scheduled", path: "/scheduled-tasks", expected: ["自动化任务"] },
    { name: "global-resources", path: "/resources", expected: ["资源"] },
    {
        name: "settings-instance-model",
        path: "/settings/instance/model-config",
        expected: ["模型", "设置"],
    },
    {
        name: "settings-instance-policy",
        path: "/settings/instance/policy",
        expected: ["策略", "设置"],
    },
    {
        name: "settings-instance-approval",
        path: "/settings/instance/approval-policy",
        expected: ["审批", "设置"],
    },
    {
        name: "settings-user-preferences",
        path: "/settings/user/user-preference",
        expected: ["偏好", "设置"],
    },
    { name: "settings-data", path: "/settings/data", expected: ["数据", "设置"] },
    { name: "settings-monitoring", path: "/settings/monitoring", expected: ["监控", "设置"] },
    { name: "settings-audit", path: "/settings/audit", expected: ["审计", "设置"] },
    {
        name: "settings-browser-tools",
        path: "/settings/browser-tools",
        expected: ["浏览器工具", "设置"],
    },
    { name: "settings-config-locks", path: "/settings/config-locks", expected: ["锁定", "设置"] },
    { name: "settings-presets", path: "/settings/presets", expected: ["预设", "设置"] },
    {
        name: "settings-authorization",
        path: "/settings/authorization-overview",
        expected: ["授权", "设置"],
    },
    {
        name: "resources-credentials",
        path: "/resources/credentials",
        expected: ["凭据", "资源"],
    },
    { name: "resources-mcp", path: "/resources/mcp", expected: ["MCP", "资源"] },
    { name: "resources-skills", path: "/resources/skills", expected: ["新手走查技能", "技能"] },
    {
        name: "resources-knowledge",
        path: "/resources/knowledge",
        expected: ["知识库", "资源"],
    },
    {
        name: "resources-tool-faces",
        path: "/resources/tool-faces",
        expected: ["工具", "资源"],
    },
];

async function settle(page: Page): Promise<void> {
    await page.locator("#app").waitFor({ state: "visible" });
    await page.waitForLoadState("networkidle").catch(() => undefined);
}

async function expectVisible(page: Page, testId: string, timeout = 8_000): Promise<void> {
    await expect(page.getByTestId(testId)).toBeVisible({ timeout });
}

async function walk(
    page: Page,
    name: string,
    route: string,
    expected: readonly string[],
): Promise<SurfaceResult> {
    const consoleErrors: string[] = [];
    const requestFailures: string[] = [];
    const onConsole = (message: { type: () => string; text: () => string }) => {
        if (message.type() === "error") consoleErrors.push(message.text());
    };
    const onFailed = (request: {
        method: () => string;
        url: () => string;
        failure: () => { errorText?: string } | null;
    }) => {
        const reason = request.failure()?.errorText ?? "unknown";
        if (reason !== "net::ERR_ABORTED") {
            requestFailures.push(`${request.method()} ${request.url()} :: ${reason}`);
        }
    };
    page.on("console", onConsole);
    page.on("requestfailed", onFailed);
    let error: string | null = null;
    let contentLength = 0;
    try {
        await page.goto(route, { waitUntil: "domcontentloaded" });
        await settle(page);
        await expectSurfaceContent(page, name, expected);
        contentLength = ((await page.locator("#main-content").textContent()) ?? "").trim().length;
    } catch (cause) {
        error = cause instanceof Error ? cause.message : String(cause);
    } finally {
        page.off("console", onConsole);
        page.off("requestfailed", onFailed);
    }
    const fileName = `${String(surfaces.findIndex((item) => item.name === name) + 1).padStart(2, "0")}-${name}.png`;
    const screenshot = path.join(SHOTS_DIR, fileName);
    await page.screenshot({ path: screenshot, fullPage: true });
    if (
        name.startsWith("entry-") ||
        name === "login" ||
        name === "register" ||
        name === "not-found"
    ) {
        // entry screenshots are named by the entry test, not by the authenticated list.
    }
    return {
        name,
        path: route,
        title: await page.title(),
        expected,
        contentLength,
        error,
        consoleErrors,
        requestFailures,
        screenshot,
    };
}

test.describe("task-1751 newcomer walkthrough", () => {
    test.use({ viewport: { width: 1440, height: 900 } });

    test("entry surfaces", async ({ page }) => {
        // timeout-exempt: three entry routes plus full-page screenshots in a headed browser
        test.setTimeout(60_000);
        mkdirSync(SHOTS_DIR, { recursive: true });
        const results: SurfaceResult[] = [];
        for (const [name, route, expected] of [
            ["login", "/login", ["登录", "邮箱/用户名"]],
            ["register", "/register", ["注册", "用户名"]],
            ["not-found", "/definitely-not-a-route", ["工作台"]],
        ] as const) {
            const consoleErrors: string[] = [];
            const requestFailures: string[] = [];
            const onConsole = (message: { type: () => string; text: () => string }) => {
                if (message.type() === "error") consoleErrors.push(message.text());
            };
            page.on("console", onConsole);
            let error: string | null = null;
            let contentLength = 0;
            try {
                await page.goto(route, { waitUntil: "domcontentloaded" });
                await settle(page);
                await expectEntryContent(page, name, expected);
                contentLength = ((await page.locator("main").textContent()) ?? "").trim().length;
            } catch (cause) {
                error = cause instanceof Error ? cause.message : String(cause);
            } finally {
                page.off("console", onConsole);
            }
            const screenshot = path.join(SHOTS_DIR, `00-${name}.png`);
            await page.screenshot({ path: screenshot, fullPage: true });
            results.push({
                name,
                path: route,
                title: await page.title(),
                expected,
                contentLength,
                error,
                consoleErrors,
                requestFailures,
                screenshot,
            });
        }
        writeFileSync(
            path.join(WALK_DIR, "entry-surfaces.json"),
            JSON.stringify({ results }, null, 2),
        );
        mkdirSync(EVIDENCE_ROOT, { recursive: true });
        writeFileSync(
            path.join(EVIDENCE_ROOT, "entry-surfaces.json"),
            JSON.stringify({ results }, null, 2),
        );
        expect(results.filter((item) => item.error)).toEqual([]);
        expect(results.filter((item) => item.contentLength === 0)).toEqual([]);
    });

    test("authenticated surfaces", async ({ page }) => {
        // timeout-exempt: 20+ authenticated surfaces captured serially in one headed run
        test.setTimeout(60_000);
        mkdirSync(SHOTS_DIR, { recursive: true });
        await installWalkthroughFixtures(page);
        const results: SurfaceResult[] = [];
        for (const surface of surfaces) {
            const result = await walk(page, surface.name, surface.path, surface.expected);
            results.push(result);
        }
        writeFileSync(
            path.join(WALK_DIR, "authenticated-surfaces.json"),
            JSON.stringify(
                {
                    workspaceId: WORKSPACE_ID,
                    sessionId: SESSION_ID,
                    viewport: page.viewportSize(),
                    results,
                },
                null,
                2,
            ),
        );
        mkdirSync(EVIDENCE_ROOT, { recursive: true });
        writeFileSync(
            path.join(EVIDENCE_ROOT, "authenticated-surfaces.json"),
            JSON.stringify(
                {
                    workspaceId: WORKSPACE_ID,
                    sessionId: SESSION_ID,
                    viewport: page.viewportSize(),
                    results,
                },
                null,
                2,
            ),
        );
        expect(results.filter((item) => item.error)).toEqual([]);
        expect(results.filter((item) => item.contentLength === 0)).toEqual([]);
        expect(results.filter((item) => item.consoleErrors.length > 0)).toEqual([]);
        expect(results.filter((item) => item.requestFailures.length > 0)).toEqual([]);
        expect(results.filter((item) => item.expected.length === 0)).toEqual([]);
    });

    test("key controls and navigation", async ({ page }) => {
        // timeout-exempt: keyboard and pointer control sweep plus screenshots in a headed run
        test.setTimeout(60_000);
        mkdirSync(SHOTS_DIR, { recursive: true });
        await installWalkthroughFixtures(page);
        const log: ClickRecorder = { clicks: [] };

        await page.goto(`/workbench/${WORKSPACE_ID}/tasks`, { waitUntil: "domcontentloaded" });
        await settle(page);
        await expectSurfaceContent(page, "key-controls: tasks", ["新手走查任务", "新建任务"]);
        await withClickLog(page, log, "workspace: 新建任务", async () => {
            await expectVisible(page, "workspace-task-create");
            await page.getByTestId("workspace-task-create").click();
            await expectVisible(page, "workspace-task-composer");
            await expectVisible(page, "workspace-task-subject");
        });

        await page.goto(`/workbench/${WORKSPACE_ID}`, { waitUntil: "domcontentloaded" });
        await settle(page);
        await expectSurfaceContent(page, "key-controls: workbench", ["工作台"]);
        await withClickLog(page, log, "workspace: 新建会话", async () => {
            await page.getByTestId("workspace-create-session").click();
            await expect(
                page
                    .getByTestId("workspace-agent-principal-select")
                    .or(page.getByTestId("workspace-agent-picker-empty")),
            ).toBeVisible({ timeout: 8_000 });
        });

        await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`, {
            waitUntil: "domcontentloaded",
        });
        await settle(page);
        await expectSurfaceContent(page, "key-controls: session", ["新手会话", "会话"]);
        await withClickLog(page, log, "session: 发送消息", async () => {
            await page.getByTestId("chat-input").fill("走查消息");
            await page.getByTestId("chat-input").press("Enter");
            await expect(page.getByTestId("chat-input")).toHaveValue("");
        });

        await page.goto("/calendar", { waitUntil: "domcontentloaded" });
        await settle(page);
        await expectSurfaceContent(page, "key-controls: calendar", ["新手走查日程", "日历"]);
        await withClickLog(page, log, "calendar: 新建日程", async () => {
            await expectVisible(page, "calendar-add");
            await page.getByTestId("calendar-add").click();
            await expectVisible(page, "calendar-event-form");
        });

        await page.goto("/settings/instance/model-config", {
            waitUntil: "domcontentloaded",
        });
        await settle(page);
        await expectSurfaceContent(page, "key-controls: settings", ["模型", "设置"]);
        await withClickLog(page, log, "settings: 保存/刷新", async () => {
            const saveButton = page
                .getByRole("button")
                .filter({ hasText: /保存|save/i })
                .first();
            if (await saveButton.isVisible().catch(() => false)) {
                await saveButton.click();
                await expect(page.getByTestId("settings-domain-view")).toBeVisible();
            }
            await expect(page.getByTestId("settings-domain-view")).toBeVisible();
        });

        for (const [label, routePath, expected] of [
            ["global resources: 资源", "/resources", ["资源"]],
            ["global resources: 技能", "/resources/skills", ["技能"]],
            ["global resources: 凭据", "/resources/credentials", ["凭据"]],
            ["global resources: MCP", "/resources/mcp", ["MCP"]],
        ] as const) {
            await page.goto(routePath, { waitUntil: "domcontentloaded" });
            await settle(page);
            await expectSurfaceContent(page, `key-controls: ${label}`, expected);
            await withClickLog(page, log, label, async () => {
                await expect(page.locator("#main-content")).toBeVisible();
            });
        }

        await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`, {
            waitUntil: "domcontentloaded",
        });
        await settle(page);
        const expand = page.getByTestId("sidebar-expand");
        await withClickLog(page, log, "navigation: 双折叠后展开", async () => {
            if (await expand.isVisible().catch(() => false)) {
                await expand.click();
            } else {
                const collapse = page.getByTestId("sidebar-collapse");
                if (await collapse.isVisible().catch(() => false)) {
                    await collapse.click();
                }
                await expect(page.getByTestId("sidebar-collapsed-strip")).toBeVisible();
                await page.getByTestId("sidebar-expand").click();
            }
            await expect(page.getByTestId("sidebar")).toBeVisible();
            await expect(page.getByTestId("sidebar-rail")).toBeVisible();
        });

        mkdirSync(EVIDENCE_ROOT, { recursive: true });
        writeFileSync(
            path.join(EVIDENCE_ROOT, "click-log.json"),
            JSON.stringify(
                {
                    workspaceId: WORKSPACE_ID,
                    sessionId: SESSION_ID,
                    clicks: log.clicks,
                },
                null,
                2,
            ),
        );
        expect(log.clicks.filter((item) => item.result === "fail")).toEqual([]);
    });
});
