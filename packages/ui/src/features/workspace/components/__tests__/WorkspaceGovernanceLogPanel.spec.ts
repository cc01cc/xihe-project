import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../../i18n";
import { ApiError } from "../../../../composables/api";
import {
    workspaceAuditLogsApi,
    type WorkspaceAuditEntry,
    type WorkspaceAuditLogPage,
} from "../../workspaceAuditLogs";
import type * as auditApiModule from "../../workspaceAuditLogs";
import WorkspaceGovernanceLogPanel from "../WorkspaceGovernanceLogPanel.vue";

vi.mock("../../workspaceAuditLogs", async (importOriginal) => {
    const actual = await importOriginal<typeof auditApiModule>();
    return {
        ...actual,
        workspaceAuditLogsApi: {
            list: vi.fn<typeof auditApiModule.workspaceAuditLogsApi.list>(),
        },
    };
});

const WORKSPACE_ID = "66666666-6666-4666-8666-666666666666";
const ACTOR_ID = "11111111-1111-1111-1111-12345678abcd";

function entry(overrides: Partial<WorkspaceAuditEntry> = {}): WorkspaceAuditEntry {
    return {
        id: "audit-1",
        action: "workspace_member_added",
        resourceType: "workspace",
        resourceId: "88888888-8888-4888-8888-888888888888",
        actorUserId: ACTOR_ID,
        auditScope: "workspace",
        requestId: "req-1234567890",
        createdAt: "2026-12-11T02:03:04Z",
        detail: "member=ada; role=EDITOR",
        ...overrides,
    };
}

function page(overrides: Partial<WorkspaceAuditLogPage> = {}): WorkspaceAuditLogPage {
    return {
        entries: [],
        page: 0,
        size: 20,
        totalElements: 0,
        totalPages: 0,
        ...overrides,
    };
}

function mountPanel() {
    const pinia = createPinia();
    setActivePinia(pinia);
    return mount(WorkspaceGovernanceLogPanel, {
        props: { workspaceId: WORKSPACE_ID },
        global: { plugins: [i18n, pinia] },
    });
}

beforeEach(() => {
    vi.resetAllMocks();
    localStorage.clear();
    localStorage.setItem(
        "xihe-user",
        JSON.stringify({ id: "u1", email: "owner@xihe.local", name: "Owner" }),
    );
});

describe("WorkspaceGovernanceLogPanel (task-2286)", () => {
    it("reads the task-2275 API with the workspace id and shows an empty state", async () => {
        vi.mocked(workspaceAuditLogsApi.list).mockResolvedValue(page());
        const wrapper = mountPanel();
        await flushPromises();

        expect(workspaceAuditLogsApi.list).toHaveBeenCalledWith(WORKSPACE_ID, {
            page: 0,
            size: 20,
        });
        expect(wrapper.find('[data-testid="workspace-audit-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-audit-denied"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("renders action, resource, actor, time and request-id summary; detail starts collapsed", async () => {
        vi.mocked(workspaceAuditLogsApi.list).mockResolvedValue(
            page({ entries: [entry()], totalElements: 1, totalPages: 1 }),
        );
        const wrapper = mountPanel();
        await flushPromises();

        const row = wrapper.get('[data-testid="workspace-audit-entry-audit-1"]');
        expect(row.text()).toContain("添加工作区成员");
        expect(row.text()).toContain("工作区");
        expect(row.text()).toContain("…5678abcd");
        expect(row.text()).toContain("请求 ID: 查看完整值");
        expect(row.text()).not.toContain("…34567890");
        expect(row.get('[data-testid="workspace-audit-request-value-audit-1"]').text()).toBe(
            "req-1234567890",
        );
        expect(row.find('[data-testid="workspace-audit-detail-body"]').exists()).toBe(false);

        await row.get('[data-testid="workspace-audit-detail-toggle-audit-1"]').trigger("click");
        expect(row.get('[data-testid="workspace-audit-detail-body"]').text()).toBe(
            "member=ada; role=EDITOR",
        );
        expect(row.text()).toContain("req-1234567890");
        expect(row.text()).toContain("workspace_member_added");
        expect(row.text()).toContain("workspace");
        wrapper.unmount();
    });

    it("maps every observed governance action/resource pair without exposing raw tokens", async () => {
        const observed = [
            ["memory_injected", "agent_memory", "注入智能体记忆", "智能体记忆"],
            ["proxy_run_freeze", "proxy_run_freeze", "固定本次运行的模型连接", "运行连接选择"],
            ["workspace_agent_bound", "agent_principal", "绑定工作区智能体", "智能体"],
            ["role_grant_guard_bypassed", "role_grant", "授予角色（已跳过校验）", "角色权限"],
            ["authorization_preset_grant_materialized", "grant", "应用角色默认权限", "授权"],
            ["workspace_created", "workspace", "创建工作区", "工作区"],
            ["workspace_membership_bound", "workspace_member", "绑定工作区成员", "工作区成员"],
        ] as const;
        vi.mocked(workspaceAuditLogsApi.list).mockResolvedValue(
            page({
                entries: observed.map(([action, resourceType], index) =>
                    entry({
                        id: `observed-${index}`,
                        action,
                        resourceType,
                        resourceId: null,
                        requestId: null,
                    }),
                ),
                totalElements: observed.length,
                totalPages: 1,
            }),
        );
        const wrapper = mountPanel();
        await flushPromises();

        for (const [
            index,
            [action, resourceType, actionLabel, resourceLabel],
        ] of observed.entries()) {
            const row = wrapper.get(`[data-testid="workspace-audit-entry-observed-${index}"]`);
            expect(row.text()).toContain(actionLabel);
            expect(row.text()).toContain(resourceLabel);
            expect(row.text()).not.toContain(action);
            expect(row.text()).not.toContain(resourceType);
            expect(
                row
                    .get('[data-testid="workspace-audit-request-missing-observed-' + index + '"]')
                    .text(),
            ).toContain("未提供");

            await row
                .get(`[data-testid="workspace-audit-detail-toggle-observed-${index}"]`)
                .trigger("click");
            expect(row.text()).toContain(action);
            expect(row.text()).toContain(resourceType);
        }
        wrapper.unmount();
    });

    it("keeps a future action readable and moves its raw token into expanded detail", async () => {
        vi.mocked(workspaceAuditLogsApi.list).mockResolvedValue(
            page({
                entries: [
                    entry({
                        id: "future-1",
                        action: "future_governance_event",
                        resourceType: "future_resource_type",
                        resourceId: null,
                        requestId: null,
                    }),
                ],
                totalElements: 1,
                totalPages: 1,
            }),
        );
        const wrapper = mountPanel();
        await flushPromises();

        const row = wrapper.get('[data-testid="workspace-audit-entry-future-1"]');
        expect(row.text()).toContain("其他治理操作");
        expect(row.text()).toContain("其他资源");
        expect(row.text()).not.toContain("future governance event");
        expect(row.text()).not.toContain("future resource type");

        await row.get('[data-testid="workspace-audit-detail-toggle-future-1"]').trigger("click");
        expect(row.text()).toContain("future_governance_event");
        expect(row.text()).toContain("future_resource_type");
        wrapper.unmount();
    });

    it("shows an explicitly missing request id instead of an ellipsis", async () => {
        vi.mocked(workspaceAuditLogsApi.list).mockResolvedValue(
            page({
                entries: [entry({ id: "no-request", requestId: null })],
                totalElements: 1,
                totalPages: 1,
            }),
        );
        const wrapper = mountPanel();
        await flushPromises();

        const row = wrapper.get('[data-testid="workspace-audit-entry-no-request"]');
        expect(row.get('[data-testid="workspace-audit-request-missing-no-request"]').text()).toBe(
            "请求 ID: 未提供",
        );
        expect(row.find('[data-testid="workspace-audit-request-no-request"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("shows a localized retry surface for a read failure, never the raw cause", async () => {
        vi.mocked(workspaceAuditLogsApi.list)
            .mockRejectedValueOnce(new Error("503 unavailable"))
            .mockResolvedValueOnce(page());
        const wrapper = mountPanel();
        await flushPromises();

        const failed = wrapper.get('[data-testid="workspace-audit-failed"]');
        expect(failed.text()).toBe("治理日志读取失败，请稍后重试。重试");
        expect(wrapper.text()).not.toContain("503 unavailable");

        await failed.get('[data-testid="workspace-audit-retry"]').trigger("click");
        await flushPromises();
        expect(workspaceAuditLogsApi.list).toHaveBeenCalledTimes(2);
        expect(wrapper.find('[data-testid="workspace-audit-empty"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("shows a distinct no-permission state for 403", async () => {
        vi.mocked(workspaceAuditLogsApi.list).mockRejectedValue(
            new ApiError({
                status: 403,
                code: "FORBIDDEN",
                detail: "denied",
                requestId: "t",
            }),
        );
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-audit-denied"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-audit-empty"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-audit-failed"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("passes action/actor/from/to filters and restarts at page 0", async () => {
        vi.mocked(workspaceAuditLogsApi.list).mockResolvedValue(page());
        const wrapper = mountPanel();
        await flushPromises();

        await wrapper
            .get('[data-testid="workspace-audit-filter-action"]')
            .setValue("workspace_member_added");
        await wrapper.get('[data-testid="workspace-audit-filter-actor"]').setValue(ACTOR_ID);
        await wrapper
            .get('[data-testid="workspace-audit-filter-from"]')
            .setValue("2026-12-01T10:00:00");
        await wrapper
            .get('[data-testid="workspace-audit-filter-to"]')
            .setValue("2026-12-02T10:00:00");
        await wrapper.get('[data-testid="workspace-audit-filters"]').trigger("submit");
        await flushPromises();

        expect(workspaceAuditLogsApi.list).toHaveBeenLastCalledWith(WORKSPACE_ID, {
            action: "workspace_member_added",
            actorId: ACTOR_ID,
            from: new Date("2026-12-01T10:00:00").toISOString(),
            to: new Date("2026-12-02T10:00:00").toISOString(),
            page: 0,
            size: 20,
        });
        wrapper.unmount();
    });

    it("rejects a non-UUID actor without issuing a new request", async () => {
        vi.mocked(workspaceAuditLogsApi.list).mockResolvedValue(page());
        const wrapper = mountPanel();
        await flushPromises();

        await wrapper.get('[data-testid="workspace-audit-filter-actor"]').setValue("not-a-uuid");
        await wrapper.get('[data-testid="workspace-audit-filters"]').trigger("submit");
        await flushPromises();

        expect(wrapper.get('[data-testid="workspace-audit-filter-error"]').text()).toBe(
            "执行者需为完整的用户 ID（UUID）。",
        );
        expect(workspaceAuditLogsApi.list).toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });

    it("rejects an inverted time range without issuing a new request", async () => {
        vi.mocked(workspaceAuditLogsApi.list).mockResolvedValue(page());
        const wrapper = mountPanel();
        await flushPromises();

        await wrapper
            .get('[data-testid="workspace-audit-filter-from"]')
            .setValue("2026-12-02T10:00:00");
        await wrapper
            .get('[data-testid="workspace-audit-filter-to"]')
            .setValue("2026-12-01T10:00:00");
        await wrapper.get('[data-testid="workspace-audit-filters"]').trigger("submit");
        await flushPromises();

        expect(wrapper.get('[data-testid="workspace-audit-filter-error"]').text()).toBe(
            "时间范围无效：起始必须早于截止。",
        );
        expect(workspaceAuditLogsApi.list).toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });

    it("paginates with the current filters and resets filters", async () => {
        vi.mocked(workspaceAuditLogsApi.list).mockImplementation(async (_workspaceId, filters) =>
            page({
                entries: [entry({ id: `page-${filters?.page ?? 0}` })],
                page: filters?.page ?? 0,
                totalElements: 2,
                totalPages: 2,
            }),
        );
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.get('[data-testid="workspace-audit-previous"]').attributes("disabled")).toBe(
            "",
        );
        await wrapper.get('[data-testid="workspace-audit-next"]').trigger("click");
        await flushPromises();
        expect(workspaceAuditLogsApi.list).toHaveBeenLastCalledWith(WORKSPACE_ID, {
            page: 1,
            size: 20,
        });

        await wrapper
            .get('[data-testid="workspace-audit-filter-action"]')
            .setValue("workspace_deleted");
        await wrapper.get('[data-testid="workspace-audit-apply"]').trigger("click");
        await flushPromises();
        await wrapper.get('[data-testid="workspace-audit-reset"]').trigger("click");
        await flushPromises();

        expect(workspaceAuditLogsApi.list).toHaveBeenLastCalledWith(WORKSPACE_ID, {
            page: 0,
            size: 20,
        });
        wrapper.unmount();
    });
});
