import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { defineComponent, h } from "vue";
import { useAuthStore } from "../../../../stores/auth";
import { fetchWorkspaceMcpEffective } from "../../../../services/workspaceMcp";
import type * as workspaceMcpModule from "../../../../services/workspaceMcp";
import type { SessionParticipantView } from "../../../../types/participant";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import SessionMcpBudgetSection from "../SessionMcpBudgetSection.vue";

vi.mock("../../../../services/workspaceMcp", () => ({
    fetchWorkspaceMcpEffective: vi.fn<typeof workspaceMcpModule.fetchWorkspaceMcpEffective>(),
}));

const BudgetPanelStub = defineComponent({
    props: {
        layer: { type: String, default: "" },
        workspaceId: { type: String, default: "" },
        sessionId: { type: String, default: "" },
        serverNames: { type: Array, default: () => [] },
        canManage: { type: Boolean, default: false },
    },
    setup: (props) => () =>
        h("div", {
            "data-testid": "stub-budget-panel",
            "data-layer": props.layer,
            "data-workspace": props.workspaceId,
            "data-session": props.sessionId,
            "data-servers": (props.serverNames as string[]).join(","),
            "data-can-manage": String(props.canManage),
        }),
});

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const WORKSPACE_ID = "22222222-2222-4222-8222-222222222222";

function mountSection() {
    return mount(SessionMcpBudgetSection, {
        props: { sessionId: SESSION_ID, workspaceId: WORKSPACE_ID },
        global: { stubs: { McpBudgetPanel: BudgetPanelStub } },
    });
}

function seedPermission(actionClass: string | null): void {
    useAuthStore().selfPermissions = {
        userId: "user-1",
        instanceCapabilities: [],
        instancePermissions: [],
        workspaces: [
            {
                workspaceId: WORKSPACE_ID,
                permissions: actionClass ? [{ actionClass, resource: "*" }] : [],
            },
        ],
    };
}

function seedParticipants(role: SessionParticipantView["role"], selfOwned: boolean): void {
    useSessionParticipantsStore().participants = [
        {
            participantId: "participant-1",
            principalKind: "HUMAN",
            principalId: "user-1",
            role,
            orderIndex: 10,
            wakePolicy: "ALL_MESSAGES",
            respondPolicy: "ALWAYS",
            selfOwned,
        },
    ];
}

beforeEach(() => {
    setActivePinia(createPinia());
    vi.mocked(fetchWorkspaceMcpEffective).mockReset();
    vi.mocked(fetchWorkspaceMcpEffective).mockResolvedValue([
        { name: "playwright", transport: "stdio", providerLabel: "", enabled: true },
        { name: "github", transport: "http", providerLabel: "", enabled: true },
    ]);
    seedPermission(null);
    seedParticipants("MEMBER", false);
});

describe("SessionMcpBudgetSection (task-1858)", () => {
    it("mounts the shared budget panel as the session layer with effective server names", async () => {
        const wrapper = mountSection();
        await flushPromises();

        expect(fetchWorkspaceMcpEffective).toHaveBeenCalledWith(WORKSPACE_ID);
        const panel = wrapper.get('[data-testid="stub-budget-panel"]');
        expect(panel.attributes("data-layer")).toBe("session");
        expect(panel.attributes("data-workspace")).toBe(WORKSPACE_ID);
        expect(panel.attributes("data-session")).toBe(SESSION_ID);
        expect(panel.attributes("data-servers")).toBe("playwright,github");
        expect(panel.attributes("data-can-manage")).toBe("false");
    });

    it("lets the session owner write without requiring an extra capability", async () => {
        seedParticipants("OWNER", true);
        const wrapper = mountSection();
        await flushPromises();

        expect(wrapper.get('[data-testid="stub-budget-panel"]').attributes("data-can-manage")).toBe(
            "true",
        );
    });

    it("lets a non-owner write only with MANAGE_SESSION_CONFIG", async () => {
        seedPermission("action:MANAGE_SESSION_CONFIG");
        const wrapper = mountSection();
        await flushPromises();

        expect(wrapper.get('[data-testid="stub-budget-panel"]').attributes("data-can-manage")).toBe(
            "true",
        );
    });

    it("keeps a non-owner read-only without MANAGE_SESSION_CONFIG", async () => {
        seedPermission("action:MANAGE_WORKSPACE_MEMBERS");
        const wrapper = mountSection();
        await flushPromises();

        expect(wrapper.get('[data-testid="stub-budget-panel"]').attributes("data-can-manage")).toBe(
            "false",
        );
    });
});
