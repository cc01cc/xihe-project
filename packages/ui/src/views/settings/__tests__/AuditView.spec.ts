import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import type { RouteLocationNormalizedLoaded } from "vue-router";
import { i18n } from "../../../i18n";
import type * as apiModule from "../../../composables/api";
import type { AuditInstanceEntry, AuditInstanceListResponse } from "../../../types/auditInstance";

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<() => void>(),
        replace: vi.fn<() => void>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    useRoute: () =>
        ({
            name: "settings-audit",
            path: "/settings/audit",
            params: {},
            query: {},
            hash: "",
            fullPath: "/settings/audit",
            matched: [],
            redirectedFrom: undefined,
            meta: {},
        }) as RouteLocationNormalizedLoaded,
    useRouter: () => ({
        push: vi.fn<(location: unknown) => Promise<void>>(),
        replace: vi.fn<(location: unknown) => Promise<void>>(),
    }),
    RouterLink: { template: "<a><slot /></a>" },
}));

const mocks = vi.hoisted(() => ({
    listAuditInstance: vi.fn<typeof apiModule.api.listAuditInstance>(),
    hasInstanceAdminCapability: true,
}));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: { ...actual.api, listAuditInstance: mocks.listAuditInstance },
    };
});

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        get hasInstanceAdminCapability() {
            return mocks.hasInstanceAdminCapability;
        },
    }),
}));

const ENTRIES: AuditInstanceEntry[] = [
    {
        entryType: "audit_log",
        id: "audit-1",
        action: "instance_owner_assigned",
        resourceType: "instance_owner",
        resourceId: "owner-1",
        actorUserId: "user-1",
        createdAt: "2026-12-09T10:00:00Z",
        detail: "token=[credential-token]",
        source: "audit_logs",
        requestId: null,
    },
    {
        entryType: "config_audit",
        id: "config-1",
        action: "config_updated",
        resourceType: "config",
        resourceId: "cfg-1",
        actorUserId: "user-2",
        createdAt: "2026-12-09T11:00:00Z",
        environment: "default",
        layer: "instance",
        domain: "approval-policy",
        configKey: "mode",
        source: "config_audit",
        requestId: null,
    },
];

function page(overrides: Partial<AuditInstanceListResponse> = {}): AuditInstanceListResponse {
    return {
        entries: ENTRIES,
        page: 0,
        size: 20,
        totalElements: ENTRIES.length,
        totalPages: 1,
        ...overrides,
    };
}

async function mountView(): Promise<VueWrapper> {
    const { default: AuditView } = await import("../AuditView.vue");
    const wrapper = mount(AuditView, { global: { plugins: [i18n] } });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
    mocks.hasInstanceAdminCapability = true;
    mocks.listAuditInstance.mockResolvedValue(page());
});

describe("AuditView instance audit records (task-2182)", () => {
    it("reads the instance API, not the four-domain session view", async () => {
        const wrapper = await mountView();

        expect(mocks.listAuditInstance).toHaveBeenCalledWith({
            page: 0,
            size: 20,
            action: undefined,
            resourceType: undefined,
        });
        expect(wrapper.find('[data-testid="settings-audit-entry-audit-1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-audit-entry-config-1"]').exists()).toBe(true);
        expect(wrapper.text()).not.toContain("chat_run");
        expect(wrapper.text()).not.toContain("workspace_job");
        expect(wrapper.text()).not.toContain("mcp_invocation");
        expect(wrapper.text()).not.toContain("approval");
    });

    it("renders the instance-level subtitle and the no-workspace empty copy", async () => {
        mocks.listAuditInstance.mockResolvedValue(page({ entries: [], totalElements: 0 }));
        const wrapper = await mountView();

        expect(wrapper.get('[data-testid="settings-audit-heading"]').text()).toBe("操作审计");
        expect(wrapper.text()).toContain("当前实例的审计事件");
        expect(wrapper.get('[data-testid="settings-audit-empty"]').text()).toBe(
            "当前实例暂无审计记录",
        );
        expect(wrapper.text()).not.toContain("没有权限");
    });

    it("shows config identity without ever rendering old/new values", async () => {
        const wrapper = await mountView();
        await wrapper.find('[data-testid="settings-audit-entry-config-1"]').trigger("click");

        expect(wrapper.text()).toContain("approval-policy");
        expect(wrapper.text()).toContain("mode");
        expect(wrapper.text()).toContain("config_audit");
        expect(wrapper.text()).toContain("当前事件来源类型未提供 request ID");
        expect(wrapper.text()).toContain("无附加详情");
        expect(wrapper.text()).not.toContain("secret-before");
        expect(wrapper.text()).not.toContain("secret-after");
    });

    it("shows source and request ID when supplied by the instance audit API", async () => {
        mocks.listAuditInstance.mockResolvedValue(
            page({
                entries: [
                    {
                        ...ENTRIES[0]!,
                        source: "audit_logs",
                        requestId: "req-instance-123",
                        detail: "safe summary detail",
                    },
                ],
            }),
        );
        const wrapper = await mountView();
        await wrapper.find('[data-testid="settings-audit-entry-audit-1"]').trigger("click");

        expect(wrapper.text()).toContain("audit_logs");
        expect(wrapper.text()).toContain("req-instance-123");
        expect(wrapper.text()).toContain("safe summary detail");
    });

    it("renders readable type, title and short resource reference", async () => {
        const resourceId = "12345678-1234-4234-8234-0000a1b2c3d4";
        mocks.listAuditInstance.mockResolvedValue(
            page({
                entries: [
                    {
                        ...ENTRIES[0]!,
                        resourceId,
                    },
                    ENTRIES[1]!,
                ],
            }),
        );
        const wrapper = await mountView();

        const auditRow = wrapper.get('[data-testid="settings-audit-entry-audit-1"]');
        expect(auditRow.text()).toContain("分配实例所有者");
        expect(auditRow.text()).toContain("实例所有者");
        expect(auditRow.text()).toContain("…a1b2c3d4");
        expect(auditRow.text()).not.toContain(resourceId);
        expect(auditRow.text()).not.toContain("instance_owner_assigned");

        const configRow = wrapper.get('[data-testid="settings-audit-entry-config-1"]');
        expect(configRow.text()).toContain("审批模式");
        expect(configRow.text()).toContain("配置变更");
        expect(configRow.text()).toContain("审批策略");
        expect(configRow.text()).not.toContain("config_updated");
    });

    it("keeps unknown audit values recognizable without snake_case", async () => {
        mocks.listAuditInstance.mockResolvedValue(
            page({
                entries: [
                    {
                        ...ENTRIES[0]!,
                        action: "foo_bar_event",
                        resourceType: "foo_bar",
                    },
                ],
            }),
        );
        const wrapper = await mountView();

        const row = wrapper.get('[data-testid="settings-audit-entry-audit-1"]');
        expect(row.text()).toContain("foo bar event");
        expect(row.text()).toContain("foo bar");
        expect(row.text()).not.toContain("foo_bar");
    });

    it("localizes authorization, agent, role and config-key audit values", async () => {
        mocks.listAuditInstance.mockResolvedValue(
            page({
                entries: [
                    {
                        ...ENTRIES[0]!,
                        id: "audit-preset",
                        action: "authorization_preset_grant_materialized",
                        resourceType: "grant",
                    },
                    {
                        ...ENTRIES[0]!,
                        id: "audit-role-bind",
                        action: "agent_principal_role_bind",
                        resourceType: "role_binding",
                    },
                    {
                        ...ENTRIES[0]!,
                        id: "audit-principal",
                        action: "agent_principal_created",
                        resourceType: "agent_principal",
                    },
                    {
                        ...ENTRIES[0]!,
                        id: "audit-template-grants",
                        action: "agent_template_default_grants_materialized",
                        resourceType: "agent_principal",
                    },
                    {
                        ...ENTRIES[0]!,
                        id: "audit-guard",
                        action: "role_grant_guard_bypassed",
                        resourceType: "role_grant",
                    },
                    {
                        ...ENTRIES[1]!,
                        id: "config-default-agent",
                        domain: "agent-config",
                        configKey: "defaultAgentPrincipalId",
                    },
                    {
                        ...ENTRIES[1]!,
                        id: "config-default-participants",
                        domain: "agent-config",
                        configKey: "defaultParticipants",
                    },
                    {
                        ...ENTRIES[1]!,
                        id: "config-profile",
                        domain: "model-config",
                        configKey: "profile",
                    },
                ],
            }),
        );
        const wrapper = await mountView();
        const text = wrapper.text();

        expect(text).toContain("生成授权预设授予");
        expect(text).toContain("绑定智能体主体角色");
        expect(text).toContain("创建智能体主体");
        expect(text).toContain("生成智能体模板默认授权");
        expect(text).toContain("已放行角色授予校验");
        expect(text).toContain("默认智能体主体");
        expect(text).toContain("默认参与者");
        expect(text).toContain("模型档案");
        expect(text).not.toMatch(
            /authorization_preset_grant_materialized|agent_principal_role_bind|agent_principal_created|agent_template_default_grants_materialized|role_grant_guard_bypassed|defaultAgentPrincipalId|defaultParticipants/,
        );
    });

    it("passes the instance filters through to the instance API", async () => {
        mocks.listAuditInstance.mockResolvedValue(page({ entries: [ENTRIES[1]!] }));
        const wrapper = await mountView();

        const action = wrapper.get('[data-testid="settings-audit-action"]');
        await action.setValue("instance_owner_assigned");
        await action.trigger("change");
        await flushPromises();
        expect(mocks.listAuditInstance).toHaveBeenLastCalledWith({
            action: "instance_owner_assigned",
            resourceType: undefined,
            page: 0,
            size: 20,
        });
        expect(wrapper.find('[data-testid="settings-audit-entry-config-1"]').exists()).toBe(true);
    });

    it("requests the next page from the real pagination button", async () => {
        const secondPageEntry: AuditInstanceEntry = {
            ...ENTRIES[0]!,
            id: "audit-page-2",
            action: "instance_page_two",
        };
        mocks.listAuditInstance.mockImplementation(async (filters) =>
            filters!.page === 0
                ? page({ entries: [ENTRIES[0]!], totalPages: 2 })
                : page({ entries: [secondPageEntry], page: 1, totalPages: 2 }),
        );
        const wrapper = await mountView();
        expect(mocks.listAuditInstance).toHaveBeenCalledTimes(1);

        const next = wrapper.findAll("footer button").find((button) => button.text() === "下一页");
        expect(next).toBeDefined();
        await next!.trigger("click");
        await flushPromises();

        expect(mocks.listAuditInstance).toHaveBeenCalledTimes(2);
        expect(mocks.listAuditInstance).toHaveBeenLastCalledWith({
            action: undefined,
            resourceType: undefined,
            page: 1,
            size: 20,
        });
        expect(wrapper.find('[data-testid="settings-audit-entry-audit-page-2"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="settings-audit-entry-audit-1"]').exists()).toBe(false);
    });

    it("restarts at page one when a filter changes while reading page two", async () => {
        mocks.listAuditInstance.mockImplementation(async (filters) => {
            if (filters!.action === "instance_owner_assigned") {
                return page({
                    entries: [],
                    page: 0,
                    totalElements: 0,
                    totalPages: 0,
                });
            }
            return filters!.page === 0
                ? page({ entries: [ENTRIES[0]!], totalPages: 2 })
                : page({ entries: [ENTRIES[1]!], page: 1, totalPages: 2 });
        });
        const wrapper = await mountView();

        await wrapper
            .findAll("footer button")
            .find((button) => button.text() === "下一页")!
            .trigger("click");
        await flushPromises();
        expect(wrapper.get("footer span").text()).toBe("2 / 2");

        const action = wrapper.get('[data-testid="settings-audit-action"]');
        await action.setValue("instance_owner_assigned");
        await action.trigger("change");
        await flushPromises();

        expect(mocks.listAuditInstance).toHaveBeenLastCalledWith({
            action: "instance_owner_assigned",
            resourceType: undefined,
            page: 0,
            size: 20,
        });
        expect(wrapper.get("footer span").text()).toBe("1 / 1");
    });

    it("does not call the instance API when the account lacks cap:instance:admin", async () => {
        mocks.hasInstanceAdminCapability = false;
        const wrapper = await mountView();

        expect(mocks.listAuditInstance).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="settings-atom-denied"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-audit-heading"]').exists()).toBe(false);
    });
});
