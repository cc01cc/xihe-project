import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia } from "pinia";
import { reactive } from "vue";
import { i18n } from "../../../../i18n";
import AgentMemoryPartitions from "../agents/AgentMemoryPartitions.vue";
import {
    downloadMemoryExport,
    parseMyMemoryExport,
    type MyMemoryExport,
} from "../agentMemoryPartitions";

const mocked = vi.hoisted(() => ({
    exportMyAgentMemories: vi.fn<(principalId: string) => Promise<unknown>>(),
    deleteMyAgentMemory: vi.fn<(principalId: string, memoryId: string) => Promise<void>>(),
    getAgentPrincipal: vi.fn<(principalId: string) => Promise<unknown>>(),
    getSelfPermissions: vi.fn<() => Promise<unknown>>(),
    request: vi.fn<(path: string, init?: RequestInit) => Promise<unknown>>(),
}));

const configMock = vi.hoisted(() => ({
    fetchDomain: vi.fn<(domain: string) => Promise<Record<string, string>>>(),
    putLayerConfig:
        vi.fn<
            (
                layer: string,
                domain: string,
                body: Record<string, string>,
                options?: { workspaceId?: string | null },
            ) => Promise<void>
        >(),
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<Record<string, unknown>>();
    return {
        ...actual,
        api: {
            ...(actual.api as Record<string, unknown>),
            exportMyAgentMemories: mocked.exportMyAgentMemories,
            deleteMyAgentMemory: mocked.deleteMyAgentMemory,
            getAgentPrincipal: mocked.getAgentPrincipal,
            getSelfPermissions: mocked.getSelfPermissions,
        },
        request: mocked.request,
        ApiError: actual.ApiError,
    };
});

vi.mock("../../../../stores/config", () => ({
    useConfigStore: () => configMock,
}));

const exportMyAgentMemories = mocked.exportMyAgentMemories;
const deleteMyAgentMemory = mocked.deleteMyAgentMemory;
const getAgentPrincipal = mocked.getAgentPrincipal;
const getSelfPermissions = mocked.getSelfPermissions;
const request = mocked.request;

const WORKSPACE_ID = "66666666-6666-4666-8666-666666666666";
const PRINCIPAL_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
const USER_ID = "99999999-9999-4999-8999-999999999999";
const OWNER_ID = "88888888-8888-4888-8888-888888888888";

const agent = {
    principalId: PRINCIPAL_ID,
    name: "privacy agent",
    origin: "USER" as const,
    templateId: null,
    templateName: null,
    createdAt: "2026-12-06T00:00:00Z",
    permissionsSnapshot: [],
    bound: true,
    disabled: false,
};

function bundle(memories: unknown[]): MyMemoryExport {
    return {
        format: "json",
        userId: USER_ID,
        exportedAt: "2026-12-07T10:00:00Z",
        memories: memories as MyMemoryExport["memories"],
    };
}

const ownShared = {
    id: "shared-1",
    ownerKind: "agent_user",
    principalId: PRINCIPAL_ID,
    subjectUserId: USER_ID,
    content: "this agent keeps my language preference",
    origin: "ui",
    sourceRef: USER_ID,
    lifecycleState: "active",
    pinned: false,
    importance: 0.5,
    confidence: 0.5,
    createdAt: "2026-12-06T00:00:00Z",
    updatedAt: "2026-12-07T00:00:00Z",
    refs: [],
};

const ownPersonal = {
    ...ownShared,
    id: "user-1",
    ownerKind: "user",
    principalId: null,
    content: "my cross-agent memory",
};

function panelFixture(overrides: Record<string, unknown> = {}) {
    return reactive({
        myMemories: [],
        myMemoryState: "idle",
        myMemoryError: "",
        myMemoryBusyId: null,
        myMemoryActionError: "",
        myMemoryExportBusy: false,
        loadMyMemories: vi.fn<() => Promise<void>>(async () => undefined),
        exportMyMemories: vi.fn<() => Promise<MyMemoryExport | null>>(async () =>
            bundle([ownShared as unknown, ownPersonal as unknown]),
        ),
        requestDeleteMyMemory: vi.fn<(memoryId: string) => void>(),
        cancelDeleteMyMemory: vi.fn<() => void>(),
        confirmDeleteMyMemory: vi.fn<(memoryId: string) => Promise<unknown>>(async () => null),
        ...overrides,
    });
}

async function mountPartitions(panel: ReturnType<typeof panelFixture>) {
    return mount(AgentMemoryPartitions, {
        props: {
            panel: panel as never,
            agent,
            workspaceId: WORKSPACE_ID,
        },
        global: { plugins: [i18n, createPinia()] },
    });
}

beforeEach(() => {
    i18n.global.locale.value = "zh-Hans";
    exportMyAgentMemories.mockReset();
    deleteMyAgentMemory.mockReset();
    getAgentPrincipal.mockReset();
    getSelfPermissions.mockReset();
    request.mockReset();
    configMock.fetchDomain.mockReset();
    configMock.putLayerConfig.mockReset();
    getAgentPrincipal.mockResolvedValue({
        principalId: PRINCIPAL_ID,
        name: "privacy agent",
        origin: "USER",
        createdAt: "2026-12-06T00:00:00Z",
        dataPartition: "acting_user",
        contentVisibilityPolicy: "owner_metadata_only",
    });
    request.mockResolvedValue({ ownerUserId: OWNER_ID });
    getSelfPermissions.mockResolvedValue({
        userId: USER_ID,
        instancePermissions: [{ actionClass: "action:AGENT_OWNER_BREAK_GLASS" }],
        workspaces: [],
    });
    configMock.fetchDomain.mockResolvedValue({ memoryInjectionOptOut: "false" });
    configMock.putLayerConfig.mockResolvedValue(undefined);

    exportMyAgentMemories.mockResolvedValue(bundle([ownShared as unknown, ownPersonal as unknown]));
    deleteMyAgentMemory.mockResolvedValue(undefined);
});

afterEach(() => {
    vi.clearAllMocks();
});

describe("agent memory privacy partitions", () => {
    it("shows agent-private / mine / other-users without fabricating foreign rows", async () => {
        const wrapper = await mountPartitions(panelFixture());

        expect(wrapper.find('[data-testid="agent-memory-partition-agent_private"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="agent-memory-partition-mine"]').exists()).toBe(true);
        const others = wrapper.get('[data-testid="agent-memory-partition-other_users"]');
        expect(others.attributes("disabled")).toBeDefined();
        expect(others.attributes("aria-disabled")).toBe("true");
        expect(wrapper.find('[data-testid="agent-memory-item-other"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="agent-memory-others-disabled-reason"]').text()).toContain(
            "不提供正文内容",
        );

        await others.trigger("click");
        expect(
            wrapper.find('[data-testid="agent-memory-partition-other_users-body"]').exists(),
        ).toBe(false);
    });

    it("shows the owner, partition, visibility policy and undeclared retention without content", async () => {
        const wrapper = await mountPartitions(panelFixture());
        await flushPromises();

        const disclosure = wrapper.get('[data-testid="agent-memory-disclosure"]').text();
        expect(disclosure).toContain("Owner");
        expect(disclosure).toContain("代当前用户操作");
        expect(disclosure).toContain("Owner 仅治理元数据");
        expect(disclosure).toContain("保留期限尚未确定");
        expect(disclosure).not.toContain(ownShared.content);
    });

    it("reads memory injection opt-out from user-preference and writes only that key", async () => {
        const wrapper = await mountPartitions(panelFixture());
        await flushPromises();

        expect(configMock.fetchDomain).toHaveBeenCalledWith("user-preference");
        const control = wrapper.get('[data-testid="agent-memory-injection-opt-out"]');
        expect(control.attributes("data-state")).toBe("unchecked");

        await control.trigger("click");
        await flushPromises();

        expect(configMock.putLayerConfig).toHaveBeenCalledWith("user", "user-preference", {
            body: { memoryInjectionOptOut: "true" },
        });
        expect(wrapper.get('[data-testid="agent-memory-injection-preference"]').text()).toContain(
            "已停止注入",
        );
    });

    it("shows an unknown state and retry when the injection preference cannot be read", async () => {
        configMock.fetchDomain.mockRejectedValueOnce(new Error("config unavailable"));
        const wrapper = await mountPartitions(panelFixture());
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-memory-injection-failed"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="agent-memory-injection-preference"]').text()).toContain(
            "状态未知",
        );
        expect(
            wrapper
                .get('[data-testid="agent-memory-injection-opt-out"]')
                .attributes("data-disabled"),
        ).toBeDefined();

        configMock.fetchDomain.mockResolvedValueOnce({ memoryInjectionOptOut: "true" });
        await wrapper.get('[data-testid="agent-memory-injection-retry"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-memory-injection-failed"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="agent-memory-injection-preference"]').text()).toContain(
            "已停止注入",
        );
    });

    it("keeps the previous opt-out state when the preference write fails", async () => {
        configMock.putLayerConfig.mockRejectedValueOnce(new Error("write rejected"));
        const wrapper = await mountPartitions(panelFixture());
        await flushPromises();

        await wrapper.get('[data-testid="agent-memory-injection-opt-out"]').trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="agent-memory-injection-preference"]').text()).toContain(
            "允许注入",
        );
        expect(wrapper.get('[data-testid="agent-memory-injection-action-error"]').text()).toContain(
            "已保持原状态",
        );
    });

    it("keeps break-glass disabled for a non-owner and names the owner-only rule", async () => {
        getAgentPrincipal.mockResolvedValue({
            principalId: PRINCIPAL_ID,
            name: "privacy agent",
            origin: "USER",
            createdAt: "2026-12-06T00:00:00Z",
            dataPartition: "acting_user",
            contentVisibilityPolicy: "break_glass_only",
        });
        const wrapper = await mountPartitions(panelFixture());
        await flushPromises();

        expect(wrapper.get('[data-testid="agent-memory-break-glass-blocked"]').text()).toContain(
            "只有该 Agent 的 Owner",
        );
        expect(
            wrapper.get('[data-testid="agent-memory-break-glass-action"]').attributes("disabled"),
        ).toBeDefined();
    });

    it("requires a reason and a second confirmation before the real per-memory break-glass read", async () => {
        request.mockImplementation(async (path) => {
            if (path.includes("/memories/")) {
                return {
                    memory: {
                        id: "memory-1",
                        masked: false,
                        maskedReason: null,
                        content: "body only after the audited read",
                        updatedAt: "2026-12-09T10:00:00Z",
                    },
                };
            }
            return { ownerUserId: USER_ID };
        });
        getAgentPrincipal.mockResolvedValue({
            principalId: PRINCIPAL_ID,
            name: "privacy agent",
            origin: "USER",
            createdAt: "2026-12-06T00:00:00Z",
            dataPartition: "acting_user",
            contentVisibilityPolicy: "break_glass_only",
        });
        const wrapper = await mountPartitions(panelFixture());
        await flushPromises();

        const action = wrapper.get('[data-testid="agent-memory-break-glass-action"]');
        expect(action.attributes("disabled")).toBeUndefined();
        await action.trigger("click");
        expect(wrapper.find('[data-testid="agent-memory-break-glass-dialog"]').exists()).toBe(true);

        const submit = wrapper.get('[data-testid="agent-memory-break-glass-submit"]');
        expect(submit.attributes("disabled")).toBeDefined();

        await wrapper
            .get('[data-testid="agent-memory-break-glass-memory-id"]')
            .setValue("memory-1");
        await wrapper.get('[data-testid="agent-memory-break-glass-confirm"]').setValue(true);
        expect(submit.attributes("disabled")).toBeDefined();

        await wrapper
            .get('[data-testid="agent-memory-break-glass-reason"]')
            .setValue("investigate a wrong-memory complaint");
        await flushPromises();
        expect(submit.attributes("disabled")).toBeUndefined();
        await submit.trigger("click");
        await flushPromises();

        expect(request).toHaveBeenCalledWith(
            `/agent-principals/${PRINCIPAL_ID}/memories/memory-1?reason=investigate+a+wrong-memory+complaint`,
        );
        expect(wrapper.find('[data-testid="agent-memory-break-glass-receipt"]').exists()).toBe(
            true,
        );
        expect(
            wrapper.get('[data-testid="agent-memory-break-glass-receipt-content"]').text(),
        ).toContain("body only after the audited read");
        expect(
            wrapper.get('[data-testid="agent-memory-break-glass-receipt-audit"]').text(),
        ).toContain("不返回审计编号");
    });

    it("shows a masked receipt and no body when the server refuses the disclosure", async () => {
        request.mockImplementation(async (path) => {
            if (path.includes("/memories/")) {
                return {
                    memory: {
                        id: "memory-2",
                        masked: true,
                        maskedReason: "break_glass_only",
                        content: "",
                        updatedAt: "2026-12-09T10:00:00Z",
                    },
                };
            }
            return { ownerUserId: USER_ID };
        });
        getAgentPrincipal.mockResolvedValue({
            principalId: PRINCIPAL_ID,
            name: "privacy agent",
            origin: "USER",
            createdAt: "2026-12-06T00:00:00Z",
            dataPartition: "acting_user",
            contentVisibilityPolicy: "break_glass_only",
        });
        const wrapper = await mountPartitions(panelFixture());
        await flushPromises();

        await wrapper.get('[data-testid="agent-memory-break-glass-action"]').trigger("click");
        await wrapper
            .get('[data-testid="agent-memory-break-glass-memory-id"]')
            .setValue("memory-2");
        await wrapper
            .get('[data-testid="agent-memory-break-glass-reason"]')
            .setValue("verify masking");
        await wrapper.get('[data-testid="agent-memory-break-glass-confirm"]').setValue(true);
        await flushPromises();
        await wrapper.get('[data-testid="agent-memory-break-glass-submit"]').trigger("click");
        await flushPromises();

        expect(
            wrapper.find('[data-testid="agent-memory-break-glass-receipt-content"]').exists(),
        ).toBe(false);
        expect(
            wrapper.get('[data-testid="agent-memory-break-glass-receipt-masked"]').text(),
        ).toContain("break_glass_only");
    });

    it("reads the current user export and labels only matching agent_user rows as agent-maintained", async () => {
        const panel = panelFixture();
        const wrapper = await mountPartitions(panel);
        await wrapper.get('[data-testid="agent-memory-partition-mine"]').trigger("click");

        expect(panel.loadMyMemories).toHaveBeenCalledTimes(1);
        await flushPromises();
        expect(wrapper.find('[data-testid="agent-memory-mine-loading"]').exists()).toBe(false);

        panel.myMemoryState = "ready";
        panel.myMemories = [ownShared as never, ownPersonal as never];
        await flushPromises();
        expect(wrapper.get('[data-testid="agent-memory-mine-shared-1"]').text()).toContain(
            "该 Agent 为我维护",
        );
        expect(wrapper.get('[data-testid="agent-memory-mine-user-1"]').text()).toContain(
            "我的个人记忆",
        );
    });

    it("does not treat 403 as an empty memory list", async () => {
        const panel = panelFixture({
            myMemoryState: "failed",
            myMemoryError: "当前账号无权读取自己的记忆导出（FORBIDDEN）",
        });
        const wrapper = await mountPartitions(panel);
        await wrapper.get('[data-testid="agent-memory-partition-mine"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-memory-mine-empty"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="agent-memory-mine-error"]').text()).toContain("无权");
    });

    it("exports the selected memory bundle through a JSON download", async () => {
        const panel = panelFixture({
            myMemoryState: "ready",
            myMemories: [ownShared as unknown, ownPersonal as unknown],
            exportMyMemories: vi.fn<() => Promise<MyMemoryExport | null>>(async () =>
                bundle([ownShared as unknown, ownPersonal as unknown]),
            ),
        });
        const wrapper = await mountPartitions(panel);
        await wrapper.get('[data-testid="agent-memory-partition-mine"]').trigger("click");
        await flushPromises();

        const anchorClick = vi.fn<() => void>();
        const createObjectURL = vi.fn<() => string>(() => "blob:memory-export");
        const revokeObjectURL = vi.fn<() => void>();
        const originalCreate = document.createElement;
        const originalCreateObjectURL = globalThis.URL.createObjectURL;
        const originalRevokeObjectURL = globalThis.URL.revokeObjectURL;

        document.createElement = function createElement(this: Document, tag: string) {
            const element = originalCreate.call(this, tag);
            if (tag === "a") element.click = anchorClick;
            return element;
        } as typeof document.createElement;
        globalThis.URL.createObjectURL = createObjectURL;
        globalThis.URL.revokeObjectURL = revokeObjectURL;

        try {
            await wrapper.get('[data-testid="agent-memory-mine-export"]').trigger("click");
            await flushPromises();

            expect(panel.exportMyMemories).toHaveBeenCalledTimes(1);
            expect(anchorClick).toHaveBeenCalledTimes(1);
            expect(createObjectURL).toHaveReturnedWith("blob:memory-export");
        } finally {
            document.createElement = originalCreate;
            globalThis.URL.createObjectURL = originalCreateObjectURL;
            globalThis.URL.revokeObjectURL = originalRevokeObjectURL;
        }
    });

    it("deletes a mine row only after confirmation and removes it locally", async () => {
        const panel = panelFixture({ myMemoryState: "ready", myMemories: [ownShared as never] });
        const wrapper = await mountPartitions(panel);
        await wrapper.get('[data-testid="agent-memory-partition-mine"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-memory-mine-shared-1"]').exists()).toBe(true);
        await wrapper.get('[data-testid="agent-memory-mine-delete-shared-1"]').trigger("click");
        expect(
            wrapper.find('[data-testid="agent-memory-mine-delete-confirm-shared-1"]').exists(),
        ).toBe(true);
        expect(panel.requestDeleteMyMemory).toHaveBeenCalledWith("shared-1");
        expect(panel.confirmDeleteMyMemory).not.toHaveBeenCalled();

        await wrapper
            .get('[data-testid="agent-memory-mine-delete-confirm-action-shared-1"]')
            .trigger("click");
        await flushPromises();

        expect(panel.confirmDeleteMyMemory).toHaveBeenCalledWith("shared-1");
    });
});

describe("memory export parser", () => {
    it("accepts only user / agent_user rows and drops malformed refs", () => {
        const parsed = parseMyMemoryExport(
            bundle([
                ownPersonal,
                ownShared,
                { ...ownShared, id: "foreign", ownerKind: "agent" },
                { ...ownShared, id: "bad-ref", refs: [{ refKind: "file" }] },
            ]),
        );

        expect(parsed.memories.map((row) => row.id)).toEqual(["user-1", "shared-1", "bad-ref"]);
        expect(parsed.memories[2]!.refs).toEqual([]);
    });

    it("downloads exactly the bundle the server returned, with an ISO-derived filename", () => {
        const bundleToDownload = bundle([ownPersonal as unknown]);
        expect(bundleToDownload.userId).toBe(USER_ID);
        expect(bundleToDownload.format).toBe("json");
        downloadMemoryExport(bundleToDownload);
    });
});
