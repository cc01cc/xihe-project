// timeout-exempt: settings domain navigations plus deliberate reload checks
import type { Page, Route } from "@playwright/test";
import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";
import { ACTION_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

/**
 * task-2166 `prune-host-ui-only`: host assertions that only prove browser UI
 * state (i18n persistence, keyboard focus, unsaved-leave policy and mobile
 * layout) now run on the mock lane. The real lane keeps `ui-health.spec.ts`
 * as the stack health smoke.
 */
test.use({
    mockAllow: [
        ...DEFAULT_MOCK_ALLOW,
        // Two tests reload with a live draft on purpose and accept the
        // beforeunload dialog; the browser reports ERR_ABORTED for the
        // cancelled in-flight navigation.
        String.raw`net::ERR_ABORTED`,
    ],
});

const USER_PREFERENCE_PAGE = "/settings/user/user-preference";
const DOMAIN_PAGE = "/settings/user/model-config";
const LANGUAGE_KEY = "xihe-language";
const EN_MODEL_CONFIG_TITLE = "Model configuration";

async function mockSettingsApi(page: Page): Promise<void> {
    await setupMockAuth(page);
    await page.route("**/api/v1/**", (route: Route) => {
        if (route.request().method() !== "GET") return route.fallback();
        return route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({}),
        });
    });
    await page.route("**/api/v1/config/user/user-preference**", (route: Route) => {
        if (route.request().method() === "PUT") {
            return route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ status: "ok", keys: 0 }),
            });
        }
        return route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                domain: "user-preference",
                entries: { theme: "dark" },
                envOverridden: {},
            }),
        });
    });
    await page.route("**/api/v1/config/user/user-preference/meta**", (route: Route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                domain: "user-preference",
                layer: "user",
                keys: [
                    {
                        key: "theme",
                        source: "user",
                        locked: false,
                        writable: true,
                        reason: null,
                        instanceEligible: true,
                        defaultPresent: false,
                        overridable: true,
                    },
                    {
                        key: "language",
                        source: "user",
                        locked: false,
                        writable: true,
                        reason: null,
                        instanceEligible: true,
                        defaultPresent: false,
                        overridable: true,
                    },
                ],
            }),
        }),
    );
}

async function htmlLang(page: Page): Promise<string> {
    return page.evaluate(() => document.documentElement.lang);
}

async function persistedLanguage(page: Page): Promise<string | null> {
    return page.evaluate((key) => localStorage.getItem(key), LANGUAGE_KEY);
}

async function expectLanguageApplied(page: Page, locale: string): Promise<void> {
    await expect(page.getByTestId("settings-nav-domain-user-model-config")).toHaveText(
        locale === "en" ? EN_MODEL_CONFIG_TITLE : "模型配置",
        { timeout: LONG_TIMEOUT_MS },
    );
}

async function switchLanguage(page: Page, optionIndex: number, target: string): Promise<void> {
    await page.goto(USER_PREFERENCE_PAGE, { waitUntil: "load" });
    await page.getByTestId("config-select-user-preference-language").click();
    await page.getByRole("option").nth(optionIndex).click();
    await page.getByTestId("config-save-user-preference").click();
    await expect.poll(() => htmlLang(page), { timeout: LONG_TIMEOUT_MS }).toBe(target);
    await expect.poll(() => persistedLanguage(page), { timeout: LONG_TIMEOUT_MS }).toBe(target);
}

test.describe("PLAN-0602 language switch on mock lane", () => {
    test.beforeEach(async ({ page }) => {
        await mockSettingsApi(page);
    });

    test("fresh boot stays zh-Hans and switching back from English restores it", async ({
        page,
    }) => {
        await page.goto(USER_PREFERENCE_PAGE, { waitUntil: "load" });
        await expect(page.getByTestId("config-select-user-preference-language")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        expect(["zh-CN", "zh-Hans"]).toContain(await htmlLang(page));
        expect(["zh-CN", "zh-Hans", null]).toContain(await persistedLanguage(page));
        await switchLanguage(page, 1, "en");
        await page.goto(DOMAIN_PAGE, { waitUntil: "load" });
        await expectLanguageApplied(page, "en");
        await switchLanguage(page, 0, "zh-Hans");
        expect(await htmlLang(page)).toBe("zh-Hans");
        expect(await persistedLanguage(page)).toBe("zh-Hans");
    });

    test("switching to English persists the raw locale and a second tab inherits it", async ({
        page,
        context,
    }) => {
        await switchLanguage(page, 1, "en");
        expect(await htmlLang(page)).toBe("en");
        const stored = await persistedLanguage(page);
        expect(stored, "persisted value must be the raw locale, not JSON-quoted").toBe("en");
        expect(stored).not.toBe('"en"');
        await page.goto(DOMAIN_PAGE, { waitUntil: "load" });
        await expectLanguageApplied(page, "en");
        const secondTab = await context.newPage();
        await secondTab.goto(`${await page.evaluate(() => window.location.origin)}${DOMAIN_PAGE}`, {
            waitUntil: "load",
        });
        await expectLanguageApplied(secondTab, "en");
        expect(await htmlLang(secondTab)).toBe("en");
        await secondTab.close();
    });

    test("reload boots straight into English without a zh-Hans flash", async ({ page }) => {
        await switchLanguage(page, 1, "en");
        await page.goto(DOMAIN_PAGE, { waitUntil: "load" });
        await page.addInitScript(() => {
            const seen: Array<{ lang: string; appChildren: number }> = [];
            const record = () => {
                const root = document.documentElement;
                if (!root) return;
                seen.push({
                    lang: root.lang,
                    appChildren: document.getElementById("app")?.childElementCount ?? -1,
                });
            };
            (
                window as unknown as { __langTrace: Array<{ lang: string; appChildren: number }> }
            ).__langTrace = seen;
            record();
            new MutationObserver(record).observe(document, {
                subtree: true,
                childList: true,
                attributes: true,
                attributeFilter: ["lang"],
            });
            document.addEventListener("DOMContentLoaded", record, { once: true });
        });
        await page.reload({ waitUntil: "load" });
        await expectLanguageApplied(page, "en");
        const trace = await page.evaluate(
            () =>
                (
                    window as unknown as {
                        __langTrace: Array<{ lang: string; appChildren: number }>;
                    }
                ).__langTrace,
        );
        const firstEnglish = trace.findIndex((entry) => entry.lang === "en");
        expect(trace.length, "the lang trace must be recorded").toBeGreaterThan(0);
        expect(firstEnglish, `en never applied: ${JSON.stringify(trace)}`).toBeGreaterThanOrEqual(
            0,
        );
        expect(
            trace[firstEnglish].appChildren,
            "en must be applied before Vue mounts",
        ).toBeLessThanOrEqual(0);
        expect(trace[trace.length - 1].lang).toBe("en");
        expect(
            trace.filter((entry) => entry.appChildren > 0 && entry.lang !== "en"),
            `lang regressed after mount: ${JSON.stringify(trace)}`,
        ).toEqual([]);
    });

    test("an unsupported hand-written locale falls back to Chinese and is cleaned", async ({
        page,
    }) => {
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111", {
            waitUntil: "load",
        });
        await page.evaluate((key) => localStorage.setItem(key, "fr-FR"), LANGUAGE_KEY);
        await page.reload({ waitUntil: "load" });
        await page.goto(USER_PREFERENCE_PAGE, { waitUntil: "load" });
        await expect(page.getByTestId("config-select-user-preference-language")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        expect(["zh-CN", "zh-Hans"]).toContain(await htmlLang(page));
        expect(
            ["zh-CN", "zh-Hans"],
            "invalid value must be rewritten to a supported Chinese locale",
        ).toContain(await persistedLanguage(page));
    });

    test("language switching stays usable at 390px without horizontal overflow", async ({
        page,
    }) => {
        await page.setViewportSize({ width: 390, height: 844 });
        await page.goto(USER_PREFERENCE_PAGE, { waitUntil: "load" });
        const langSelect = page.getByTestId("config-select-user-preference-language");
        await expect(langSelect).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        const overflow = await page.evaluate(
            () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
        );
        expect(overflow, "no horizontal overflow at 390px").toBeLessThanOrEqual(0);
        await switchLanguage(page, 1, "en");
        await page.goto(DOMAIN_PAGE, { waitUntil: "load" });
        await expectLanguageApplied(page, "en");
    });
});

test.describe("settings keyboard and unsaved-leave contract", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await page.route("**/api/v1/config/**", (route: Route) => {
            if (route.request().method() === "PUT") {
                return route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({ status: "ok", keys: 1 }),
                });
            }
            const pathname = new URL(route.request().url()).pathname;
            if (pathname.endsWith("/meta")) {
                return route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({
                        domain: "logging",
                        layer: "instance",
                        keys: [
                            {
                                key: "level",
                                source: "instance",
                                locked: false,
                                writable: true,
                                reason: null,
                                instanceEligible: true,
                                defaultPresent: false,
                                overridable: true,
                            },
                            {
                                key: "levelCp",
                                source: "instance",
                                locked: false,
                                writable: true,
                                reason: null,
                                instanceEligible: true,
                                defaultPresent: false,
                                overridable: true,
                            },
                        ],
                    }),
                });
            }
            return route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    domain: "logging",
                    entries: { level: "INFO", levelCp: "DEBUG" },
                    envOverridden: {},
                }),
            });
        });
        await page.route("**/api/v1/config/logging/meta**", (route: Route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    domain: "logging",
                    layer: "instance",
                    keys: [
                        {
                            key: "level",
                            source: "instance",
                            locked: false,
                            writable: true,
                            reason: null,
                            instanceEligible: true,
                            defaultPresent: false,
                            overridable: true,
                        },
                        {
                            key: "levelCp",
                            source: "instance",
                            locked: false,
                            writable: true,
                            reason: null,
                            instanceEligible: true,
                            defaultPresent: false,
                            overridable: true,
                        },
                    ],
                }),
            }),
        );
    });

    test("settings domain page renders its title and layer landmarks", async ({ page }) => {
        await page.goto("/settings/instance/logging", { waitUntil: "load" });
        await expect(page.getByTestId("settings-layer-header")).toBeVisible();
        await expect(page.getByTestId("settings-domain-title")).toHaveText("日志设置");
        await expect(page.getByTestId("config-domain-logging")).toBeVisible();
    });

    test("without a draft route navigation is not intercepted", async ({ page }) => {
        await page.goto("/settings/instance/logging", { waitUntil: "load" });
        await page.getByTestId("settings-nav-domain-instance-model-config").click();
        await expect(page).toHaveURL(/\/settings\/instance\/model-config$/);
        await expect(page.getByTestId("settings-leave-confirm")).toHaveCount(0);
    });
});

test.describe("audit keyboard layer behaviour", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await page.route("**/api/v1/audit/entries**", (route: Route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    entries: [
                        {
                            id: "inv-tab",
                            type: "mcp_invocation",
                            sessionId: "session-1",
                            workspaceId: "11111111-1111-4111-8111-111111111111",
                            runId: "run-tab",
                            status: "completed",
                            summary: "write_file",
                            source: "agent",
                            errorCode: null,
                            scope: null,
                            cancelReason: null,
                            toolCallId: "call-tab",
                            approvalRequestId: null,
                            terminalOutcome: null,
                            createdAt: "2026-12-09T00:00:00.000Z",
                            startedAt: "2026-12-09T00:00:00.000Z",
                            finishedAt: "2026-12-09T00:00:00.100Z",
                            policy: null,
                        },
                    ],
                    page: 0,
                    size: 20,
                    totalElements: 1,
                    totalPages: 1,
                }),
            }),
        );
    });

    test("combobox Tab closes the panel and focus never parks on the viewport", async ({
        page,
    }) => {
        await page.goto("/settings/audit", { waitUntil: "load" });
        const trigger = page.getByTestId("settings-audit-status");
        await expect(trigger).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await trigger.click();
        const listbox = page.getByRole("listbox");
        await expect(listbox).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
        await page.keyboard.press("Tab");
        await expect(listbox).toBeHidden({ timeout: ACTION_TIMEOUT_MS });
        const active = await page.evaluate(() => {
            const el = document.activeElement as HTMLElement | null;
            return { tag: el?.tagName.toLowerCase() ?? null, testid: el?.dataset.testid ?? null };
        });
        expect(active).toEqual({ tag: "button", testid: "settings-audit-status" });
        await page.keyboard.press("Tab");
        expect(
            await page.evaluate(
                () =>
                    (document.activeElement as HTMLElement | null)?.getAttribute("data-slot") ??
                    null,
            ),
            "focus must not park on the combobox viewport",
        ).not.toBe("combobox-viewport");
    });

    test("counterfactual: without tabindex the viewport swallows the Tab", async ({
        page,
    }) => {
        await page.goto("/settings/audit", { waitUntil: "load" });
        const trigger = page.getByTestId("settings-audit-status");
        await expect(trigger).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await trigger.click();
        const listbox = page.getByRole("listbox");
        await expect(listbox).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
        const stripped = await page.evaluate(() => {
            const viewport = document.querySelector(
                '[data-slot="combobox-viewport"]',
            ) as HTMLElement | null;
            if (!viewport) throw new Error("combobox-viewport missing");
            const before = viewport.getAttribute("tabindex");
            viewport.removeAttribute("tabindex");
            return { before, after: viewport.getAttribute("tabindex") };
        });
        expect(stripped.before).toBe("-1");
        expect(stripped.after).toBeNull();
        await page.keyboard.press("Tab");
        const active = await page.evaluate(() => {
            const el = document.activeElement as HTMLElement | null;
            return {
                open: document.querySelector('[role="listbox"]') !== null,
                slot: el?.getAttribute("data-slot") ?? null,
            };
        });
        expect(active.open, "without tabindex the panel must stay open").toBe(true);
        expect(active.slot).toBe("combobox-viewport");
    });

    test("Select Tab closes the layer and moves past the trigger", async ({ page }) => {
        await page.goto("/settings/audit", { waitUntil: "load" });
        const trigger = page.getByTestId("settings-audit-type");
        await expect(trigger).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await trigger.focus();
        await page.keyboard.press("Enter");
        const listbox = page.getByRole("listbox");
        await expect(listbox).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
        const before = (await trigger.innerText()).trim();
        await page.keyboard.press("Tab");
        await expect(listbox).toBeHidden({ timeout: ACTION_TIMEOUT_MS });
        expect(
            await page.evaluate(
                () => (document.activeElement as HTMLElement | null)?.dataset.testid ?? null,
            ),
        ).toBe("settings-audit-status");
        expect((await trigger.innerText()).trim()).toBe(before);
    });

    test("Select Shift+Tab closes the layer and returns focus to the trigger", async ({
        page,
    }) => {
        await page.goto("/settings/audit", { waitUntil: "load" });
        const trigger = page.getByTestId("settings-audit-type");
        await trigger.focus();
        await page.keyboard.press("Enter");
        const listbox = page.getByRole("listbox");
        await expect(listbox).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
        await page.keyboard.press("Shift+Tab");
        await expect(listbox).toBeHidden({ timeout: ACTION_TIMEOUT_MS });
        expect(
            await page.evaluate(
                () => (document.activeElement as HTMLElement | null)?.dataset.testid ?? null,
            ),
        ).toBe("settings-audit-type");
    });
});

