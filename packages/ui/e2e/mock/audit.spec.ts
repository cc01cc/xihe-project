// timeout-exempt: 无长步骤；保留豁免注释只为与本车道其余 spec 一致
import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import type { Page } from "@playwright/test";
import { setupMockAuth } from "./helpers/auth";
import { fulfilJson } from "./helpers/route-stubs";
import { ACTION_TIMEOUT_MS } from "../timeouts";

/**
 * 实例审计页（`/settings/audit`）→ `GET /api/v1/audit/instance`（`auditInstance` store）。
 *
 * <p>这一页与"四域审计视图"（session / workspace / mcp / approval，`/audit/entries`）是两条
 * 不同的面：本页只读 `audit_logs`（无工作区）+ `config_audit` 的 instance 层，筛选是**自由文本
 * 精确匹配**（action / resourceType），因此这里的断言只围绕这条契约，不掺四域语义。</p>
 *
 * <p>错误面用例故意让端点回 503：逐条放行该端点的 >=400 通道与它的日志输出，其余通道不放行。</p>
 */
test.use({
    mockAllow: [
        ...DEFAULT_MOCK_ALLOW,
        String.raw`/audit/instance`,
        String.raw`Failed to load the instance audit ledger`,
    ],
});

const BASE_ENTRIES = [
    {
        entryType: "audit_log" as const,
        id: "aud-1",
        action: "auth.login",
        resourceType: "user",
        resourceId: "u1",
        actorUserId: "u1",
        createdAt: "2026-12-14T08:00:00Z",
        environment: null,
        layer: null,
        domain: null,
        configKey: null,
        detail: "succeeded",
        source: "audit_logs" as const,
        requestId: "req-1",
    },
    {
        entryType: "config_audit" as const,
        id: "cfg-1",
        action: "config.write",
        resourceType: "config",
        resourceId: null,
        actorUserId: "u1",
        createdAt: "2026-12-14T09:30:00Z",
        environment: "instance",
        layer: "instance",
        domain: "provider",
        configKey: "allowLoopback",
        detail: null,
        source: "config_audit" as const,
        requestId: null,
    },
];

interface AuditStubOptions {
    /** 空数据：分页字段仍要按契约回填，不是 0。 */
    empty?: boolean;
    /** 让列表端点先失败（错误面用例），`recover()` 后恢复。 */
    failing?: boolean;
    totalPages?: number;
}

async function installAuditStubs(page: Page, options: AuditStubOptions = {}) {
    const listRequests: string[] = [];
    let failing = options.failing ?? false;
    let empty = options.empty ?? false;
    const totalPages = options.totalPages ?? 1;

    await page.route("**/api/v1/audit/instance*", async (route) => {
        listRequests.push(route.request().url());
        if (failing) {
            await route.fulfill({
                status: 503,
                contentType: "application/problem+json",
                body: JSON.stringify({
                    code: "AUDIT_UNAVAILABLE",
                    detail: "Audit backend unavailable",
                    status: 503,
                }),
            });
            return;
        }
        const url = new URL(route.request().url()),
            pageNo = Number(url.searchParams.get("page") ?? 0),
            size = Number(url.searchParams.get("size") ?? 20);
        const entries = empty
            ? []
            : pageNo === 0
              ? BASE_ENTRIES
              : [{ ...BASE_ENTRIES[0], id: "aud-2", action: "auth.logout" }];
        await fulfilJson(route, {
            entries,
            page: pageNo,
            size,
            totalElements: empty ? 0 : totalPages * 2,
            totalPages: empty ? 0 : totalPages,
        });
    });

    return {
        listRequests,
        recover() {
            failing = false;
        },
        becomeEmpty() {
            empty = true;
        },
    };
}

async function openAuditPage(page: Page): Promise<void> {
    // 默认夹具就是实例管理员（`CAPABILITY_PRESETS.instanceAdmin`），本页可见性 `cap:instance:admin` 满足。
    await setupMockAuth(page);
}

test.describe("实例审计页（/settings/audit）", () => {
    test("lists ledger entries and shows the selected entry's trace", async ({ page }) => {
        await openAuditPage(page);
        // 桩要在 setupMockAuth 之后注册（LIFO：后注册者优先，否则被 404 兜底吞掉）。
        const stubs = await installAuditStubs(page);
        await page.goto("/settings/audit");

        await expect(page.getByTestId("settings-audit-heading")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        expect(stubs.listRequests).toHaveLength(1);
        expect(new URL(stubs.listRequests[0]!).searchParams.get("page")).toBe("0");
        await expect(page.getByTestId("settings-audit-entry-aud-1")).toBeVisible();
        await expect(page.getByTestId("settings-audit-entry-cfg-1")).toBeVisible();
        await expect(page.getByTestId("settings-audit-no-selection")).toBeVisible();

        // 选中审计日志：来源、请求 id、redacted detail 都从票据来，不在前端拼。
        await page.getByTestId("settings-audit-entry-aud-1").click();
        await expect(page.getByTestId("settings-audit-no-selection")).toBeHidden();
        await expect(page.getByTestId("settings-audit-entry-aud-1")).toHaveAttribute(
            "data-active",
            "true",
        );
        const trace = page.getByTestId("audit-view");
        await expect(trace).toContainText("audit_logs");
        await expect(trace).toContainText("req-1");
        await expect(trace).toContainText("succeeded");

        // 配置审计行额外给出 instance 层的环境/域/键三元组。
        await page.getByTestId("settings-audit-entry-cfg-1").click();
        await expect(trace).toContainText("instance / provider / allowLoopback");
    });

    test("filters by action and resource type, and refuses an over-long filter locally", async ({
        page,
    }) => {
        await openAuditPage(page);
        const stubs = await installAuditStubs(page);
        await page.goto("/settings/audit");
        await expect(page.getByTestId("settings-audit-entry-aud-1")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });

        const actionFilter = page.getByTestId("settings-audit-action");
        await actionFilter.fill("auth.login");
        await actionFilter.blur();
        await expect
            .poll(() => new URL(stubs.listRequests.at(-1)!).searchParams.get("action"))
            .toBe("auth.login");

        const resourceTypeFilter = page.getByTestId("settings-audit-resource-type");
        await resourceTypeFilter.fill("user");
        await resourceTypeFilter.blur();
        await expect
            .poll(() => new URL(stubs.listRequests.at(-1)!).searchParams.get("resourceType"))
            .toBe("user");
        // 筛选是新查询，必须回第 1 页（复用游标会让空筛选渲染 `2 / 1`）。
        expect(new URL(stubs.listRequests.at(-1)!).searchParams.get("page")).toBe("0");

        // 自由文本筛选走 `instance.auditFilter` 的 64 码点上限：超长只报错，不发请求。
        const before = stubs.listRequests.length;
        await actionFilter.fill("x".repeat(65));
        await actionFilter.blur();
        await expect(page.getByTestId("settings-audit-action-error")).toBeVisible();
        expect(stubs.listRequests.length).toBe(before);
    });

    test("paginates through the ledger", async ({ page }) => {
        await openAuditPage(page);
        const stubs = await installAuditStubs(page, { totalPages: 2 });
        await page.goto("/settings/audit");
        await expect(page.getByTestId("settings-audit-entry-aud-1")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });

        await page.getByRole("button", { name: "下一页" }).click();
        await expect
            .poll(() => new URL(stubs.listRequests.at(-1)!).searchParams.get("page"))
            .toBe("1");
        await expect(page.getByTestId("settings-audit-entry-aud-2")).toBeVisible();
        // 第 2 页不能再点「下一页」（totalPages=2）。
        await expect(page.getByRole("button", { name: "下一页" })).toBeDisabled();
    });

    test("renders the empty ledger without inventing rows", async ({ page }) => {
        await openAuditPage(page);
        await installAuditStubs(page, { empty: true });
        await page.goto("/settings/audit");

        await expect(page.getByTestId("settings-audit-empty")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByTestId("settings-audit-entry-aud-1")).toHaveCount(0);
    });

    test("surfaces a 503 as a recoverable error surface and recovers on retry", async ({
        page,
    }) => {
        await openAuditPage(page);
        const stubs = await installAuditStubs(page, { failing: true });
        await page.goto("/settings/audit");

        await expect(page.getByTestId("settings-error-panel")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        stubs.recover();
        await page.getByTestId("settings-error-retry").click();
        await expect(page.getByTestId("settings-audit-entry-aud-1")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByTestId("settings-error-panel")).toBeHidden();
    });
});
