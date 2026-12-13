import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { createMemoryHistory, createRouter, type Router } from "vue-router";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import { api, ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import RolesView from "../RolesView.vue";
import { presetErrorKey, presetErrorMessage } from "../../../components/settings/roleErrorMessages";
import {
    openSelect,
    selectItemComponents,
    setComboboxValue,
    setSelectValue,
} from "../../../test-utils/select";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            presetsCatalog: vi.fn<typeof apiModule.api.presetsCatalog>(),
            listPresets: vi.fn<typeof apiModule.api.listPresets>(),
            createPreset: vi.fn<typeof apiModule.api.createPreset>(),
            updatePreset: vi.fn<typeof apiModule.api.updatePreset>(),
            deletePreset: vi.fn<typeof apiModule.api.deletePreset>(),
            getBindings: vi.fn<typeof apiModule.api.getBindings>(),
            replaceBindings: vi.fn<typeof apiModule.api.replaceBindings>(),
            comparePresetGovernance: vi.fn<typeof apiModule.api.comparePresetGovernance>(),
            realignPresetGovernance: vi.fn<typeof apiModule.api.realignPresetGovernance>(),
            listAdminUsers: vi.fn<typeof apiModule.api.listAdminUsers>(),
            listWorkspaces: vi.fn<typeof apiModule.api.listWorkspaces>(),
            getWorkspaceAgents: vi.fn<typeof apiModule.api.getWorkspaceAgents>(),
            listAgentPrincipals: vi.fn<typeof apiModule.api.listAgentPrincipals>(),
            getAgentRoles: vi.fn<typeof apiModule.api.getAgentRoles>(),
            bindAgentRole: vi.fn<typeof apiModule.api.bindAgentRole>(),
            unbindAgentRole: vi.fn<typeof apiModule.api.unbindAgentRole>(),
        },
    };
});

/**
 * The page guard reads the `MANAGE_ROLES` action atom
 * (`auth.canManageRoles`); the `isInstanceAdmin` capability flag (`auth.isAdmin`) is kept on the
 * mock so a case can prove it no longer opens the page on its own.
 */
const authState = vi.hoisted(() => ({
    isAdmin: true,
    canManageRoles: true,
    /** 「用当前工作区」按钮读它；null 时按钮不渲染。 */
    currentWorkspaceId: null as string | null,
}));
const authEnsureSelfPermissions = vi.hoisted(() =>
    vi.fn<() => Promise<boolean>>(() => Promise.resolve(true)),
);
vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        ensureSelfPermissions: authEnsureSelfPermissions,
        get isAdmin() {
            return authState.isAdmin;
        },
        get canManageRoles() {
            return authState.canManageRoles;
        },
        get currentWorkspaceId() {
            return authState.currentWorkspaceId;
        },
    }),
}));

const mockedApi = vi.mocked(api, true);

const INSTANCE_ATOM: apiModule.ApiPresetAtom = {
    name: "MANAGE_ROLES",
    scopeClass: "instance",
    capability: false,
    resource: "*",
};
const BOTH_ATOM: apiModule.ApiPresetAtom = {
    name: "read",
    scopeClass: "both",
    capability: false,
    resource: "*",
};
const CAPABILITY_ATOM: apiModule.ApiPresetAtom = {
    name: "instance:admin",
    scopeClass: "instance",
    capability: true,
    resource: "*",
};
/** Deliberately invented: proves the editor renders the catalog instead of a hardcoded list. */
const FUTURE_ATOM: apiModule.ApiPresetAtom = {
    name: "FUTURE_ATOM_FROM_CATALOG",
    scopeClass: "both",
    capability: false,
    resource: "*",
};

const CATALOG: apiModule.ApiPresetCatalog = {
    atoms: [INSTANCE_ATOM, CAPABILITY_ATOM, BOTH_ATOM, FUTURE_ATOM],
    scopes: ["instance", "workspace"],
};

function role(overrides: Partial<apiModule.ApiPreset> = {}): apiModule.ApiPreset {
    return {
        id: "role-1",
        name: "AUDITOR",
        displayName: "Auditor",
        description: null,
        system: false,
        atoms: [BOTH_ATOM],
        bindingCount: 0,
        ...overrides,
    };
}

const SYSTEM_ROLE = role({
    id: "role-sys",
    name: "SUPER_ADMIN",
    displayName: "Super admin",
    system: true,
    atoms: [BOTH_ATOM, INSTANCE_ATOM, CAPABILITY_ATOM],
    bindingCount: 2,
});

function problemError(status: number, code: string): ApiError {
    // The page's localized fallback is the contract here; actionably detailed problems are
    // covered separately (see roleErrorMessages / AgentRoleBindingsSection).
    return new ApiError({ status, code, detail: undefined, requestId: "test" });
}

/**
 * RolesView 现在由设置区公共壳渲染（返回聊天 + SettingsNav），两者都用真实
 * vue-router API（useRoute/useRouter/RouterLink），所以挂载时必须给一个 router —— 用内存历史
 * 而不是再把 vue-router 整个 mock 掉：本 spec 还要验证「页面自己拉权限」这条契约，
 * 真实 router 更接近产品里的直链进入。
 */
const SETTINGS_ROUTE_PATHS = [
    // `/settings/credentials`、`/settings/knowledge` 已随资源面搬去 `/resources/*`
    // 删除（决策 10 无 redirect）⇒ 这份替身路由表里不能再留旧路径，否则替身与真 IA 悄悄漂开。
    "/settings/config",
    "/settings/tool-faces",
    "/settings/data",
    "/settings/monitoring",
    "/settings/audit",
    "/settings/config-locks",
    "/settings/presets",
];

function makeRouter(): Router {
    return createRouter({
        history: createMemoryHistory(),
        routes: [
            ...SETTINGS_ROUTE_PATHS.map((path) => ({ path, component: { template: "<div />" } })),
            { path: "/workspace", component: { template: "<div />" } },
            {
                path: "/workbench/:workspaceId/session/:sessionId",
                component: { template: "<div />" },
            },
            { path: "/:pathMatch(.*)*", component: { template: "<div />" } },
        ],
    });
}

let wrappers: VueWrapper[] = [];

async function mountView() {
    const wrapper = mount(RolesView, {
        attachTo: document.body,
        global: { plugins: [i18n, makeRouter()] },
    });
    wrappers.push(wrapper);
    await flushPromises();
    return wrapper;
}

async function bodyEl<T extends Element>(selector: string): Promise<T> {
    await vi.waitFor(() => {
        expect(document.body.querySelector(selector)).toBeTruthy();
    });
    return document.body.querySelector(selector) as T;
}

async function clickBody(selector: string) {
    const el = await bodyEl<HTMLElement>(selector);
    el.click();
    await flushPromises();
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    authState.isAdmin = true;
    authState.canManageRoles = true;
    authState.currentWorkspaceId = null;
    vi.clearAllMocks();
    authEnsureSelfPermissions.mockClear();
    mockedApi.presetsCatalog.mockResolvedValue(CATALOG);
    mockedApi.listPresets.mockResolvedValue([SYSTEM_ROLE, role()]);
    mockedApi.listWorkspaces.mockResolvedValue([]);
    mockedApi.listAdminUsers.mockResolvedValue([]);
    mockedApi.getBindings.mockResolvedValue({ scopeType: "instance", scopeId: null, bindings: [] });
    mockedApi.comparePresetGovernance.mockResolvedValue({
        subjectType: "user",
        subjectId: "",
        scopes: [],
        summary: { missing: 0, extra: 0, localAdded: 0, overridden: 0, changed: false },
    });
    mockedApi.realignPresetGovernance.mockResolvedValue({
        created: 0,
        deleted: 0,
        changed: false,
        scopes: 1,
        source: "assigned",
    });
    mockedApi.getWorkspaceAgents.mockResolvedValue([]);
    mockedApi.listAgentPrincipals.mockResolvedValue([]);
    mockedApi.getAgentRoles.mockResolvedValue([]);
});

afterEach(() => {
    wrappers.forEach((wrapper) => wrapper.unmount());
    wrappers = [];
    document.body.innerHTML = "";
});

/**
 * 角色编辑器改送 `{actionClass, resource}`。
 * 口径（Lead 2026-11-20 裁定 a：纯文本完整形态）：UI **不做本地预校验** —— 先在 UI 里拦就等于替 CP
 * 改口径，用户永远看不到 400/404/403 原文。所以这里既钉「怎么送」，也钉「原文怎么显示」。
 * 只有 both 作用域的行有输入框；capability 与 instance-only 行不给输入框，但必须给理由文案。
 */

/**
 * 原子搜索与角色列表信息量。
 * 原子目录条目多、平铺无搜索 ⇒ 加 **vendor 搜索输入**过滤可见集（条目数以 GET /presets/catalog
 * 返回为准，不复制该数；旧稿的「79 条」从未属实，演进见 PermissionAtomCatalog.java）；
 * **不换 Command** —— CommandItem 是单选菜单语义，会把「多选原子」变成「单选触发」，
 * a11y 与既有交互都要重做（被否决候选，写进 commit body）。
 * 角色列表不能只有计数 ⇒ 前 3 条原子标签 + 余量 + 禁用原子提示。
 */

describe("RoleBindingsPanel", () => {
    /**
     * 差异角标只来自服务端 `compare` 真值（本地不推导 effectiveAtoms）。
     * 反证：把下一次 compare 清空后，角标必须消失 —— 证明它不是写死展示。
     */
    it("服务端 compare 反证：清空对比后差异角标消失", async () => {
        mockedApi.getBindings.mockResolvedValue({
            scopeType: "instance",
            scopeId: null,
            bindings: [
                {
                    id: "b-1",
                    subjectType: "user",
                    subjectId: "user-1",
                    roleId: "role-sys",
                    roleName: "SUPER_ADMIN",
                    grantedBy: null,
                    grantedAt: null,
                },
            ],
        });
        mockedApi.listAdminUsers.mockResolvedValue([
            { id: "user-1", email: "a@xihe.local", username: "alice" },
        ]);
        mockedApi.comparePresetGovernance.mockResolvedValueOnce({
            subjectType: "user",
            subjectId: "user-1",
            scopes: [],
            summary: { missing: 1, extra: 0, localAdded: 0, overridden: 0, changed: true },
        });
        const wrapper = await mountView();
        await clickBody('[data-testid="roles-tab-bindings"]');
        await vi.waitFor(() =>
            expect(wrapper.find('[data-testid="preset-drift-badge-user-1"]').exists()).toBe(true),
        );

        mockedApi.comparePresetGovernance.mockResolvedValue({
            subjectType: "user",
            subjectId: "user-1",
            scopes: [],
            summary: { missing: 0, extra: 0, localAdded: 0, overridden: 0, changed: false },
        });
        await clickBody('[data-testid="preset-bindings-reload"]');
        await vi.waitFor(() =>
            expect(wrapper.find('[data-testid="preset-drift-badge-user-1"]').exists()).toBe(false),
        );
        wrapper.unmount();
    });

    async function openBindings() {
        const wrapper = await mountView();
        await clickBody('[data-testid="roles-tab-bindings"]');
        return wrapper;
    }

    it("reads the instance scope on open and sends the full replacement on save", async () => {
        mockedApi.getBindings.mockResolvedValue({
            scopeType: "instance",
            scopeId: null,
            bindings: [
                {
                    id: "b-1",
                    subjectType: "user",
                    subjectId: "user-1",
                    roleId: "role-sys",
                    roleName: "SUPER_ADMIN",
                    grantedBy: null,
                    grantedAt: null,
                },
            ],
        });
        mockedApi.listAdminUsers.mockResolvedValue([
            { id: "user-1", email: "a@xihe.local", username: "alice" },
            { id: "user-2", email: "b@xihe.local", username: "bob" },
        ]);
        mockedApi.replaceBindings.mockResolvedValue({
            scopeType: "instance",
            scopeId: null,
            bindings: [
                {
                    id: "b-1",
                    subjectType: "user",
                    subjectId: "user-1",
                    roleId: "role-sys",
                    roleName: "SUPER_ADMIN",
                    grantedBy: null,
                    grantedAt: null,
                },
                {
                    id: "b-2",
                    subjectType: "user",
                    subjectId: "user-2",
                    roleId: "role-1",
                    roleName: "AUDITOR",
                    grantedBy: null,
                    grantedAt: null,
                },
            ],
        });

        const wrapper = await openBindings();
        await vi.waitFor(() =>
            expect(mockedApi.getBindings).toHaveBeenCalledWith("instance", null),
        );

        // Existing row is shown and its role resolved from the role list.
        const row = wrapper.get('[data-testid="role-binding-row-user-1"]');
        expect(row.text()).toContain("Super admin");

        // Add a second binding through the account search + role select.
        await clickBody('[data-testid="preset-bindings-subject-search"]');
        await vi.waitFor(() =>
            expect(
                document.body.querySelector('[data-testid="preset-bindings-subject"]'),
            ).toBeTruthy(),
        );
        await setComboboxValue(wrapper, '[data-testid="preset-bindings-subject"]', "user-2");
        await setSelectValue(wrapper, '[data-testid="preset-bindings-role"]', "role-1");
        await clickBody('[data-testid="preset-bindings-add"]');

        await clickBody('[data-testid="preset-bindings-save"]');

        await vi.waitFor(() => expect(mockedApi.replaceBindings).toHaveBeenCalled());
        const [scope, scopeId, payload] = mockedApi.replaceBindings.mock.calls[0] ?? [];
        expect(scope).toBe("instance");
        expect(scopeId).toBeNull();
        // Full replacement: both the pre-existing row and the new one, never a delta.
        expect(payload).toEqual([
            { subjectType: "user", subjectId: "user-1", roleId: "role-sys" },
            { subjectType: "user", subjectId: "user-2", roleId: "role-1" },
        ]);
        // 本地不推导 effectiveAtoms；返回集只驱动绑定行自身（差异角标走服务端 compare）。
        expect(wrapper.get('[data-testid="role-binding-row-user-1"]').text()).toContain(
            "Super admin",
        );
        expect(wrapper.find('[data-testid="preset-bindings-effective"]').exists()).toBe(false);
    });

    it.each([
        ["ROLE_SCOPE_MISMATCH", 400, "presetScopeMismatch"],
        ["PRIVILEGE_ESCALATION", 403, "privilegeEscalation"],
        ["LAST_SUPER_ADMIN", 409, "lastSuperAdmin"],
        ["CONCURRENT_MODIFICATION", 409, "concurrentModification"],
    ])("localizes %s on save", async (code, status, key) => {
        mockedApi.replaceBindings.mockRejectedValue(problemError(status, code));
        const wrapper = await openBindings();

        await clickBody('[data-testid="preset-bindings-save"]');

        await vi.waitFor(() =>
            expect(wrapper.get('[data-testid="preset-bindings-error"]').text()).toBe(
                `${i18n.global.t(`settings.presetsError.${key}`)}（${code}）`,
            ),
        );
        expect(wrapper.get('[data-testid="preset-bindings-error"]').text()).not.toContain(
            "english detail",
        );
    });

    it("marks instance-only roles as unusable in the workspace scope", async () => {
        mockedApi.listWorkspaces.mockResolvedValue([
            { id: "ws-1", name: "Workspace One" },
        ] as never);
        mockedApi.listPresets.mockResolvedValue([
            SYSTEM_ROLE,
            role({ id: "role-both", name: "AUDITOR", atoms: [BOTH_ATOM] }),
            role({ id: "role-instance", name: "INSTANCE_ONLY", atoms: [INSTANCE_ATOM] }),
        ]);
        const wrapper = await openBindings();

        await setSelectValue(wrapper, '[data-testid="preset-bindings-scope"]', "workspace");
        await flushPromises();

        await vi.waitFor(() =>
            expect(mockedApi.getBindings).toHaveBeenCalledWith("workspace", "ws-1"),
        );
        await openSelect(wrapper, '[data-testid="preset-bindings-role"]');
        const roleItems = selectItemComponents(wrapper);
        const instanceOnly = roleItems.find(
            (item) =>
                item.attributes("data-testid") === "preset-bindings-role-option-INSTANCE_ONLY",
        );
        expect(instanceOnly?.props("disabled")).toBe(true);
        // A role whose atoms are all `both` stays selectable.
        const auditor = roleItems.find(
            (item) => item.attributes("data-testid") === "preset-bindings-role-option-AUDITOR",
        );
        expect(auditor?.props("disabled")).toBeFalsy();
    });

    it("switches to the agent-principal subject and renders the isolated agent section", async () => {
        mockedApi.listWorkspaces.mockResolvedValue([
            { id: "ws-1", name: "Workspace One" },
        ] as never);
        mockedApi.listAgentPrincipals.mockResolvedValue([
            { principalId: "agent-1", name: "Research Agent" },
        ]);
        mockedApi.getAgentRoles.mockResolvedValue([]);
        const wrapper = await openBindings();

        await setSelectValue(
            wrapper,
            '[data-testid="preset-bindings-subject-type"]',
            "agent_principal",
        );
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-preset-bindings-section"]').exists()).toBe(true);
        await vi.waitFor(() =>
            expect(mockedApi.getAgentRoles).toHaveBeenCalledWith(null, "agent-1"),
        );
    });
});

describe("presetErrorMessages", () => {
    it("maps every required code and falls back without leaking the detail", () => {
        expect(presetErrorKey(problemError(400, "ROLE_SCOPE_MISMATCH"))).toBe(
            "presetScopeMismatch",
        );
        expect(presetErrorKey(problemError(403, "PRIVILEGE_ESCALATION"))).toBe(
            "privilegeEscalation",
        );
        expect(presetErrorKey(problemError(409, "LAST_SUPER_ADMIN"))).toBe("lastSuperAdmin");
        expect(presetErrorKey(problemError(409, "CONCURRENT_MODIFICATION"))).toBe(
            "concurrentModification",
        );
        expect(presetErrorKey(problemError(400, "INVALID_GRANT_RESOURCE"))).toBe(
            "invalidGrantResource",
        );
        expect(presetErrorKey(new Error("boom"))).toBe("generic");

        const message = presetErrorMessage(problemError(409, "ROLE_IN_USE"), (key) => key);
        expect(message).toBe("settings.presetsError.presetInUse（ROLE_IN_USE）");
    });
});

describe("RolesView · 原子搜索", () => {
    async function openCreate() {
        await mountView();
        await clickBody('[data-testid="roles-create"]');
    }
    async function typeQuery(value: string) {
        const input = (await bodyEl('[data-testid="role-editor-atom-search"]')) as HTMLInputElement;
        input.value = value;
        input.dispatchEvent(new Event("input", { bubbles: true }));
        await flushPromises();
    }
    async function atomNames(): Promise<string[]> {
        const groups = await Promise.all([
            bodyEl('[data-testid="role-editor-atoms-instance"]'),
            bodyEl('[data-testid="role-editor-atoms-both"]'),
        ]);
        return groups.flatMap((g) =>
            Array.from(g.querySelectorAll("[data-testid^='role-editor-atom-']")).map((el) =>
                (el.getAttribute("data-testid") ?? "").replace("role-editor-atom-", ""),
            ),
        );
    }

    it("关键词收敛可见集且大小写不敏感", async () => {
        await openCreate();
        expect((await atomNames()).length).toBe(CATALOG.atoms.length);
        await typeQuery("manage");
        expect(await atomNames()).toEqual(["MANAGE_ROLES"]);
    });

    it("清空关键词恢复全量", async () => {
        await openCreate();
        await typeQuery("manage");
        await typeQuery("");
        expect((await atomNames()).length).toBe(CATALOG.atoms.length);
    });

    it("搜索态下仍走既有 toggle 路径", async () => {
        await openCreate();
        await typeQuery("future");
        await clickBody('[data-testid="role-editor-atom-FUTURE_ATOM_FROM_CATALOG"]');
        const nameInput = (await bodyEl('[data-testid="role-editor-name"]')) as HTMLInputElement;
        nameInput.value = "SEARCHED";
        nameInput.dispatchEvent(new Event("input", { bubbles: true }));
        const displayInput = (await bodyEl(
            '[data-testid="role-editor-display-name"]',
        )) as HTMLInputElement;
        displayInput.value = "SEARCHED 角色";
        displayInput.dispatchEvent(new Event("input", { bubbles: true }));
        await clickBody('[data-testid="role-editor-submit"]');
        await vi.waitFor(() => expect(mockedApi.createPreset).toHaveBeenCalled());
        expect(mockedApi.createPreset.mock.calls[0]?.[0]?.atoms).toEqual([
            "FUTURE_ATOM_FROM_CATALOG",
        ]);
    });

    it("搜索只影响可见性，不改已选集合", async () => {
        await openCreate();
        await clickBody('[data-testid="role-editor-atom-FUTURE_ATOM_FROM_CATALOG"]');
        await typeQuery("manage");
        expect(await atomNames()).toEqual(["MANAGE_ROLES"]);
        await typeQuery("");
        const nameInput = (await bodyEl('[data-testid="role-editor-name"]')) as HTMLInputElement;
        nameInput.value = "KEPT";
        nameInput.dispatchEvent(new Event("input", { bubbles: true }));
        const displayInput = (await bodyEl(
            '[data-testid="role-editor-display-name"]',
        )) as HTMLInputElement;
        displayInput.value = "KEPT 角色";
        displayInput.dispatchEvent(new Event("input", { bubbles: true }));
        await clickBody('[data-testid="role-editor-submit"]');
        await vi.waitFor(() => expect(mockedApi.createPreset).toHaveBeenCalled());
        expect(mockedApi.createPreset.mock.calls[0]?.[0]?.atoms).toEqual([
            "FUTURE_ATOM_FROM_CATALOG",
        ]);
    });
});

describe("RolesView · 角色列表关键信息", () => {
    const manyAtoms: apiModule.ApiPresetAtom[] = [1, 2, 3, 4, 5].map((n) => ({
        name: `atom_${n}`,
        scopeClass: "both",
        capability: false,
        resource: "*",
        displayName: `原子${n}`,
    }));

    it("展示前 3 条原子标签与余量，而不是只有计数", async () => {
        mockedApi.listPresets.mockResolvedValue([role({ name: "MANY", atoms: manyAtoms })]);
        const wrapper = await mountView();
        const row = wrapper.get('[data-testid="role-row-MANY"]');
        const summary = row.get('[data-testid="role-atom-summary"]').text();
        expect(summary).toContain("原子1");
        expect(summary).toContain("原子3");
        expect(summary).not.toContain("原子4");
        expect(row.get('[data-testid="role-atom-more"]').text()).toContain("2");
    });

    it("原子数 ≤3 时不渲染余量", async () => {
        mockedApi.listPresets.mockResolvedValue([
            role({ name: "FEW", atoms: manyAtoms.slice(0, 2) }),
        ]);
        const wrapper = await mountView();
        const row = wrapper.get('[data-testid="role-row-FEW"]');
        expect(row.find('[data-testid="role-atom-more"]').exists()).toBe(false);
    });

    it("含禁用原子的角色给出提示（消费服务端标记）", async () => {
        mockedApi.listPresets.mockResolvedValue([
            role({
                name: "FORBIDDEN",
                atoms: [{ ...manyAtoms[0]!, agentPrincipalForbidden: true }],
            }),
        ]);
        const wrapper = await mountView();
        const row = wrapper.get('[data-testid="role-row-FORBIDDEN"]');
        expect(row.find('[data-testid="role-atom-forbidden"]').exists()).toBe(true);
    });
});
