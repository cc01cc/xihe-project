import type { Page } from "@playwright/test";
import { setupMockAuth } from "./helpers/auth";
import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";

/**
 * task-136：组织成员页写操作在当前 IA 下的真实契约。
 *
 * <p>task-1449 把写面下沉到树行、成员行与表内创建/挂载行；task-1474 又明确移除了
 * “搬移组织单元”。因此这里不再操作已退役的 `OrgUnitWritePanel`，而是覆盖现行入口：
 * 树内新建/改名、成员行移动/移除、表内挂载成员、成员角色编辑。</p>
 *
 * <p>保留原卡的三条契约判据：409 确认门、服务端原文可见、写后重取而不是乐观插入。</p>
 */

test.use({
    mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`/api/v1/org-units`, String.raw`/api/v1/bindings`],
});

const CALLER_ID = "user-1";
const OTHER_ID = "user-2";
const UNIT_ID = "ou-rd";

interface Seen {
    method: string;
    path: string;
    search: string;
    body: string;
}

interface Reply {
    status: number;
    body?: unknown;
}

interface Plan {
    create: Reply;
    rename: Reply;
    memberMove: Reply;
    memberMoveConfirmed: Reply;
    remove: Reply;
    bindingWrite: Reply;
}

function problem(status: number, code: string, detail: string, requestId = "req-mock"): Reply {
    return {
        status,
        body: {
            type: `https://xihe.dev/problems/${code.toLowerCase()}`,
            title: status === 409 ? "Conflict" : "Unprocessable Entity",
            status,
            code,
            detail,
            requestId,
        },
    };
}

function defaultPlan(): Plan {
    return {
        create: { status: 201, body: { id: "ou-new", path: "p.ou-new" } },
        rename: {
            status: 200,
            body: { id: UNIT_ID, name: "研发部2", parentId: null, depth: 0, hasChildren: true },
        },
        memberMove: {
            status: 200,
            body: {
                memberId: CALLER_ID,
                fromOrgUnitId: null,
                toOrgUnitId: UNIT_ID,
                affectedWorkspaceIds: [],
                auditEvent: "org_membership_moved",
            },
        },
        memberMoveConfirmed: {
            status: 200,
            body: {
                memberId: CALLER_ID,
                fromOrgUnitId: null,
                toOrgUnitId: UNIT_ID,
                affectedWorkspaceIds: ["w-1"],
                auditEvent: "org_membership_moved",
            },
        },
        remove: { status: 204 },
        bindingWrite: { status: 200 },
    };
}

const NODES: Record<string, unknown[]> = {
    "": [{ id: UNIT_ID, name: "研发部", parentId: null, depth: 0, hasChildren: true }],
    [UNIT_ID]: [
        { id: "ou-platform", name: "平台组", parentId: UNIT_ID, depth: 1, hasChildren: false },
    ],
};

const ORGANIZATION_ROLE = {
    id: "role-org",
    name: "ORG_GOVERNOR",
    displayName: "组织治理员",
    description: "",
    system: false,
    bindingCount: 0,
    atoms: [
        {
            name: "MANAGE_ORG_UNITS",
            scopeClass: "instance",
            capability: "manage",
            resource: "org_unit",
        },
    ],
};

let seen: Seen[] = [];
let plan: Plan = defaultPlan();
let memberId = CALLER_ID;
let candidateId = CALLER_ID;
let bindingRows: Array<{
    id: string;
    subjectType: string;
    subjectId: string;
    presetId: string;
    roleName: string;
    grantedBy: string | null;
    grantedAt: string | null;
}> = [];

function reply(value: Reply): { status: number; contentType: string; body: string } {
    return {
        status: value.status,
        contentType: "application/json",
        body: JSON.stringify(value.body ?? {}),
    };
}

function record(method: string, url: string, body: string): void {
    const parsed = new URL(url);
    seen.push({ method, path: parsed.pathname, search: parsed.search, body });
}

async function stubOrgApi(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/org-units(\?.*)?$/, async (route) => {
        const request = route.request();
        record(request.method(), request.url(), request.postData() ?? "");
        if (request.method() === "POST") return route.fulfill(reply(plan.create));
        const parentId = new URL(request.url()).searchParams.get("parentId") ?? "";
        return route.fulfill(reply({ status: 200, body: { nodes: NODES[parentId] ?? [] } }));
    });

    await page.route(/\/api\/v1\/org-units\/[^/]+\/member-candidates(\?.*)?$/, async (route) => {
        record(route.request().method(), route.request().url(), "");
        await route.fulfill(
            reply({
                status: 200,
                body: {
                    candidates: [
                        {
                            memberKind: "human",
                            memberId: candidateId,
                            displayName: "测试管理员",
                        },
                    ],
                },
            }),
        );
    });

    await page.route(/\/api\/v1\/org-units\/[^/]+\/members\/[^/]+(\?.*)?$/, async (route) => {
        const request = route.request();
        record(request.method(), request.url(), request.postData() ?? "");
        if (request.method() === "DELETE") return route.fulfill(reply(plan.remove));
        const confirmed = (request.postData() ?? "").includes("true");
        return route.fulfill(reply(confirmed ? plan.memberMoveConfirmed : plan.memberMove));
    });

    await page.route(/\/api\/v1\/org-units\/[^/]+\/members(\?.*)?$/, async (route) => {
        record(route.request().method(), route.request().url(), "");
        await route.fulfill(
            reply({
                status: 200,
                body: {
                    members: [
                        {
                            memberKind: "human",
                            memberId,
                            orgUnitId: UNIT_ID,
                            displayName: "测试管理员",
                        },
                    ],
                },
            }),
        );
    });

    await page.route(/\/api\/v1\/org-units\/[^/]+(\?.*)?$/, async (route) => {
        const request = route.request();
        record(request.method(), request.url(), request.postData() ?? "");
        if (request.method() !== "PATCH") {
            return route.fulfill(reply({ status: 405, body: { code: "METHOD_NOT_ALLOWED" } }));
        }
        return route.fulfill(reply(plan.rename));
    });

    await page.route(/\/api\/v1\/bindings(\?.*)?$/, async (route) => {
        const request = route.request();
        record(request.method(), request.url(), request.postData() ?? "");
        if (request.method() === "GET") {
            return route.fulfill(
                reply({
                    status: 200,
                    body: { scopeType: "instance", scopeId: null, bindings: bindingRows },
                }),
            );
        }
        if (request.method() !== "PUT") {
            return route.fulfill(reply({ status: 405, body: { code: "METHOD_NOT_ALLOWED" } }));
        }
        if (plan.bindingWrite.status !== 200) return route.fulfill(reply(plan.bindingWrite));
        const body = request.postDataJSON() as {
            bindings?: Array<{ subjectType?: string; subjectId: string; presetId: string }>;
        };
        bindingRows = (body.bindings ?? []).map((row, index) => ({
            id: `binding-${index + 1}`,
            subjectType: row.subjectType ?? "user",
            subjectId: row.subjectId,
            presetId: row.presetId,
            roleName: ORGANIZATION_ROLE.displayName,
            grantedBy: CALLER_ID,
            grantedAt: "2026-12-02T00:00:00Z",
        }));
        return route.fulfill(
            reply({
                status: 200,
                body: { scopeType: "instance", scopeId: null, bindings: bindingRows },
            }),
        );
    });

    await page.route(/\/api\/v1\/presets(\?.*)?$/, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([ORGANIZATION_ROLE]),
        }),
    );

    await page.route(/\/api\/v1\/users(\?.*)?$/, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                items: [{ id: CALLER_ID, email: "test@xihe.local", name: "测试管理员" }],
            }),
        }),
    );

    await page.route(/\/api\/v1\/workspaces(\?.*)?$/, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([
                { id: "w-1", name: "研发工作区", workspaceRole: "OWNER" },
                { id: "w-2", name: "只读工作区", workspaceRole: "VIEWER" },
            ]),
        }),
    );

    await page.route(/\/api\/v1\/agent-principals(\?.*)?$/, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ principals: [{ principalId: "agent-1", name: "编码助手" }] }),
        }),
    );
}

function wrote(method: string, path: string): Seen[] {
    return seen.filter((row) => row.method === method && row.path === path);
}

async function openMembers(page: Page): Promise<void> {
    await setupMockAuth(page);
    await stubOrgApi(page);
    await page.goto("/members");
    await expect(page.getByTestId("org-tree-label-" + UNIT_ID)).toBeVisible();
    await expect(page.getByTestId("org-member-table")).toBeVisible();
}

async function selectRootUnit(page: Page): Promise<void> {
    await page.getByTestId("org-tree-label-" + UNIT_ID).click();
    await expect(page.getByTestId("org-member-add-new")).toBeVisible();
}

test.beforeEach(() => {
    seen = [];
    plan = defaultPlan();
    memberId = CALLER_ID;
    candidateId = CALLER_ID;
    bindingRows = [];
});

test.describe("task-136 organization writes on the current member IA", () => {
    test("new child unit: inline tree submit posts parentId and refetches the tree", async ({
        page,
    }) => {
        await openMembers(page);
        await selectRootUnit(page);
        const rootsBefore = wrote("GET", "/api/v1/org-units").length;

        await page.getByTestId("org-tree-add-child-" + UNIT_ID).click();
        await page.getByTestId("org-tree-node-name-" + UNIT_ID).fill("新部门");
        await page.getByTestId("org-tree-node-submit-" + UNIT_ID).click();

        await expect.poll(() => wrote("POST", "/api/v1/org-units").length).toBe(1);
        expect(JSON.parse(wrote("POST", "/api/v1/org-units")[0].body)).toEqual({
            name: "新部门",
            parentId: UNIT_ID,
        });
        await expect
            .poll(() => wrote("GET", "/api/v1/org-units").length)
            .toBeGreaterThan(rootsBefore);
        await expect(page.getByTestId("org-tree-node-name-" + UNIT_ID)).toHaveCount(0);
    });

    test("new child 409: inline editor stays open with server code and detail", async ({
        page,
    }) => {
        plan.create = problem(
            409,
            "ORG_UNIT_NAME_CONFLICT",
            "a sibling unit already uses this name",
            "req-name-conflict",
        );
        await openMembers(page);
        await selectRootUnit(page);

        await page.getByTestId("org-tree-add-child-" + UNIT_ID).click();
        await page.getByTestId("org-tree-node-name-" + UNIT_ID).fill("重复");
        await page.getByTestId("org-tree-node-submit-" + UNIT_ID).click();

        const failure = page.getByTestId("org-tree-node-problem-" + UNIT_ID);
        await expect(failure).toContainText("ORG_UNIT_NAME_CONFLICT");
        await expect(failure).toContainText("a sibling unit already uses this name");
        await expect(page.getByTestId("org-tree-node-name-" + UNIT_ID)).toBeVisible();
    });

    test("rename: inline tree submit patches the selected unit", async ({ page }) => {
        await openMembers(page);
        await selectRootUnit(page);

        await page.getByTestId("org-tree-rename-" + UNIT_ID).click();
        await expect(page.getByTestId("org-tree-node-name-" + UNIT_ID)).toHaveValue("研发部");
        await page.getByTestId("org-tree-node-name-" + UNIT_ID).fill("研发部2");
        await page.getByTestId("org-tree-node-submit-" + UNIT_ID).click();

        await expect.poll(() => wrote("PATCH", `/api/v1/org-units/${UNIT_ID}`).length).toBe(1);
        expect(JSON.parse(wrote("PATCH", `/api/v1/org-units/${UNIT_ID}`)[0].body)).toEqual({
            name: "研发部2",
        });
        await expect(page.getByTestId("org-tree-node-name-" + UNIT_ID)).toHaveCount(0);
    });

    test("unit move is retired; member move remains on the member row", async ({ page }) => {
        await openMembers(page);
        await selectRootUnit(page);

        await expect(page.getByTestId("org-tree-move-" + UNIT_ID)).toHaveCount(0);
        await page.getByTestId("org-member-actions-" + CALLER_ID).click();
        await expect(page.getByTestId("org-member-move-" + CALLER_ID)).toBeVisible();
    });

    test("add member hits 409, shows affected count/derived list, then confirms", async ({
        page,
    }) => {
        plan.memberMove = problem(
            409,
            "ORG_UNIT_MOVE_CONFIRMATION_REQUIRED",
            "this move affects 11 workspace(s) owned by the subject; resend with confirmAffected=true",
            "req-move-gate",
        );
        await openMembers(page);
        await selectRootUnit(page);

        await page.getByTestId("org-member-add-existing").click();
        await expect(page.getByTestId("org-member-attach-pick-" + CALLER_ID)).toBeVisible();
        await page.getByTestId("org-member-attach-pick-" + CALLER_ID).check();
        await page.getByTestId("org-member-attach-submit").click();
        await expect(page.getByTestId("org-member-attach-confirm")).toBeVisible();
        await page.getByTestId("org-member-attach-confirm-add").click();

        await expect
            .poll(() => wrote("PUT", `/api/v1/org-units/${UNIT_ID}/members/${CALLER_ID}`).length)
            .toBe(1);
        expect(
            JSON.parse(wrote("PUT", `/api/v1/org-units/${UNIT_ID}/members/${CALLER_ID}`)[0].body),
        ).toEqual({ confirmAffected: false });

        await expect(page.getByTestId("org-member-attach-affected-count")).toContainText("11");
        await expect(page.getByTestId("org-member-attach-problem-detail")).toContainText(
            "affects 11 workspace(s)",
        );
        await expect(page.getByTestId("org-member-attach-affected-list")).toContainText(
            "研发工作区",
        );
        await expect(page.getByTestId("org-member-attach-affected-list")).not.toContainText(
            "只读工作区",
        );
        await expect(page.getByTestId("org-member-attach-affected-partial")).toContainText(
            /可能不全|incomplete/i,
        );
        await expect(page.getByTestId("org-member-attach-row")).toContainText(/403|失去/);

        await page.getByTestId("org-member-attach-confirm-move").click();
        await expect
            .poll(() => wrote("PUT", `/api/v1/org-units/${UNIT_ID}/members/${CALLER_ID}`).length)
            .toBe(2);
        expect(
            JSON.parse(wrote("PUT", `/api/v1/org-units/${UNIT_ID}/members/${CALLER_ID}`)[1].body),
        ).toEqual({ confirmAffected: true });
        await expect(page.getByTestId("org-member-attach-row")).toHaveCount(0);
    });

    test("remove member: row action requires confirmation and sends memberKind", async ({
        page,
    }) => {
        memberId = OTHER_ID;
        await openMembers(page);
        await selectRootUnit(page);

        await page.getByTestId("org-member-actions-" + OTHER_ID).click();
        await page.getByTestId("org-member-remove-" + OTHER_ID).click();
        await expect(page.getByTestId("org-member-remove-dialog")).toBeVisible();
        expect(wrote("DELETE", `/api/v1/org-units/${UNIT_ID}/members/${OTHER_ID}`)).toHaveLength(0);

        await page.getByTestId("org-member-remove-confirm").click();
        await expect
            .poll(() => wrote("DELETE", `/api/v1/org-units/${UNIT_ID}/members/${OTHER_ID}`).length)
            .toBe(1);
        expect(
            wrote("DELETE", `/api/v1/org-units/${UNIT_ID}/members/${OTHER_ID}`)[0].search,
        ).toContain("memberKind=human");
        await expect(page.getByTestId("org-member-remove-dialog")).toHaveCount(0);
    });

    test("member roles: row popover writes the instance binding set", async ({ page }) => {
        memberId = OTHER_ID;
        await openMembers(page);
        await selectRootUnit(page);

        await page.getByTestId("org-member-role-" + OTHER_ID).click();
        await page.getByTestId(`org-member-role-pick-${OTHER_ID}-role-org`).check();
        await page.getByTestId("org-member-role-save-" + OTHER_ID).click();

        await expect.poll(() => wrote("PUT", "/api/v1/bindings").length).toBe(1);
        expect(JSON.parse(wrote("PUT", "/api/v1/bindings")[0].body)).toEqual({
            bindings: [
                {
                    subjectType: "user",
                    subjectId: OTHER_ID,
                    presetId: "role-org",
                },
            ],
        });
        await expect(page.getByTestId("org-member-role-" + OTHER_ID)).toContainText("组织治理员");
    });

    test("member role 409 keeps the popover open with the server code and detail", async ({
        page,
    }) => {
        memberId = OTHER_ID;
        plan.bindingWrite = problem(
            409,
            "ORG_SCOPE_ROLE_FORBIDDEN",
            "role 'ORG_GOVERNOR' is not an org-unit governance role; atom(s) outside the whitelist: CREATE_OWN_AGENT",
        );
        await openMembers(page);
        await selectRootUnit(page);

        await page.getByTestId("org-member-role-" + OTHER_ID).click();
        await page.getByTestId(`org-member-role-pick-${OTHER_ID}-role-org`).check();
        await page.getByTestId("org-member-role-save-" + OTHER_ID).click();

        const failure = page.getByTestId("org-member-role-problem-" + OTHER_ID);
        await expect(failure).toContainText("ORG_SCOPE_ROLE_FORBIDDEN");
        await expect(failure).toContainText("atom(s) outside the whitelist");
        await expect(page.getByTestId("org-member-role-" + OTHER_ID)).toBeVisible();
    });
});
