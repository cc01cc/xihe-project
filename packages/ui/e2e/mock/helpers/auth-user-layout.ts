/**
 * 用户布局（全局/工作区）的 mock 存读写：CAS revision 与字段白名单。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import { type Page, type Route } from "@playwright/test";

type MockUserLayoutView = {
    scope: "global" | "workspace";
    workspaceId: string | null;
    navWidth: number | null;
    treeWidth: number | null;
    dockWidth: number | null;
    orgTreeWidth: number | null;
    sessionOrder: string[];
    pinnedPanelViews: string[];
    mainFloorHintShown: boolean;
    schemaVersion: number;
    revision: number;
};

const USER_LAYOUT_WIDTH_FIELDS = ["navWidth", "treeWidth", "dockWidth", "orgTreeWidth"] as const;
const USER_LAYOUT_ARRAY_FIELDS = ["sessionOrder", "pinnedPanelViews"] as const;

function defaultUserLayoutView(
    scope: MockUserLayoutView["scope"],
    workspaceId: string | null,
): MockUserLayoutView {
    return {
        scope,
        workspaceId,
        navWidth: null,
        treeWidth: null,
        dockWidth: null,
        orgTreeWidth: null,
        sessionOrder: [],
        pinnedPanelViews: [],
        mainFloorHintShown: false,
        schemaVersion: 1,
        revision: 0,
    };
}

function userLayoutKey(scope: MockUserLayoutView["scope"], workspaceId: string | null): string {
    return scope === "global" ? "global" : `workspace:${workspaceId}`;
}

function userLayoutProblem(
    route: Route,
    status: number,
    code: string,
    detail: string,
    extra: Record<string, unknown> = {},
) {
    return route.fulfill({
        status,
        contentType: "application/problem+json",
        body: JSON.stringify({ code, detail, ...extra }),
    });
}

function patchUserLayout(
    route: Route,
    layouts: Map<string, MockUserLayoutView>,
    scope: MockUserLayoutView["scope"],
    workspaceId: string | null,
) {
    const key = userLayoutKey(scope, workspaceId);
    const current = layouts.get(key) ?? defaultUserLayoutView(scope, workspaceId);
    let raw: unknown;
    try {
        raw = route.request().postDataJSON();
    } catch {
        return userLayoutProblem(route, 400, "INVALID_REQUEST", "request body is required");
    }
    if (raw === null || typeof raw !== "object" || Array.isArray(raw)) {
        return userLayoutProblem(route, 400, "INVALID_REQUEST", "request body is required");
    }
    const patch = raw as Record<string, unknown>;
    const expectedRevision = patch.expectedRevision;
    if (
        typeof expectedRevision !== "number" ||
        !Number.isSafeInteger(expectedRevision) ||
        expectedRevision < 0
    ) {
        return userLayoutProblem(
            route,
            400,
            "INVALID_REQUEST",
            "expectedRevision must be a non-negative integer",
        );
    }
    if (expectedRevision !== current.revision) {
        return userLayoutProblem(
            route,
            409,
            "LAYOUT_REVISION_CONFLICT",
            `Layout revision is stale; current revision is ${current.revision}`,
            { currentRevision: current.revision },
        );
    }

    const next: MockUserLayoutView = {
        ...current,
        sessionOrder: [...current.sessionOrder],
        pinnedPanelViews: [...current.pinnedPanelViews],
    };
    for (const field of USER_LAYOUT_WIDTH_FIELDS) {
        const value = patch[field];
        if (value === undefined || value === null) continue;
        if (typeof value !== "number" || !Number.isSafeInteger(value) || value < 0) {
            return userLayoutProblem(
                route,
                400,
                "INVALID_REQUEST",
                `${field} must be a non-negative integer`,
            );
        }
        next[field] = value;
    }
    for (const field of USER_LAYOUT_ARRAY_FIELDS) {
        const value = patch[field];
        if (value === undefined || value === null) continue;
        if (
            !Array.isArray(value) ||
            value.some((item) => typeof item !== "string" || !item.trim())
        ) {
            return userLayoutProblem(
                route,
                400,
                "INVALID_REQUEST",
                `${field} entries must be non-blank strings`,
            );
        }
        next[field] = [...new Set(value)];
    }
    if (patch.mainFloorHintShown !== undefined && patch.mainFloorHintShown !== null) {
        if (typeof patch.mainFloorHintShown !== "boolean") {
            return userLayoutProblem(
                route,
                400,
                "INVALID_REQUEST",
                "mainFloorHintShown must be a boolean",
            );
        }
        next.mainFloorHintShown = patch.mainFloorHintShown;
    }
    next.revision = current.revision + 1;
    layouts.set(key, next);
    return route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify(next),
    });
}

export async function installMockUserLayouts(page: Page) {
    const layouts = new Map<string, MockUserLayoutView>();
    await page.route(/\/api\/v1\/user-layouts\/global(?:\?.*)?$/, async (route) => {
        const method = route.request().method();
        if (method === "GET") {
            const view = layouts.get("global") ?? defaultUserLayoutView("global", null);
            return route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify(view),
            });
        }
        if (method === "PATCH") return patchUserLayout(route, layouts, "global", null);
        return route.fallback();
    });
    await page.route(/\/api\/v1\/user-layouts\/workspaces\/[^/]+(?:\?.*)?$/, async (route) => {
        const workspaceId = decodeURIComponent(
            new URL(route.request().url()).pathname.split("/").at(-1) ?? "",
        );
        const key = userLayoutKey("workspace", workspaceId);
        const method = route.request().method();
        if (method === "GET") {
            const view = layouts.get(key) ?? defaultUserLayoutView("workspace", workspaceId);
            return route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify(view),
            });
        }
        if (method === "PATCH") {
            return patchUserLayout(route, layouts, "workspace", workspaceId);
        }
        return route.fallback();
    });
}
