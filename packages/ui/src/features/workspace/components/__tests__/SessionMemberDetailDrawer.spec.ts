import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { defineComponent } from "vue";
import SessionMemberDetailDrawer from "../SessionMemberDetailDrawer.vue";
import { i18n } from "../../../../i18n";
import type { SessionParticipantView } from "../../../../types/participant";

const { updateSessionParticipant, getWorkspaceMemberPermissionDefault } = vi.hoisted(() => ({
    updateSessionParticipant: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    getWorkspaceMemberPermissionDefault: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof import("../../../../composables/api")>();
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

describe("SessionMemberDetailDrawer (task-1688)", () => {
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
                deliveryDefaults: [],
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
