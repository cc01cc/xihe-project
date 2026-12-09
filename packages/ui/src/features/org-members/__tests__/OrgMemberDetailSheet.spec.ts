import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { defineComponent, h, nextTick } from "vue";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import type { ApiOrgUnitMember } from "../../../composables/api";
import { i18n } from "../../../i18n";
import { expectModalDialog } from "../../../test-utils/modalDialog";
import OrgMemberAccessSection from "../components/OrgMemberAccessSection.vue";
import OrgMemberDetailSheet from "../components/OrgMemberDetailSheet.vue";
import OrgMemberInstanceAgentSection from "../components/OrgMemberInstanceAgentSection.vue";
import OrgMemberWorkspaceSection from "../components/OrgMemberWorkspaceSection.vue";

const routerPush = vi.hoisted(() => vi.fn<(location: unknown) => Promise<void>>());
vi.mock("vue-router", () => ({ useRouter: () => ({ push: routerPush }) }));

const apiState = vi.hoisted(() => ({
    listWorkspaces: vi.fn<() => Promise<unknown>>(),
    getBindings: vi.fn<(scope: string) => Promise<unknown>>(),
    listPresets: vi.fn<() => Promise<unknown>>(),
    presetsCatalog: vi.fn<() => Promise<unknown>>(),
    replaceBindings:
        vi.fn<(scope: string, scopeId: string | null, rows: unknown[]) => Promise<unknown>>(),
    getMemberEffectivePermissions:
        vi.fn<(workspaceId: string, memberId: string) => Promise<unknown>>(),
    addWorkspaceMember: vi.fn<(workspaceId: string, input: unknown) => Promise<unknown>>(),
    removeWorkspaceMember: vi.fn<(workspaceId: string, memberId: string) => Promise<unknown>>(),
    updateWorkspaceAgentCap: vi.fn<(workspaceId: string, memberId: string) => Promise<unknown>>(),
    deleteWorkspaceAgent: vi.fn<(workspaceId: string, memberId: string) => Promise<unknown>>(),
    getWorkspaceAgentEffectiveCap:
        vi.fn<(workspaceId: string, memberId: string) => Promise<unknown>>(),
    getAgentPrincipal: vi.fn<(memberId: string) => Promise<unknown>>(),
    request: vi.fn<(path: string) => Promise<unknown>>(),
}));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: apiState.request as unknown as typeof actual.request,
        api: {
            ...actual.api,
            listWorkspaces: apiState.listWorkspaces,
            getBindings: apiState.getBindings,
            listPresets: apiState.listPresets,
            presetsCatalog: apiState.presetsCatalog,
            replaceBindings: apiState.replaceBindings,
            getMemberEffectivePermissions: apiState.getMemberEffectivePermissions,
            addWorkspaceMember: apiState.addWorkspaceMember,
            removeWorkspaceMember: apiState.removeWorkspaceMember,
            updateWorkspaceAgentCap: apiState.updateWorkspaceAgentCap,
            deleteWorkspaceAgent: apiState.deleteWorkspaceAgent,
            getWorkspaceAgentEffectiveCap: apiState.getWorkspaceAgentEffectiveCap,
            getAgentPrincipal: apiState.getAgentPrincipal,
        },
    };
});

const authState = vi.hoisted(() => ({
    canManageRoles: true,
    isAuthenticated: true,
    hasInstanceAdminCapability: true,
    selfPermissionsStatus: "ready" as "idle" | "loading" | "ready" | "error",
    ensureSelfPermissions: vi.fn<() => Promise<boolean>>(),
    hasInstanceAtom: vi.fn<(atom: string) => boolean>(),
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        ensureSelfPermissions: authState.ensureSelfPermissions,
        hasInstanceAtom: authState.hasInstanceAtom,
        get canManageRoles() {
            return authState.canManageRoles;
        },
        get isAuthenticated() {
            return authState.isAuthenticated;
        },
        get hasInstanceAdminCapability() {
            return authState.hasInstanceAdminCapability;
        },
        get selfPermissionsStatus() {
            return authState.selfPermissionsStatus;
        },
    }),
}));

const HUMAN: ApiOrgUnitMember = {
    memberKind: "human",
    memberId: "m-alice",
    orgUnitId: "u-root",
    displayName: "alice",
};

const BOT: ApiOrgUnitMember = {
    memberKind: "agent_principal",
    memberId: "m-bot",
    orgUnitId: "u-child",
    displayName: "codebot",
    origin: "USER",
};

const WORKSPACES = [
    { id: "w-1", name: "研发工作区" },
    { id: "w-2", name: "运营工作区" },
    { id: "w-3", name: "设计工作区" },
    { id: "w-4", name: "文档工作区" },
    { id: "w-5", name: "测试工作区" },
    { id: "w-6", name: "第六个工作区" },
    { id: "w-7", name: "第七个工作区" },
];

const PRESETS = [
    {
        id: "r-1",
        name: "WS_OWNER",
        displayName: "工作区所有者",
        description: null,
        system: true,
        atoms: [
            {
                name: "MANAGE_ROLES",
                scopeClass: "instance" as const,
                capability: true,
                resource: "*",
                displayName: "管理权限",
                description: "允许创建、修改和绑定授权预设。",
            },
        ],
        bindingCount: 1,
    },
    {
        id: "r-2",
        name: "MANAGER",
        displayName: "工作区管理员",
        description: null,
        system: true,
        atoms: [],
        bindingCount: 1,
    },
    {
        id: "r-3",
        name: "VIEWER",
        displayName: "只读成员",
        description: null,
        system: true,
        atoms: [],
        bindingCount: 1,
    },
];

const BINDINGS = {
    scopeType: "instance",
    scopeId: null,
    bindings: [
        {
            id: "b-1",
            subjectType: "user",
            subjectId: "m-alice",
            roleId: "r-1",
            roleName: "WS_OWNER",
            grantedBy: null,
            grantedAt: null,
        },
        {
            id: "b-2",
            subjectType: "user",
            subjectId: "m-alice",
            roleId: "r-2",
            roleName: "MANAGER",
            grantedBy: null,
            grantedAt: null,
        },
        {
            id: "b-3",
            subjectType: "user",
            subjectId: "m-other",
            roleId: "r-1",
            roleName: "WS_OWNER",
            grantedBy: null,
            grantedAt: null,
        },
    ],
};

function projection(workspaceIds: string[]) {
    return {
        userId: HUMAN.memberId,
        instanceCapabilities: [],
        instancePermissions: [],
        workspaces: workspaceIds.map((workspaceId) => ({
            workspaceId,
            workspaceRole: workspaceId === "w-1" ? "OWNER" : "EDITOR",
            workspaceAdmin: false,
            permissions: [{ actionClass: "MANAGE_ROLES", resource: "*" }],
        })),
    };
}

function agentCap(workspaceId: string) {
    return {
        principalId: BOT.memberId,
        workspaceId,
        effectiveCap: [{ actionClass: "MANAGE_ROLES", resource: "*" }],
        capSource: { binding: "binding-snapshot" },
        provenance: { principalGrantIds: [], bindingGrantIds: [], grantSources: {} },
        defaultGrants: { readFace: [] },
        bound: true,
    };
}

const PRINCIPAL = {
    principalId: BOT.memberId,
    name: "codebot",
    origin: "USER",
    templateId: null,
    templateName: null,
    createdAt: "2026-11-30T00:00:00Z",
    disabled: false,
    defaultModelProvider: "openai",
    defaultModelName: "gpt-test",
    allowedModels: null,
    hooks: null,
    contextPolicy: null,
    delegationPolicy: null,
    acceptsDelegation: true,
    systemPrompt: null,
};

const sectionStub = (name: string, testid: string) =>
    defineComponent({
        name,
        props: {
            member: {
                type: Object,
                default: null,
            },
        },
        setup: () => () => h("section", { "data-testid": testid }),
    });

const shellStubs = {
    OrgMemberAccessSection: sectionStub("OrgMemberAccessSection", "access-section-stub"),
    OrgMemberWorkspaceSection: sectionStub("OrgMemberWorkspaceSection", "workspace-section-stub"),
    OrgMemberInstanceAgentSection: sectionStub(
        "OrgMemberInstanceAgentSection",
        "instance-agent-section-stub",
    ),
};

let wrappers: VueWrapper[] = [];

function track<T extends VueWrapper>(wrapper: T): T {
    wrappers.push(wrapper);
    return wrapper;
}

function q(testid: string): HTMLElement | null {
    return document.querySelector(`[data-testid="${testid}"]`);
}

function mountSheet(member: ApiOrgUnitMember | null, props: Record<string, unknown> = {}) {
    return track(
        mount(OrgMemberDetailSheet, {
            props: {
                member,
                open: true,
                unitName: "研发部",
                canChangeRole: true,
                canRemove: true,
                ...props,
            },
            attachTo: document.body,
            global: { plugins: [i18n], stubs: shellStubs },
        }),
    );
}

function mountSection(
    component:
        | typeof OrgMemberAccessSection
        | typeof OrgMemberWorkspaceSection
        | typeof OrgMemberInstanceAgentSection,
    member: ApiOrgUnitMember,
) {
    return track(
        mount(component, {
            props: { member },
            attachTo: document.body,
            global: { plugins: [i18n] },
        }),
    );
}

beforeEach(() => {
    for (const fn of Object.values(apiState)) fn.mockReset();
    authState.canManageRoles = true;
    authState.isAuthenticated = true;
    authState.hasInstanceAdminCapability = true;
    authState.selfPermissionsStatus = "ready";
    authState.ensureSelfPermissions.mockReset();
    authState.hasInstanceAtom.mockReset();
    routerPush.mockReset();
    authState.ensureSelfPermissions.mockResolvedValue(true);
    authState.hasInstanceAtom.mockReturnValue(true);
    routerPush.mockResolvedValue(undefined);
    apiState.request.mockResolvedValue({ username: "alice" });
    apiState.listWorkspaces.mockResolvedValue(WORKSPACES.slice(0, 2));
    apiState.getBindings.mockResolvedValue(BINDINGS);
    apiState.listPresets.mockResolvedValue(PRESETS);
    apiState.presetsCatalog.mockResolvedValue({
        atoms: [
            {
                name: "MANAGE_ROLES",
                scopeClass: "instance",
                capability: false,
                resource: "*",
                displayName: "管理角色与绑定",
                description: "允许创建、修改和绑定授权预设。",
            },
        ],
        scopes: ["instance", "workspace"],
        defaultGrants: [],
    });
    apiState.replaceBindings.mockResolvedValue(BINDINGS);
    apiState.getMemberEffectivePermissions.mockResolvedValue(projection(["w-1"]));
    apiState.addWorkspaceMember.mockResolvedValue({});
    apiState.removeWorkspaceMember.mockResolvedValue({});
    apiState.updateWorkspaceAgentCap.mockResolvedValue({});
    apiState.deleteWorkspaceAgent.mockResolvedValue({});
    apiState.getWorkspaceAgentEffectiveCap.mockImplementation((workspaceId: string) =>
        Promise.resolve(agentCap(workspaceId)),
    );
    apiState.getAgentPrincipal.mockResolvedValue(PRINCIPAL);
});

afterEach(() => {
    wrappers.forEach((wrapper) => wrapper.unmount());
    wrappers = [];
    document.body.innerHTML = "";
    vi.clearAllMocks();
});

describe("OrgMemberDetailSheet shell", () => {
    it("human branch renders identity, permission pack, workspace and actions; agent-only section stays absent", async () => {
        mountSheet(HUMAN);
        await flushPromises();

        expectModalDialog(
            "org-member-detail-dialog",
            "dialog",
            i18n.global.t("orgMembers.detailTitle"),
        );
        expect(q("org-member-detail-name")?.textContent).toContain("alice");
        expect(q("org-member-detail-kind")?.textContent).toContain(
            i18n.global.t("orgMembers.kindHuman"),
        );
        expect(q("org-member-detail-id")?.textContent).toContain("m-alice");
        expect(q("org-member-detail-unit-name")?.textContent).toContain("研发部");
        expect(q("org-member-detail-unit-cost")?.textContent).toContain(
            i18n.global.t("orgMembers.detailUnitCost"),
        );

        expect(q("access-section-stub")).toBeTruthy();
        expect(q("workspace-section-stub")).toBeTruthy();
        expect(q("instance-agent-section-stub")).toBeNull();
        expect(q("org-member-detail-actions")).toBeTruthy();
        expect(q("org-member-detail-change-role")).toBeTruthy();
        expect(q("org-member-detail-remove")).toBeTruthy();
    });

    it("agent branch keeps the workspace section but swaps the human permission pack for agent configuration", async () => {
        mountSheet(BOT, { unitName: "平台组" });
        await flushPromises();

        expect(q("org-member-detail-name")?.textContent).toContain("codebot");
        expect(q("org-member-detail-kind")?.textContent).toContain(
            i18n.global.t("orgMembers.kindAgent"),
        );
        expect(q("org-member-detail-id")?.textContent).toContain("m-bot");
        expect(q("org-member-detail-unit-name")?.textContent).toContain("平台组");

        expect(q("access-section-stub")).toBeNull();
        expect(q("instance-agent-section-stub")).toBeTruthy();
        expect(q("workspace-section-stub")).toBeTruthy();
        expect(q("org-member-detail-change-role")).toBeNull();
        expect(q("org-member-detail-remove")).toBeTruthy();
    });

    it("honours write guards without hiding the read-only detail", async () => {
        mountSheet(HUMAN, {
            canChangeRole: false,
            canRemove: false,
            blockedReason: "当前角色不可修改",
        });
        await flushPromises();

        expect(q("org-member-detail-change-role")).toBeNull();
        expect(q("org-member-detail-remove")).toBeNull();
        expect(q("org-member-detail-blocked-reason")?.textContent).toContain("当前角色不可修改");
        expect(q("org-member-detail-name")?.textContent).toContain("alice");
    });

    it("action buttons only forward intent; the sheet itself does not issue writes", async () => {
        const wrapper = mountSheet(HUMAN);
        await flushPromises();

        (q("org-member-detail-change-role") as HTMLButtonElement).click();
        (q("org-member-detail-remove") as HTMLButtonElement).click();
        await nextTick();

        expect(wrapper.emitted("change-role")?.[0]?.[0]).toMatchObject({ memberId: "m-alice" });
        expect(wrapper.emitted("remove")?.[0]?.[0]).toMatchObject({ memberId: "m-alice" });
        expect(wrapper.emitted("update:open")).toBeUndefined();
        expect(apiState.replaceBindings).not.toHaveBeenCalled();
        expect(apiState.removeWorkspaceMember).not.toHaveBeenCalled();
    });

    it("a null member leaves only the dialog shell and an explicit empty state", async () => {
        mountSheet(null);
        await flushPromises();

        expect(q("org-member-detail-empty")?.textContent).toContain(
            i18n.global.t("orgMembers.selectUnit"),
        );
        expect(q("org-member-detail")).toBeNull();
    });
});

describe("OrgMemberAccessSection permission packs", () => {
    it("loads instance bindings, selects this member's packs and keeps internal role names out of the copy", async () => {
        mountSection(OrgMemberAccessSection, HUMAN);
        await flushPromises();

        expect(authState.ensureSelfPermissions).toHaveBeenCalledTimes(1);
        expect(apiState.getBindings).toHaveBeenCalledWith("instance");
        expect(apiState.listPresets).toHaveBeenCalledTimes(1);
        expect(q("org-member-detail-permission-pack-pick-r-1")?.getAttribute("aria-checked")).toBe(
            "true",
        );
        expect(q("org-member-detail-permission-pack-pick-r-2")?.getAttribute("aria-checked")).toBe(
            "true",
        );
        expect(q("org-member-detail-permission-pack-pick-r-3")?.getAttribute("aria-checked")).toBe(
            "false",
        );
        expect(document.body.textContent).toContain("工作区所有者");
        expect(document.body.textContent).not.toContain("WS_OWNER");
        expect(q("org-member-detail-permission-pack-r-1")?.textContent).toContain(
            i18n.global.t("orgMembers.detailPackAtomCount", { count: 1 }),
        );
    });

    it("saves a member-only diff while carrying other subjects' bindings back unchanged", async () => {
        mountSection(OrgMemberAccessSection, HUMAN);
        await flushPromises();

        (q("org-member-detail-permission-pack-pick-r-2") as HTMLElement).click();
        await flushPromises();
        (q("org-member-detail-permission-pack-save") as HTMLButtonElement).click();
        await flushPromises();

        expect(apiState.replaceBindings).toHaveBeenCalledTimes(1);
        const [scope, scopeId, rows] = (apiState.replaceBindings.mock.calls[0] ?? []) as [
            string,
            string | null,
            Array<{ subjectId: string; roleId: string }>,
        ];
        expect(scope).toBe("instance");
        expect(scopeId).toBeNull();
        expect(
            rows
                .filter((row) => row.subjectId === HUMAN.memberId)
                .map((row) => row.roleId)
                .sort(),
        ).toEqual(["r-1"]);
        expect(rows).toEqual(
            expect.arrayContaining([
                expect.objectContaining({ subjectId: "m-other", roleId: "r-1" }),
            ]),
        );
    });

    it("gates before loading when the caller cannot manage instance roles", async () => {
        authState.canManageRoles = false;
        mountSection(OrgMemberAccessSection, HUMAN);
        await flushPromises();

        expect(q("org-member-detail-permission-pack-gated")?.textContent).toContain(
            i18n.global.t("orgMembers.detailPackGated"),
        );
        expect(apiState.getBindings).not.toHaveBeenCalled();
        expect(apiState.listPresets).not.toHaveBeenCalled();
    });

    it("keeps unread and API-error states distinct from a member having no permission", async () => {
        authState.ensureSelfPermissions.mockResolvedValue(false);
        mountSection(OrgMemberAccessSection, HUMAN);
        await flushPromises();

        expect(q("org-member-detail-permission-pack-unread")?.textContent).toContain(
            i18n.global.t("orgMembers.detailPackUnread"),
        );
        expect(apiState.getBindings).not.toHaveBeenCalled();
        wrappers.forEach((wrapper) => wrapper.unmount());
        wrappers = [];
        document.body.innerHTML = "";

        authState.ensureSelfPermissions.mockResolvedValue(true);
        apiState.getBindings.mockRejectedValue(
            new ApiError({
                status: 502,
                code: "BINDINGS_UNAVAILABLE",
                detail: "bindings unavailable",
                requestId: "req-access",
            }),
        );
        mountSection(OrgMemberAccessSection, HUMAN);
        await flushPromises();

        expect(q("org-member-detail-permission-pack-error")?.textContent).toContain(
            i18n.global.t("orgMembers.detailPackError"),
        );
    });
});

describe("OrgMemberWorkspaceSection", () => {
    it("uses one server projection to resolve every human workspace and renders the three permission columns", async () => {
        apiState.listWorkspaces.mockResolvedValue(WORKSPACES);
        apiState.getMemberEffectivePermissions.mockResolvedValue(projection(["w-1", "w-2"]));
        mountSection(OrgMemberWorkspaceSection, HUMAN);
        await flushPromises();

        expect(apiState.listWorkspaces).toHaveBeenCalledTimes(1);
        expect(apiState.getMemberEffectivePermissions).toHaveBeenCalledTimes(1);
        expect(apiState.getMemberEffectivePermissions).toHaveBeenCalledWith("w-1", "m-alice");
        expect(q("org-member-detail-workspace-w-1")).toBeTruthy();
        expect(q("org-member-detail-workspace-w-2")).toBeTruthy();
        expect(q("org-member-detail-workspace-w-3")).toBeNull();
        expect(q("org-member-detail-workspaces-probe")?.textContent).toContain(
            i18n.global.t("orgMembers.detailWorkspacesProbe", {
                checked: 7,
                total: 7,
            }),
        );
        expect(q("org-member-detail-workspaces-probe-more")).toBeNull();
        expect(q("org-member-detail-workspace-w-1")?.textContent).toContain(
            i18n.global.t("orgMembers.detailWorkspacesPack", { name: "工作区所有者" }),
        );
        expect(
            q("org-member-detail-workspace-w-1")?.querySelector(
                '[data-testid="org-member-detail-perm-self"]',
            ),
        ).toBeTruthy();
        expect(
            q("org-member-detail-workspace-w-1")?.querySelector(
                '[data-testid="org-member-detail-perm-ceiling"]',
            ),
        ).toBeTruthy();
        expect(
            q("org-member-detail-workspace-w-1")?.querySelector(
                '[data-testid="org-member-detail-perm-effective"]',
            ),
        ).toBeTruthy();
        expect(
            q("org-member-detail-workspace-w-1")?.querySelector(
                '[data-testid="org-member-detail-perm-effective"]',
            )?.innerHTML,
        ).toContain("允许创建、修改和绑定授权预设。");
        expect((q("org-member-detail-workspaces-pick-w-1") as HTMLInputElement).disabled).toBe(
            true,
        );
        expect((q("org-member-detail-workspaces-pick-w-3") as HTMLInputElement).disabled).toBe(
            false,
        );
    });

    it("adds a human through the username write path and refreshes that workspace row from the projection", async () => {
        apiState.getMemberEffectivePermissions.mockImplementation((workspaceId: string) =>
            Promise.resolve(projection(workspaceId === "w-2" ? ["w-1", "w-2"] : ["w-1"])),
        );
        mountSection(OrgMemberWorkspaceSection, HUMAN);
        await flushPromises();

        (q("org-member-detail-workspaces-pick-w-2") as HTMLInputElement).click();
        await flushPromises();
        expect((q("org-member-detail-workspaces-add-submit") as HTMLButtonElement).disabled).toBe(
            false,
        );
        (q("org-member-detail-workspaces-add-submit") as HTMLButtonElement).click();
        await flushPromises();

        expect(apiState.request).toHaveBeenCalledWith("/users/m-alice");
        expect(apiState.addWorkspaceMember).toHaveBeenCalledWith("w-2", {
            username: "alice",
            role: "EDITOR",
        });
        expect(apiState.getMemberEffectivePermissions).toHaveBeenCalledWith("w-2", "m-alice");
        expect(q("org-member-detail-workspace-w-2")).toBeTruthy();
    });

    it("requires an inline confirmation before removing a workspace membership", async () => {
        mountSection(OrgMemberWorkspaceSection, HUMAN);
        await flushPromises();

        (q("org-member-detail-workspace-remove-w-1") as HTMLElement).click();
        await nextTick();
        expect(apiState.removeWorkspaceMember).not.toHaveBeenCalled();
        expect(q("org-member-detail-workspace-remove-confirm-w-1")).toBeTruthy();

        (q("org-member-detail-workspace-remove-confirm-w-1") as HTMLButtonElement).click();
        await flushPromises();

        expect(apiState.removeWorkspaceMember).toHaveBeenCalledWith("w-1", "m-alice");
        expect(q("org-member-detail-workspace-w-1")).toBeNull();
        expect((q("org-member-detail-workspaces-pick-w-1") as HTMLInputElement).disabled).toBe(
            false,
        );
    });

    it("opens the current workbench path and keeps the agent deep-link query only for agents", async () => {
        mountSection(OrgMemberWorkspaceSection, HUMAN);
        await flushPromises();
        (q("org-member-detail-workspace-open-w-1") as HTMLElement).click();
        await flushPromises();
        expect(routerPush).toHaveBeenLastCalledWith({ path: "/workbench/w-1" });

        wrappers.forEach((wrapper) => wrapper.unmount());
        wrappers = [];
        document.body.innerHTML = "";
        routerPush.mockClear();

        mountSection(OrgMemberWorkspaceSection, BOT);
        await flushPromises();
        (q("org-member-detail-workspace-open-w-1") as HTMLElement).click();
        await flushPromises();
        expect(routerPush).toHaveBeenLastCalledWith({
            path: "/workbench/w-1",
            query: { agent: "m-bot" },
        });
    });

    it("probes agents in batches of five and appends the rest only on explicit request", async () => {
        apiState.listWorkspaces.mockResolvedValue(WORKSPACES);
        mountSection(OrgMemberWorkspaceSection, BOT);
        await flushPromises();

        expect(apiState.getWorkspaceAgentEffectiveCap).toHaveBeenCalledTimes(5);
        expect(apiState.listPresets).not.toHaveBeenCalled();
        expect(apiState.presetsCatalog).toHaveBeenCalledTimes(1);
        expect(q("org-member-detail-workspaces-probe-more")).toBeTruthy();

        (q("org-member-detail-workspaces-probe-more") as HTMLButtonElement).click();
        await flushPromises();

        expect(apiState.getWorkspaceAgentEffectiveCap).toHaveBeenCalledTimes(7);
        expect(q("org-member-detail-workspaces-probe-more")).toBeNull();
        expect(q("org-member-detail-workspace-w-7")).toBeTruthy();
    });

    it("renders a workspace-list read failure as an error, not as an empty membership set", async () => {
        apiState.listWorkspaces.mockRejectedValue(new Error("workspace list unavailable"));
        mountSection(OrgMemberWorkspaceSection, HUMAN);
        await flushPromises();

        expect(q("org-member-detail-workspaces-error")?.textContent).toContain(
            i18n.global.t("orgMembers.detailWorkspacesLoadError"),
        );
        expect(q("org-member-detail-workspaces-empty")).toBeNull();
    });
});

describe("OrgMemberInstanceAgentSection", () => {
    it("loads the agent summary and exposes detail and template actions when the write gate allows them", async () => {
        mountSection(OrgMemberInstanceAgentSection, BOT);
        await flushPromises();

        expect(apiState.getAgentPrincipal).toHaveBeenCalledWith("m-bot");
        expect(q("org-member-detail-instance-agent-model")?.textContent).toContain(
            "openai / gpt-test",
        );
        expect(q("org-member-detail-agent-origin")?.textContent).toContain(
            i18n.global.t("agentPrincipalDetail.originUser"),
        );
        expect(q("org-member-detail-instance-agent-skills")).toBeNull();
        expect(q("org-member-detail-instance-agent-detail")).toBeTruthy();
        expect((q("org-member-detail-agent-clone") as HTMLButtonElement).disabled).toBe(false);
        expect((q("org-member-detail-agent-save-as-template") as HTMLButtonElement).disabled).toBe(
            false,
        );
        expect(q("org-member-detail-agent-skills-gate")).toBeNull();
        expect(authState.hasInstanceAtom).toHaveBeenCalledWith("MANAGE_AGENT_PRINCIPALS");
    });

    it("keeps template writes disabled while the permission projection is still loading", async () => {
        authState.selfPermissionsStatus = "loading";
        mountSection(OrgMemberInstanceAgentSection, BOT);
        await flushPromises();

        expect(q("org-member-detail-instance-agent")).toBeTruthy();
        expect(q("org-member-detail-instance-agent-detail")).toBeTruthy();
        expect((q("org-member-detail-agent-clone") as HTMLButtonElement).disabled).toBe(true);
        expect(q("org-member-detail-agent-skills-gate")?.getAttribute("data-gate-state")).toBe(
            "loading",
        );
    });

    it("hides the entire agent section after the gate proves the action atom is absent", async () => {
        authState.hasInstanceAtom.mockReturnValue(false);
        mountSection(OrgMemberInstanceAgentSection, BOT);
        await flushPromises();

        expect(q("org-member-detail-instance-agent")).toBeNull();
        expect(apiState.getAgentPrincipal).toHaveBeenCalledWith("m-bot");
    });

    it("distinguishes a deleted principal from an unreadable principal", async () => {
        apiState.getAgentPrincipal.mockRejectedValueOnce(
            new ApiError({
                status: 404,
                code: "AGENT_PRINCIPAL_NOT_FOUND",
                detail: "missing",
                requestId: "req-agent-missing",
            }),
        );
        mountSection(OrgMemberInstanceAgentSection, BOT);
        await flushPromises();

        expect(q("org-member-detail-instance-agent-missing")?.textContent).toContain(
            i18n.global.t("orgMembers.agentAbilityMissing"),
        );
        expect(q("org-member-detail-instance-agent-failed")).toBeNull();
    });
});
