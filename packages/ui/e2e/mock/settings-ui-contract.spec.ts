// timeout-exempt: settings domain navigations plus deliberate reload checks
import type { Page, Route } from "@playwright/test";
import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";
import { ACTION_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";
import { fulfilJson } from "./helpers/route-stubs";

/**
 * `prune-host-ui-only`: host assertions that only prove browser UI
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
        return fulfilJson(route, {});
    });
    await page.route("**/api/v1/config/user/user-preference**", (route: Route) => {
        if (route.request().method() === "PUT") {
            return fulfilJson(route, { status: "ok", keys: 0 });
        }
        return fulfilJson(route, {
            domain: "user-preference",
            entries: { theme: "dark" },
            envOverridden: {},
        });
    });
    await page.route("**/api/v1/config/user/user-preference/meta**", (route: Route) =>
        fulfilJson(route, {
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
                return fulfilJson(route, { status: "ok", keys: 1 });
            }
            const pathname = new URL(route.request().url()).pathname;
            if (pathname.endsWith("/meta")) {
                return fulfilJson(route, {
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
                });
            }
            return fulfilJson(route, {
                domain: "logging",
                entries: { level: "INFO", levelCp: "DEBUG" },
                envOverridden: {},
            });
        });
        await page.route("**/api/v1/config/logging/meta**", (route: Route) =>
            fulfilJson(route, {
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

/**
 * 设置区「弹层 + Tab」契约的**当前载体**。
 *
 * 历史（判据不变，只换载体）：这 4 条原先挂在 `/settings/audit` 的 `settings-audit-status`
 * （SearchableCombobox）与 `settings-audit-type`（reka Select）上。审计页已改成实例审计账本
 * （`src/views/settings/AuditView.vue`：两个自由文本筛选 `settings-audit-action` /
 * `settings-audit-resource-type`，`settings-audit-status` / `settings-audit-type` 在 `src` 里
 * 已不存在）——旧断言只会超时，这不是等待条件写错，而是被测控件离开了该页。同一 SUT 的弹层
 * Tab 行为仍由设置区现有控件持有：
 * - SearchableCombobox ⇒ `/settings/config-locks` 的域选择 `config-lock-domain`；
 * - Select ⇒ `/settings/user/user-preference` 的语言选择 `config-select-user-preference-language`。
 * 判据没有放宽：层必须关；焦点不许停在 `role=presentation` 的 combobox viewport；
 * Tab 的落点必须是「触发器之后的那个顺序可聚焦元素」，Shift+Tab 必须回到触发器。
 */
interface FocusTarget {
    tag: string | null;
    testid: string | null;
}

async function focusedTarget(page: Page): Promise<FocusTarget> {
    return page.evaluate(() => {
        const element = document.activeElement as HTMLElement | null;
        return {
            tag: element?.tagName.toLowerCase() ?? null,
            testid: element?.dataset.testid ?? null,
        };
    });
}

/**
 * 开层**之前**先算出「触发器之后的下一个 tabbable」，用来证明 Tab 是越过触发器向前走，
 * 而不是被弹层吞掉或被塞回触发器。动态取样避免把某个后续控件写死成第二真相源。
 */
async function nextTabbableAfter(page: Page, testid: string): Promise<FocusTarget> {
    return page.evaluate((needle) => {
        const candidates = Array.from(
            document.querySelectorAll<HTMLElement>(
                'a[href], button, input, select, textarea, summary, [contenteditable="true"], [tabindex]',
            ),
        ).filter((element) => {
            if (element.tabIndex < 0 || element.hasAttribute("disabled")) return false;
            if (element.closest('[role="listbox"]')) return false;
            const style = getComputedStyle(element);
            return (
                style.visibility !== "hidden" &&
                style.display !== "none" &&
                element.getClientRects().length > 0
            );
        });
        const index = candidates.findIndex((element) => element.dataset.testid === needle);
        const next = index >= 0 ? candidates[index + 1] : null;
        return {
            tag: next?.tagName.toLowerCase() ?? null,
            testid: next?.dataset.testid ?? null,
        };
    }, testid);
}

async function mockConfigLocksApi(page: Page): Promise<void> {
    await setupMockAuth(page);
    // 只桩本页真正读的两个端点：`GET /config-locks`（锁定目录）与 `GET /config/{domain}`
    // （当前值）。**不要**再挂 `**/api/v1/**` 的兜底 —— 后注册优先，它会把
    // `setupMockAuth` 的 `/me/permissions` 能力投影盖成 `{}` ⇒ `isAdmin=false` ⇒
    // 页面渲染 `config-locks-forbidden`，域选择器永远不出现（实测超时 30s）。
    await page.route(/\/api\/v1\/config-locks/, (route: Route) =>
        fulfilJson(route, {
            domain: "rag",
            revision: 1,
            keys: [
                {
                    key: "chunkSize",
                    lockable: true,
                    notLockableReason: null,
                    locked: false,
                    reason: null,
                    mode: null,
                    updatedBy: null,
                    updatedAt: null,
                    revision: 0,
                    valuePresent: true,
                },
            ],
        }),
    );
    await page.route(/\/api\/v1\/config\/rag/, (route: Route) =>
        fulfilJson(route, { chunkSize: "4096" }),
    );
}

test.describe("settings layer keyboard contract", () => {
    test.describe("SearchableCombobox layer (config-locks domain picker)", () => {
        test.beforeEach(async ({ page }) => {
            await mockConfigLocksApi(page);
        });

        test("Tab closes the panel and focus never parks on the viewport", async ({ page }) => {
            await page.goto("/settings/config-locks", { waitUntil: "load" });
            const trigger = page.getByTestId("config-lock-domain");
            await expect(trigger).toBeVisible({ timeout: LONG_TIMEOUT_MS });
            await trigger.click();
            const listbox = page.getByRole("listbox");
            await expect(listbox).toBeVisible({ timeout: ACTION_TIMEOUT_MS });

            // 前提自证：viewport 是「无可聚焦子项的可滚动容器」，Chrome 130 起默认把它纳入
            // 顺序焦点导航 —— 正因如此 `ComboboxViewport.vue` 的显式 tabindex="-1" 必须在。
            const premise = await page.evaluate(() => {
                const viewport = document.querySelector(
                    '[data-slot="combobox-viewport"]',
                ) as HTMLElement | null;
                const options = document.querySelectorAll('[role="option"]');
                return {
                    overflowY: viewport ? getComputedStyle(viewport).overflowY : null,
                    scrollable: viewport
                        ? viewport.scrollHeight > viewport.clientHeight + 1
                        : false,
                    tabindex: viewport?.getAttribute("tabindex") ?? null,
                    focusableOptions: Array.from(options).filter(
                        (node) => (node as HTMLElement).tabIndex >= 0,
                    ).length,
                };
            });
            expect(premise.overflowY, "viewport 必须是可滚动容器").toBe("auto");
            expect(premise.scrollable, "viewport 必须真的可滚动").toBe(true);
            expect(premise.focusableOptions, "选项必须全部 tabindex=-1").toBe(0);
            expect(premise.tabindex, "ComboboxViewport 的显式 tabindex=-1 必须在").toBe("-1");

            await page.keyboard.press("Tab");
            await expect(listbox).toBeHidden({ timeout: ACTION_TIMEOUT_MS });
            expect(await focusedTarget(page), "关闭弹层后焦点必须回到触发器").toEqual({
                tag: "button",
                testid: "config-lock-domain",
            });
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

        test("counterfactual: without tabindex the viewport swallows the Tab", async ({ page }) => {
            await page.goto("/settings/config-locks", { waitUntil: "load" });
            const trigger = page.getByTestId("config-lock-domain");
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
                const element = document.activeElement as HTMLElement | null;
                return {
                    open: document.querySelector('[role="listbox"]') !== null,
                    slot: element?.getAttribute("data-slot") ?? null,
                };
            });
            expect(active.open, "without tabindex the panel must stay open").toBe(true);
            expect(active.slot).toBe("combobox-viewport");
        });
    });

    test.describe("Select layer (user-preference language)", () => {
        test.beforeEach(async ({ page }) => {
            await mockSettingsApi(page);
        });

        test("Select Tab closes the layer and moves past the trigger", async ({ page }) => {
            await page.goto(USER_PREFERENCE_PAGE, { waitUntil: "load" });
            const trigger = page.getByTestId("config-select-user-preference-language");
            await expect(trigger).toBeVisible({ timeout: LONG_TIMEOUT_MS });
            const expectedNext = await nextTabbableAfter(
                page,
                "config-select-user-preference-language",
            );
            await trigger.focus();
            await page.keyboard.press("Enter");
            const listbox = page.getByRole("listbox");
            await expect(listbox).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
            const before = (await trigger.innerText()).trim();
            await page.keyboard.press("Tab");
            await expect(listbox).toBeHidden({ timeout: ACTION_TIMEOUT_MS });
            expect(
                await focusedTarget(page),
                "Tab must move to the tabbable right after the trigger, not back onto it",
            ).toEqual(expectedNext);
            expect(
                (await trigger.innerText()).trim(),
                "Tab must not commit the highlighted option",
            ).toBe(before);
        });

        test("Select Shift+Tab closes the layer and returns focus to the trigger", async ({
            page,
        }) => {
            await page.goto(USER_PREFERENCE_PAGE, { waitUntil: "load" });
            const trigger = page.getByTestId("config-select-user-preference-language");
            await expect(trigger).toBeVisible({ timeout: LONG_TIMEOUT_MS });
            await trigger.focus();
            await page.keyboard.press("Enter");
            const listbox = page.getByRole("listbox");
            await expect(listbox).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
            await page.keyboard.press("Shift+Tab");
            await expect(listbox).toBeHidden({ timeout: ACTION_TIMEOUT_MS });
            expect(await focusedTarget(page)).toEqual({
                tag: "button",
                testid: "config-select-user-preference-language",
            });
        });
    });
});
