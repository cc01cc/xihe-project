import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { defineComponent } from "vue";
import SessionMemberDetailDrawer from "../SessionMemberDetailDrawer.vue";
import { i18n } from "../../../../i18n";
import type { SessionParticipantView } from "../../../../types/participant";
import type * as apiModule from "../../../../composables/api";

const { updateSessionParticipant, getWorkspaceMemberPermissionDefault } = vi.hoisted(() => ({
    updateSessionParticipant: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    getWorkspaceMemberPermissionDefault: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: { ...actual.api, updateSessionParticipant, getWorkspaceMemberPermissionDefault },
    };
});

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
    },
}));

const SESSION_ID = "11111111-1111-4111-8111-111111111111";
const participant: SessionParticipantView = {
    participantId: "22222222-2222-4222-8222-222222222222",
    principalKind: "AGENT",
    principalId: "33333333-3333-4333-8333-333333333333",
    displayName: "Agent One",
    role: "MEMBER",
    orderIndex: 20,
    wakePolicy: "MENTION",
    respondPolicy: "WHEN_MENTIONED",
    basePermission: [
        { actionClass: "action:read", resource: "*" },
        { actionClass: "action:write", resource: "workspace:one" },
    ],
    sessionPermission: null,
    effectivePermission: [
        { actionClass: "action:read", resource: "*" },
        { actionClass: "action:write", resource: "workspace:one" },
    ],
};

const SlotStub = defineComponent({
    template: "<div><slot /></div>",
});

function mountDrawer() {
    return mount(SessionMemberDetailDrawer, {
        props: { open: true, sessionId: SESSION_ID, participant, canManage: true },
        global: {
            plugins: [i18n],
            stubs: {
                Sheet: SlotStub,
                SheetContent: SlotStub,
                SheetHeader: SlotStub,
                SheetFooter: SlotStub,
                SheetTitle: SlotStub,
                SheetDescription: SlotStub,
                RouterLink: SlotStub,
            },
        },
    });
}

beforeEach(() => {
    setActivePinia(createPinia());
    updateSessionParticipant.mockReset();
    updateSessionParticipant.mockResolvedValue(undefined);
    getWorkspaceMemberPermissionDefault.mockReset();
    getWorkspaceMemberPermissionDefault.mockResolvedValue({
        workspaceId: "44444444-4444-4444-8444-444444444444",
        principalKind: "AGENT",
        principalId: participant.principalId,
        basePermission: participant.basePermission,
        workspaceDefault: [{ actionClass: "action:read", resource: "*" }],
        sessionPermission: [{ actionClass: "action:read", resource: "*" }],
        defaultConfigured: true,
    });
});

describe("SessionMemberDetailDrawer", () => {
    it("inherits base by default and saves a member-scoped subset", async () => {
        const wrapper = mountDrawer();
        expect(
            wrapper.get('[data-testid="session-member-permission-inherit"]').classes(),
        ).toContain("bg-primary");

        await wrapper.get('[data-testid="session-member-permission-custom"]').trigger("click");
        const writeAtom = wrapper.get(
            '[data-testid="session-member-permission-action:write-workspace:one"]',
        );
        await writeAtom.setValue(false);
        await wrapper.get('[data-testid="session-member-detail-save"]').trigger("click");
        await flushPromises();

        expect(updateSessionParticipant).toHaveBeenCalledWith(
            SESSION_ID,
            participant.participantId,
            {
                wakePolicy: "MENTION",
                respondPolicy: "WHEN_MENTIONED",
                sessionPermission: [{ actionClass: "action:read", resource: "*" }],
            },
        );
        expect(wrapper.emitted("changed")).toEqual([[participant.participantId]]);
    });

    it("can explicitly return to base inheritance", async () => {
        const wrapper = mount(SessionMemberDetailDrawer, {
            props: {
                open: true,
                sessionId: SESSION_ID,
                participant: {
                    ...participant,
                    sessionPermission: [],
                    effectivePermission: [],
                },
                canManage: true,
            },
            global: {
                plugins: [i18n],
                stubs: {
                    Sheet: SlotStub,
                    SheetContent: SlotStub,
                    SheetHeader: SlotStub,
                    SheetFooter: SlotStub,
                    SheetTitle: SlotStub,
                    SheetDescription: SlotStub,
                    RouterLink: SlotStub,
                },
            },
        });

        await wrapper.get('[data-testid="session-member-permission-inherit"]').trigger("click");
        await wrapper.get('[data-testid="session-member-detail-save"]').trigger("click");
        await flushPromises();

        expect(updateSessionParticipant).toHaveBeenCalledWith(
            SESSION_ID,
            participant.participantId,
            expect.objectContaining({ sessionPermission: null }),
        );
    });

    /**
     * 默认收件人只在用户显式勾选时写回。调一下唤醒策略就顺手提交 `deliveryDefaults: []`
     * 等于把会话默认 TO 静默清掉，而用户根本没动那一栏。
     */
    it("does not rewrite delivery defaults unless the user changed them", async () => {
        const wrapper = mountDrawer();
        await flushPromises();

        const callsBefore = updateSessionParticipant.mock.calls.length;
        await wrapper.get('[data-testid="session-member-detail-save"]').trigger("click");
        await flushPromises();
        expect(updateSessionParticipant.mock.calls.length).toBe(callsBefore + 1);
        const body = updateSessionParticipant.mock.calls.at(-1)?.[2] as Record<string, unknown>;
        expect(body).not.toHaveProperty("deliveryDefaults");
        wrapper.unmount();
    });

    it("sends the new delivery set after an explicit checkbox change", async () => {
        const wrapper = mountDrawer();
        await flushPromises();

        await wrapper.get('[data-testid="session-member-delivery-to"]').setValue(true);
        await wrapper.get('[data-testid="session-member-detail-save"]').trigger("click");
        await flushPromises();
        const body = updateSessionParticipant.mock.calls.at(-1)?.[2] as Record<string, unknown>;
        expect(body.deliveryDefaults).toEqual(["to"]);
        wrapper.unmount();
    });

    it("shows workspace inheritance and the explicit-set boundary on the member surface", async () => {
        const wrapper = mountDrawer();
        await flushPromises();

        const hint = wrapper.get('[data-testid="session-member-delivery-scope-hint"]');
        expect(hint.text()).toContain("新会话继承工作区默认");
        expect(hint.text()).toContain("不会改动");
        wrapper.unmount();
    });

    it("resets the session permission to the workspace default explicitly", async () => {
        const wrapper = mountDrawer();
        await flushPromises();

        await wrapper
            .get('[data-testid="session-member-permission-reset-default"]')
            .trigger("click");
        await flushPromises();

        expect(updateSessionParticipant).toHaveBeenCalledWith(
            SESSION_ID,
            participant.participantId,
            { sessionPermission: [{ actionClass: "action:read", resource: "*" }] },
        );
    });
});
