import { flushPromises, mount } from "@vue/test-utils";
import { describe, expect, it, vi, beforeEach } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import { api, ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import AgentRoleBindingsSection from "../AgentRoleBindingsSection.vue";
import { setSelectValue } from "../../../test-utils/select";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getWorkspaceAgents: vi.fn<typeof apiModule.api.getWorkspaceAgents>(),
            listAgentPrincipals: vi.fn<typeof apiModule.api.listAgentPrincipals>(),
            getAgentRoles: vi.fn<typeof apiModule.api.getAgentRoles>(),
            bindAgentRole: vi.fn<typeof apiModule.api.bindAgentRole>(),
            unbindAgentRole: vi.fn<typeof apiModule.api.unbindAgentRole>(),
            comparePresetGovernance: vi.fn<typeof apiModule.api.comparePresetGovernance>(),
            realignPresetGovernance: vi.fn<typeof apiModule.api.realignPresetGovernance>(),
        },
    };
});

const mockedApi = vi.mocked(api, true);
const PRESETS: apiModule.ApiPreset[] = [
    {
        id: "role-a",
        name: "AUDITOR",
        displayName: "Auditor",
        description: null,
        system: false,
        atoms: [{ name: "read", scopeClass: "both", capability: false, resource: "*" }],
        bindingCount: 0,
    },
    {
        id: "role-b",
        name: "EDITOR",
        displayName: "Editor",
        description: null,
        system: false,
        atoms: [{ name: "write", scopeClass: "both", capability: false, resource: "*" }],
        bindingCount: 0,
    },
    {
        id: "role-seed",
        name: "SEED",
        displayName: "Seed",
        description: null,
        system: true,
        atoms: [{ name: "read", scopeClass: "both", capability: false, resource: "*" }],
        bindingCount: 0,
    },
];

function binding(roleId: string, bindingId: string, isSystem = false): apiModule.AgentRoleBinding {
    return {
        bindingId,
        roleId,
        name: roleId,
        displayName: roleId,
        scopeType: "workspace",
        scopeId: "ws-1",
        scopeName: null,
        isSystem,
        atomSummary: [],
        atomCount: 0,
        atomsTruncated: false,
    };
}

function mountSection(scope: apiModule.ApiBindingScope = "workspace") {
    return mount(AgentRoleBindingsSection, {
        attachTo: document.body,
        props: {
            scope,
            scopeId: "ws-1",
            workspaceId: "ws-1",
            presets: PRESETS,
        },
        global: { plugins: [i18n] },
    });
}

beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
    mockedApi.getWorkspaceAgents.mockResolvedValue([
        {
            principalId: "agent-1",
            name: "Research Agent",
            origin: "USER",
            templateId: null,
            templateName: null,
            createdAt: "2026-11-05T00:00:00Z",
            permissionsSnapshot: [],
            bound: true,
            disabled: false,
        },
    ]);
    mockedApi.listAgentPrincipals.mockResolvedValue([
        { principalId: "agent-1", name: "Research Agent" },
    ]);
    mockedApi.getAgentRoles.mockResolvedValue([binding("role-seed", "seed-1", true)]);
    mockedApi.bindAgentRole.mockResolvedValue(undefined);
    mockedApi.unbindAgentRole.mockResolvedValue(undefined);
});

describe("AgentRoleBindingsSection", () => {
    it("loads an agent's bindings, saves an added role, and shows seed bindings as read-only", async () => {
        mockedApi.getAgentRoles
            .mockResolvedValueOnce([binding("role-seed", "seed-1", true)])
            .mockResolvedValueOnce([
                binding("role-seed", "seed-1", true),
                binding("role-b", "binding-b"),
            ]);
        const wrapper = mountSection();
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-preset-bindings-agent"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="agent-role-binding-remove-role-seed"]').exists()).toBe(
            false,
        );

        await setSelectValue(wrapper, '[data-testid="agent-preset-bindings-role"]', "role-b");
        await wrapper.find('[data-testid="agent-preset-bindings-add"]').trigger("click");
        await wrapper.find('[data-testid="agent-preset-bindings-save"]').trigger("click");
        await flushPromises();

        expect(mockedApi.bindAgentRole).toHaveBeenCalledWith("ws-1", "agent-1", "role-b");
        expect(mockedApi.unbindAgentRole).not.toHaveBeenCalled();
        expect(wrapper.emitted("notice")?.length).toBeGreaterThan(0);
    });

    it("unbinds a removed non-seed role", async () => {
        mockedApi.getAgentRoles
            .mockResolvedValueOnce([
                binding("role-seed", "seed-1", true),
                binding("role-a", "binding-a"),
            ])
            .mockResolvedValueOnce([binding("role-seed", "seed-1", true)]);
        const wrapper = mountSection();
        await flushPromises();

        await wrapper.find('[data-testid="agent-role-binding-remove-role-a"]').trigger("click");
        await wrapper.find('[data-testid="agent-preset-bindings-save"]').trigger("click");
        await flushPromises();

        expect(mockedApi.unbindAgentRole).toHaveBeenCalledWith("ws-1", "agent-1", "binding-a");
        expect(mockedApi.bindAgentRole).not.toHaveBeenCalled();
    });

    it("maps 409 ROLE_BINDING_EXCEEDS_CAP to localized copy + code, not the raw detail", async () => {
        mockedApi.getAgentRoles.mockResolvedValue([binding("role-seed", "seed-1", true)]);
        mockedApi.bindAgentRole.mockRejectedValue(
            new ApiError({
                status: 409,
                code: "ROLE_BINDING_EXCEEDS_CAP",
                detail: "cap exceeded: requires WRITE_SECRETS",
                requestId: "test",
            }),
        );
        const wrapper = mountSection();
        await flushPromises();

        await setSelectValue(wrapper, '[data-testid="agent-preset-bindings-role"]', "role-b");
        await wrapper.find('[data-testid="agent-preset-bindings-add"]').trigger("click");
        await wrapper.find('[data-testid="agent-preset-bindings-save"]').trigger("click");
        await flushPromises();

        const zh = i18n.global.getLocaleMessage("zh-Hans") as {
            settings: { presetsError: Record<string, string> };
        };
        const text = wrapper.get('[data-testid="agent-preset-bindings-error"]').text();
        expect(text).toBe(`${zh.settings.presetsError.generic}（ROLE_BINDING_EXCEEDS_CAP）`);
        expect(text).not.toContain("cap exceeded: requires WRITE_SECRETS");
    });

    it("localizes 409 AGENT_PRINCIPAL_FORBIDDEN_ATOMS instead of echoing the English detail", async () => {
        mockedApi.bindAgentRole.mockRejectedValue(
            new ApiError({
                status: 409,
                code: "AGENT_PRINCIPAL_FORBIDDEN_ATOMS",
                detail: "role carries atoms an agent principal may never hold: credential.use,instance:admin",
                requestId: "test",
            }),
        );
        const wrapper = mountSection();
        await flushPromises();

        await setSelectValue(wrapper, '[data-testid="agent-preset-bindings-role"]', "role-b");
        await wrapper.find('[data-testid="agent-preset-bindings-add"]').trigger("click");
        await wrapper.find('[data-testid="agent-preset-bindings-save"]').trigger("click");
        await flushPromises();

        const text = wrapper.get('[data-testid="agent-preset-bindings-error"]').text();
        const zh = i18n.global.getLocaleMessage("zh-Hans") as {
            settings: { presetsError: Record<string, string> };
        };
        const en = i18n.global.getLocaleMessage("en") as {
            settings: { presetsError: Record<string, string> };
        };
        expect(text).toBe(
            `${zh.settings.presetsError.agentPresetForbiddenAtoms}（AGENT_PRINCIPAL_FORBIDDEN_ATOMS）`,
        );
        expect(text).not.toContain("credential.use");
        expect(en.settings.presetsError.agentPresetForbiddenAtoms).toBeTruthy();
    });

    it("uses the instance authorization context (no workspace query) for instance scope", async () => {
        mountSection("instance");
        await flushPromises();

        expect(mockedApi.listAgentPrincipals).toHaveBeenCalledWith();
        expect(mockedApi.getWorkspaceAgents).not.toHaveBeenCalled();
        expect(mockedApi.getAgentRoles).toHaveBeenCalledWith(null, "agent-1");
    });
});

/**
 * （RBAC-3 P0-1②③，cp-1 408 盘点第 3 张）。
 * ② 角色可选性必须消费服务端 `agentPrincipalForbidden`，不能只看 scopeClass：
 *  持 MANAGE_ROLES 的调用方拿的是**全量**预设（openapi listPresets 描述），禁用原子预设会混进选择器，
 *  选中后必然 409 AGENT_PRINCIPAL_FORBIDDEN_ATOMS。
 * ③ 保存必须**先绑后解**：旧写法先解绑，绑定失败就把主体留在**零角色**态（权限被抹）。
 */
describe("AgentRoleBindingsSection", () => {
    const FORBIDDEN_ROLE: apiModule.ApiPreset = {
        id: "role-forbidden",
        name: "HUMAN_ONLY",
        displayName: "Human only",
        description: null,
        system: false,
        atoms: [
            {
                name: "instance:admin",
                scopeClass: "both",
                capability: true,
                resource: "*",
                agentPrincipalForbidden: true,
            },
        ],
        bindingCount: 0,
    };

    it("② 含禁用原子的角色不出现在可选列表（消费服务端标记，不本地重算）", async () => {
        const wrapper = mount(AgentRoleBindingsSection, {
            attachTo: document.body,
            props: {
                scope: "workspace",
                scopeId: "ws-1",
                workspaceId: "ws-1",
                presets: [...PRESETS, FORBIDDEN_ROLE],
            },
            global: { plugins: [i18n] },
        });
        await flushPromises();
        const values = wrapper
            .findAllComponents({ name: "SelectItem" })
            .map((item) => item.props("value"));
        expect(values).toContain("role-a");
        expect(values).not.toContain("role-forbidden");
    });

    it("③ 绑定失败时不得已经解绑（先绑后解，失败保留旧角色）", async () => {
        mockedApi.getAgentRoles.mockResolvedValue([binding("role-b", "binding-b")]);
        mockedApi.bindAgentRole.mockRejectedValue(
            new ApiError({
                status: 409,
                code: "AGENT_PRINCIPAL_FORBIDDEN_ATOMS",
                detail: "no",
                requestId: "test",
            }),
        );
        const wrapper = mountSection();
        await flushPromises();
        await wrapper.get('[data-testid="agent-role-binding-remove-role-b"]').trigger("click");
        await setSelectValue(wrapper, '[data-testid="agent-preset-bindings-role"]', "role-a");
        await wrapper.get('[data-testid="agent-preset-bindings-add"]').trigger("click");
        await wrapper.get('[data-testid="agent-preset-bindings-save"]').trigger("click");
        await flushPromises();
        expect(mockedApi.bindAgentRole).toHaveBeenCalled();
        expect(mockedApi.unbindAgentRole).not.toHaveBeenCalled();
    });
});
