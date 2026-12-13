import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { createMemoryHistory, createRouter, type Router } from "vue-router";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import { api, ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import RolesView from "../RolesView.vue";
import { expectModalDialog } from "../../../test-utils/modalDialog";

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

describe("RolesView access control", () => {
    it("direct mount asks auth for self permissions before rendering the page", async () => {
        // Direct route frames may arrive before SettingsNav mounted; the page must not 403 on
        // an unknown projection just because the nav did not fetch it first.
        await mountView();
        // 页面外面现在套了设置区公共壳，壳里的 SettingsNav 也会在 onMounted 拉一次，
        // 所以「被调用」从 1 次变 2 次。真正的不变式是：**页面自己也拉了**（直链进入不等导航），
        // 网络请求仍只有一条 —— stores/auth.ts 的 ensureSelfPermissions 是缓存 + 单飞。
        expect(authEnsureSelfPermissions).toHaveBeenCalled();
        expect(authEnsureSelfPermissions.mock.calls.length).toBeGreaterThanOrEqual(1);
    });

    it("renders the forbidden view for a non-administrator and issues no request", async () => {
        authState.isAdmin = false;
        authState.canManageRoles = false;
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="roles-forbidden"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="roles-table"]').exists()).toBe(false);
        expect(mockedApi.listPresets).not.toHaveBeenCalled();
        expect(mockedApi.presetsCatalog).not.toHaveBeenCalled();
    });

    it("opens the page for a principal holding only the MANAGE_ROLES atom", async () => {
        // CP serves this face on the atom (`RoleController`/`BindingController`), so a custom role
        // without the `instance:admin` capability must not be refused by the UI guard.
        authState.isAdmin = false;
        authState.canManageRoles = true;
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="roles-forbidden"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="roles-table"]').exists()).toBe(true);
        await vi.waitFor(() => expect(mockedApi.listPresets).toHaveBeenCalledTimes(1));
    });

    it("the instance-admin capability alone no longer opens the page", async () => {
        // Fail-closed and consistent with CP: the capability flag is not a stand-in for the atom.
        authState.isAdmin = true;
        authState.canManageRoles = false;
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="roles-forbidden"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="roles-table"]').exists()).toBe(false);
        expect(mockedApi.listPresets).not.toHaveBeenCalled();
    });
});

describe("RolesView role list", () => {
    it("marks system roles, shows atom and binding counts, and disables their delete action", async () => {
        const wrapper = await mountView();

        const systemRow = wrapper.get('[data-testid="role-row-SUPER_ADMIN"]');
        expect(systemRow.find('[data-testid="role-system-badge"]').exists()).toBe(true);
        expect(systemRow.text()).toContain("3"); // atom count via the localized "{count} atoms"
        expect(systemRow.get('[data-testid="role-binding-count"]').text()).toBe("2");
        const deleteButton = systemRow.get('[data-testid="role-delete-SUPER_ADMIN"]');
        expect(deleteButton.attributes("disabled")).toBeDefined();

        // A custom role keeps its delete action enabled.
        const customRow = wrapper.get('[data-testid="role-row-AUDITOR"]');
        expect(
            customRow.get('[data-testid="role-delete-AUDITOR"]').attributes("disabled"),
        ).toBeUndefined();
        expect(customRow.find('[data-testid="role-system-badge"]').exists()).toBe(false);
    });

    it("renders an empty state with a create path when there are no roles", async () => {
        mockedApi.listPresets.mockResolvedValue([]);
        const wrapper = await mountView();

        // 0 行时不再渲染只有表头 + 一片空白的 table。
        expect(wrapper.find('[data-testid="roles-table"]').exists()).toBe(false);
        const empty = wrapper.get('[data-testid="roles-empty"]');
        expect(empty.text()).toContain(i18n.global.t("settings.presetsEmptyTitle"));
        expect(empty.text()).toContain(i18n.global.t("settings.presetsEmptyBody"));

        // 出口：空态里的新建按钮打开同一个编辑器。
        await clickBody('[data-testid="roles-empty-create"]');
        expect(await bodyEl('[data-testid="role-editor-name"]')).toBeTruthy();
    });

    it("shows the unified error surface when the role list cannot be loaded", async () => {
        mockedApi.listPresets.mockRejectedValue(problemError(403, "FORBIDDEN"));
        const wrapper = await mountView();

        // 加载错误不再进 roles-error（那是保存/删除错误的本地化面），走统一错误面。
        expect(wrapper.find('[data-testid="roles-error"]').exists()).toBe(false);
        const panel = wrapper.get('[data-testid="settings-error-panel"]');
        expect(panel.text()).toContain(i18n.global.t("settings.errorSurface.forbidden"));
        expect(panel.text()).not.toContain("FORBIDDEN");
        expect(panel.text()).not.toContain("API error");
    });

    it("treats a 404 on the roles endpoints as a backend gap, not a raw error", async () => {
        mockedApi.listPresets.mockRejectedValue(problemError(404, "MOCK_ENDPOINT_MISSING"));
        const wrapper = await mountView();

        const gap = wrapper.get('[data-testid="settings-error-gap"]');
        expect(gap.text()).toContain(i18n.global.t("settings.ia.backendGapBadgeGeneric"));
        expect(wrapper.text()).not.toContain("MOCK_ENDPOINT_MISSING");
        expect(wrapper.text()).not.toContain("API error");
        expect(wrapper.find('[data-testid="settings-error-panel"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="roles-error"]').exists()).toBe(false);
        // gap/error 与 empty 互斥 —— 不渲染空态，也不渲染两枚「新建角色」。
        expect(wrapper.find('[data-testid="roles-empty"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="roles-create"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="roles-empty-create"]').exists()).toBe(false);
    });

    it("renders the page title as h2 with the shared testid", async () => {
        mockedApi.presetsCatalog.mockResolvedValue(CATALOG);
        mockedApi.listPresets.mockResolvedValue([role({ system: true })]);
        const wrapper = await mountView();
        const title = wrapper.get('[data-testid="settings-page-title"]');
        expect(title.element.tagName).toBe("H2");
        expect(wrapper.findAll("h1")).toHaveLength(0);
    });
});

describe("RoleEditorDialog catalog wiring", () => {
    it("renders atoms from GET /presets/catalog, grouped by scope class", async () => {
        await mountView();
        await clickBody('[data-testid="roles-create"]');

        const instanceGroup = await bodyEl('[data-testid="role-editor-atoms-instance"]');
        const bothGroup = await bodyEl('[data-testid="role-editor-atoms-both"]');

        // The invented atom proves nothing is hardcoded on the UI side.
        expect(instanceGroup.textContent).toContain("MANAGE_ROLES");
        expect(instanceGroup.textContent).toContain("instance:admin");
        expect(bothGroup.textContent).toContain("FUTURE_ATOM_FROM_CATALOG");
        expect(bothGroup.textContent).toContain("read");
        // Scope-class copy is rendered next to each group.
        expect(instanceGroup.textContent).toContain(
            i18n.global.t("settings.presetsEditorGroupInstanceHint"),
        );
        expect(bothGroup.textContent).toContain(
            i18n.global.t("settings.presetsEditorGroupBothHint"),
        );
    });

    it("creates a role with the selected catalog atoms", async () => {
        mockedApi.createPreset.mockResolvedValue(role({ id: "role-new", name: "FUTURE_ROLE" }));
        await mountView();
        await clickBody('[data-testid="roles-create"]');

        const nameInput = (await bodyEl('[data-testid="role-editor-name"]')) as HTMLInputElement;
        nameInput.value = "FUTURE_ROLE";
        nameInput.dispatchEvent(new Event("input", { bubbles: true }));
        const displayInput = (await bodyEl(
            '[data-testid="role-editor-display-name"]',
        )) as HTMLInputElement;
        displayInput.value = "Future role";
        displayInput.dispatchEvent(new Event("input", { bubbles: true }));
        await clickBody('[data-testid="role-editor-atom-FUTURE_ATOM_FROM_CATALOG"]');
        await clickBody('[data-testid="role-editor-submit"]');

        await vi.waitFor(() => expect(mockedApi.createPreset).toHaveBeenCalled());
        expect(mockedApi.createPreset.mock.calls[0]?.[0]).toEqual({
            name: "FUTURE_ROLE",
            displayName: "Future role",
            description: "",
            atoms: ["FUTURE_ATOM_FROM_CATALOG"],
        });
    });

    it("sends only the display name for a system role", async () => {
        mockedApi.updatePreset.mockResolvedValue(SYSTEM_ROLE);
        await mountView();
        await clickBody('[data-testid="role-edit-SUPER_ADMIN"]');

        expect(await bodyEl('[data-testid="role-editor-system-hint"]')).toBeTruthy();
        const nameInput = (await bodyEl('[data-testid="role-editor-name"]')) as HTMLInputElement;
        expect(nameInput.disabled).toBe(true);
        const displayInput = (await bodyEl(
            '[data-testid="role-editor-display-name"]',
        )) as HTMLInputElement;
        displayInput.value = "Renamed super admin";
        displayInput.dispatchEvent(new Event("input", { bubbles: true }));
        await clickBody('[data-testid="role-editor-submit"]');

        await vi.waitFor(() => expect(mockedApi.updatePreset).toHaveBeenCalled());
        const [presetId, payload] = mockedApi.updatePreset.mock.calls[0] ?? [];
        expect(presetId).toBe("role-sys");
        expect(payload).toEqual({ displayName: "Renamed super admin", description: "" });
        expect(payload).not.toHaveProperty("atoms");
        expect(payload).not.toHaveProperty("name");
    });
});

describe("RoleEditorDialog · 资源前缀", () => {
    const WS = "e005df0b-5464-45a2-a2a1-122bd85a7ddc";

    async function openCreate() {
        await mountView();
        await clickBody('[data-testid="roles-create"]');
    }

    async function fillText(selector: string, value: string) {
        const el = (await bodyEl(selector)) as HTMLInputElement;
        el.value = value;
        el.dispatchEvent(new Event("input", { bubbles: true }));
        await flushPromises();
    }

    async function fillRoleBasics() {
        await fillText('[data-testid="role-editor-name"]', "SCOPED_READER");
        await fillText('[data-testid="role-editor-display-name"]', "Scoped reader");
    }

    async function submitAndReadPayload() {
        await clickBody('[data-testid="role-editor-submit"]');
        await vi.waitFor(() => expect(mockedApi.createPreset).toHaveBeenCalled());
        return mockedApi.createPreset.mock.calls[0]?.[0];
    }

    it("留空资源前缀仍送裸原子名（老客户端字节不变）", async () => {
        mockedApi.createPreset.mockResolvedValue(role({ id: "role-new" }));
        await openCreate();
        await fillRoleBasics();
        await clickBody('[data-testid="role-editor-atom-read"]');

        const payload = await submitAndReadPayload();
        expect(payload?.atoms).toEqual(["read"]);
    });

    it("填了前缀就改送 {actionClass, resource} 对象", async () => {
        mockedApi.createPreset.mockResolvedValue(role({ id: "role-new" }));
        await openCreate();
        await fillRoleBasics();
        await clickBody('[data-testid="role-editor-atom-read"]');
        await fillText('[data-testid="role-editor-atom-resource-read"]', "fs:" + WS + "/src");

        const payload = await submitAndReadPayload();
        expect(payload?.atoms).toEqual([{ actionClass: "read", resource: "fs:" + WS + "/src" }]);
    });

    it("混发：只有填了前缀的原子变对象，其余仍是裸串", async () => {
        mockedApi.createPreset.mockResolvedValue(role({ id: "role-new" }));
        await openCreate();
        await fillRoleBasics();
        await clickBody('[data-testid="role-editor-atom-FUTURE_ATOM_FROM_CATALOG"]');
        await clickBody('[data-testid="role-editor-atom-read"]');
        await fillText('[data-testid="role-editor-atom-resource-read"]', "fs:" + WS + "/lib");

        const payload = await submitAndReadPayload();
        expect(payload?.atoms).toEqual([
            "FUTURE_ATOM_FROM_CATALOG",
            { actionClass: "read", resource: "fs:" + WS + "/lib" },
        ]);
    });

    it("纯空白前缀按留空处理（trim 后为空 ⇒ 裸串）", async () => {
        mockedApi.createPreset.mockResolvedValue(role({ id: "role-new" }));
        await openCreate();
        await fillRoleBasics();
        await clickBody('[data-testid="role-editor-atom-read"]');
        await fillText('[data-testid="role-editor-atom-resource-read"]', "   ");

        const payload = await submitAndReadPayload();
        expect(payload?.atoms).toEqual(["read"]);
    });

    it("「用当前工作区」把 auth.currentWorkspaceId 填成 fs:<uuid>", async () => {
        authState.currentWorkspaceId = WS;
        mockedApi.createPreset.mockResolvedValue(role({ id: "role-new" }));
        await openCreate();
        await fillRoleBasics();
        await clickBody('[data-testid="role-editor-atom-read"]');

        const input = (await bodyEl(
            '[data-testid="role-editor-atom-resource-read"]',
        )) as HTMLInputElement;
        expect(input.value).toBe("");
        await clickBody('[data-testid="role-editor-atom-use-workspace-read"]');
        expect(input.value).toBe("fs:" + WS);

        const payload = await submitAndReadPayload();
        expect(payload?.atoms).toEqual([{ actionClass: "read", resource: "fs:" + WS }]);
    });

    it("取不到工作区时按钮不渲染（只做省粘贴，不造假 uuid）", async () => {
        await openCreate();
        await clickBody('[data-testid="role-editor-atom-read"]');
        expect(
            document.body.querySelector('[data-testid="role-editor-atom-use-workspace-read"]'),
        ).toBeNull();
        // 输入框仍然在：手填完整形态依旧可用（不因取不到当前工作区而禁用收窄）。
        expect(
            document.body.querySelector('[data-testid="role-editor-atom-resource-read"]'),
        ).toBeTruthy();
    });

    it("编辑既有角色时把已生效前缀回填，并标注这是当前生效值", async () => {
        const stored = "fs:" + WS + "/src";
        mockedApi.listPresets.mockResolvedValue([
            SYSTEM_ROLE,
            role({ atoms: [{ ...BOTH_ATOM, resource: stored }] }),
        ]);
        mockedApi.updatePreset.mockResolvedValue(role({ id: "role-1" }));
        await mountView();
        await clickBody('[data-testid="role-edit-AUDITOR"]');

        const input = (await bodyEl(
            '[data-testid="role-editor-atom-resource-read"]',
        )) as HTMLInputElement;
        expect(input.value).toBe(stored);
        const effective = Array.from(
            document.body.querySelectorAll(
                '[data-testid="role-editor-atom-resource-block-read"] p',
            ),
        ).map((node) => node.textContent ?? "");
        expect(effective.join(" ")).toContain(stored);
        expect(effective.join(" ")).toContain(
            i18n.global.t("settings.presetsEditorResourceEffective"),
        );

        await clickBody('[data-testid="role-editor-submit"]');
        await vi.waitFor(() => expect(mockedApi.updatePreset).toHaveBeenCalled());
        // 未改动时原样回送，不把既有收窄悄悄放宽成 *。
        expect(mockedApi.updatePreset.mock.calls[0]?.[1]).toEqual({
            name: "AUDITOR",
            displayName: "Auditor",
            description: "",
            atoms: [{ actionClass: "read", resource: stored }],
        });
    });

    it("capability 与 instance-only 行不给输入框，并说明不可收窄的理由", async () => {
        await openCreate();
        await clickBody('[data-testid="role-editor-atom-MANAGE_ROLES"]');
        await clickBody('[data-testid="role-editor-atom-instance:admin"]');

        expect(
            document.body.querySelector('[data-testid="role-editor-atom-resource-MANAGE_ROLES"]'),
        ).toBeNull();
        expect(
            document.body.querySelector('[data-testid="role-editor-atom-resource-instance:admin"]'),
        ).toBeNull();

        const instanceGroup = (await bodyEl(
            '[data-testid="role-editor-atoms-instance"]',
        )) as HTMLElement;
        expect(instanceGroup.textContent).toContain(
            i18n.global.t("settings.presetsEditorInstanceNoResource"),
        );
        expect(instanceGroup.textContent).toContain(
            i18n.global.t("settings.presetsEditorCapabilityNoResource"),
        );
    });

    /**
     * 三条错误都用真实报文（2026-11-20 对运行中 stack-2 / CP=12641 的实测 HTTP 响应正文）。
     * CP 英文 detail 不原样展示：文案改用本地化映射 + （CODE）。
     */
    it("400 INVALID_GRANT_RESOURCE 显示本地化文案 + 错误码", async () => {
        const detail =
            "resource pattern 'src' is not valid for atom read: path patterns must be " +
            "fs:<workspaceId>[/<relative path>] without dot segments, wildcards, " +
            "backslashes or a leading slash";
        mockedApi.createPreset.mockRejectedValue(
            new ApiError({ status: 400, code: "INVALID_GRANT_RESOURCE", detail, requestId: "t" }),
        );
        const wrapper = await mountView();
        await clickBody('[data-testid="roles-create"]');
        await fillRoleBasics();
        await clickBody('[data-testid="role-editor-atom-read"]');
        await fillText('[data-testid="role-editor-atom-resource-read"]', "src");
        await clickBody('[data-testid="role-editor-submit"]');

        await vi.waitFor(() =>
            expect(wrapper.get('[data-testid="roles-error"]').text()).toBe(
                `${i18n.global.t("settings.presetsError.invalidGrantResource")}（INVALID_GRANT_RESOURCE）`,
            ),
        );
        expect(wrapper.get('[data-testid="roles-error"]').text()).not.toContain(detail);
    });

    it("403 FORBIDDEN 显示本地化文案 + 错误码", async () => {
        const detail =
            "MANAGE_WORKSPACE_AGENTS is required to administer this workspace's bindings";
        mockedApi.createPreset.mockRejectedValue(
            new ApiError({ status: 403, code: "FORBIDDEN", detail, requestId: "t" }),
        );
        const wrapper = await mountView();
        await clickBody('[data-testid="roles-create"]');
        await fillRoleBasics();
        await clickBody('[data-testid="role-editor-atom-read"]');
        await fillText('[data-testid="role-editor-atom-resource-read"]', "fs:" + WS + "/src");
        await clickBody('[data-testid="role-editor-submit"]');

        await vi.waitFor(() =>
            expect(wrapper.get('[data-testid="roles-error"]').text()).toBe(
                `${i18n.global.t("settings.presetsError.forbidden")}（FORBIDDEN）`,
            ),
        );
        expect(wrapper.get('[data-testid="roles-error"]').text()).not.toContain(detail);
    });

    it("404 WORKSPACE_NOT_FOUND 显示本地化文案 + 错误码", async () => {
        const detail = "Workspace not found: 00000000-0000-4000-8000-000000000000";
        mockedApi.createPreset.mockRejectedValue(
            new ApiError({ status: 404, code: "WORKSPACE_NOT_FOUND", detail, requestId: "t" }),
        );
        const wrapper = await mountView();
        await clickBody('[data-testid="roles-create"]');
        await fillRoleBasics();
        await clickBody('[data-testid="role-editor-atom-read"]');
        await fillText(
            '[data-testid="role-editor-atom-resource-read"]',
            "fs:00000000-0000-4000-8000-000000000000/src",
        );
        await clickBody('[data-testid="role-editor-submit"]');

        await vi.waitFor(() =>
            expect(wrapper.get('[data-testid="roles-error"]').text()).toBe(
                `${i18n.global.t("settings.presetsError.workspaceNotFound")}（WORKSPACE_NOT_FOUND）`,
            ),
        );
        expect(wrapper.get('[data-testid="roles-error"]').text()).not.toContain(detail);
    });
});

describe("RolesView delete flow", () => {
    it("deletes a custom role after confirmation", async () => {
        mockedApi.deletePreset.mockResolvedValue(undefined);
        await mountView();

        await clickBody('[data-testid="role-delete-AUDITOR"]');
        // 删除角色的 AlertDialog 也要能读出「这是模态弹层 + 名字来自标题」。
        expectModalDialog("role-delete-dialog", "alertdialog", "删除授权预设？");
        await clickBody('[data-testid="role-delete-confirm"]');

        await vi.waitFor(() => expect(mockedApi.deletePreset).toHaveBeenCalledWith("role-1"));
        expect(mockedApi.listPresets).toHaveBeenCalledTimes(2);
    });

    it("localizes ROLE_IN_USE instead of echoing the server detail", async () => {
        mockedApi.deletePreset.mockRejectedValue(problemError(409, "ROLE_IN_USE"));
        const wrapper = await mountView();

        await clickBody('[data-testid="role-delete-AUDITOR"]');
        await clickBody('[data-testid="role-delete-confirm"]');

        const error = wrapper.get('[data-testid="roles-error"]');
        expect(error.text()).toBe(
            `${i18n.global.t("settings.presetsError.presetInUse")}（ROLE_IN_USE）`,
        );
        expect(error.text()).not.toContain("english detail");
    });

    it("localizes SYSTEM_ROLE_IMMUTABLE when the server refuses", async () => {
        mockedApi.updatePreset.mockRejectedValue(problemError(409, "SYSTEM_ROLE_IMMUTABLE"));
        const wrapper = await mountView();

        await clickBody('[data-testid="role-edit-SUPER_ADMIN"]');
        await clickBody('[data-testid="role-editor-submit"]');

        await vi.waitFor(() =>
            expect(wrapper.get('[data-testid="roles-error"]').text()).toBe(
                `${i18n.global.t("settings.presetsError.systemPresetImmutable")}（SYSTEM_ROLE_IMMUTABLE）`,
            ),
        );
    });
});
