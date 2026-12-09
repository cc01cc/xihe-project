import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { defineComponent, nextTick } from "vue";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import ChatPanel from "../components/ChatPanel.vue";
import { useChatStore } from "../stores/chat.ts";
import { useSessionStore } from "../../../../stores/session";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { i18n } from "../../../../i18n";
import { api, type ApiSessionMessage } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import type { Message, SessionRunSummary } from "../../../../types";

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
        warning: vi.fn<(message: string) => void>(),
        info: vi.fn<(message: string) => void>(),
    },
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getSessionBranches: vi.fn<typeof api.getSessionBranches>(),
            getMessages: vi.fn<typeof api.getMessages>(),
            getFollowUpQueue: vi.fn<typeof api.getFollowUpQueue>(),
            getSessionDerivedState: vi.fn<typeof api.getSessionDerivedState>(),
            listSessionRuns: vi.fn<typeof api.listSessionRuns>(),
            getSessionDispatchQueue: vi.fn<typeof api.getSessionDispatchQueue>(),
            getSession: vi.fn<typeof api.getSession>(),
            getPendingApprovals: vi.fn<typeof api.getPendingApprovals>(),
            getSessionTeamTasks: vi.fn<typeof api.getSessionTeamTasks>(),
        },
    };
});

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const SESSION_ID = "22222222-2222-4222-8222-222222222222";
const BRANCH_ID = "33333333-3333-4333-8333-333333333333";
const RUN_OK = "44444444-4444-4444-8444-444444444444";
const RUN_FAILED = "55555555-5555-4555-8555-555555555555";

const MessageListStub = defineComponent({
    name: "MessageList",
    props: {
        messages: { type: Array, required: true },
        runs: { type: Array, default: () => [] },
    },
    template: '<div data-testid="message-list-stub" />',
});

function rawUser(id: string, content: string, runId?: string, runStatus?: string) {
    return {
        id,
        sessionId: SESSION_ID,
        role: "USER",
        content,
        createdAt: "2026-12-03T10:00:00.000Z",
        runId,
        runStatus,
    } as unknown as ApiSessionMessage;
}

function rawAssistant(id: string, content: string, runId: string, runStatus: string) {
    return {
        id,
        sessionId: SESSION_ID,
        role: "ASSISTANT",
        content,
        createdAt: "2026-12-03T10:00:01.000Z",
        runId,
        runStatus,
    } as unknown as ApiSessionMessage;
}

function runSummary(runId: string, status: string, terminalOutcome: string): SessionRunSummary {
    return {
        runId,
        sessionId: SESSION_ID,
        origin: "user_submission",
        status,
        terminalOutcome,
        errorCode: null,
        createdAt: "2026-12-03T10:00:00.000Z",
        terminalAt: "2026-12-03T10:00:02.000Z",
        waitingOnRunId: null,
        waitingToolCallId: null,
    } as unknown as SessionRunSummary;
}

async function mountDirectRoute() {
    const router = createRouter({
        history: createMemoryHistory(),
        routes: [
            {
                path: "/workbench/:workspaceId/session/:sessionId",
                name: "workbench-session",
                component: { template: "<div />" },
            },
        ],
    });
    await router.push(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);
    await router.isReady();
    useSessionStore().applySessionRecord({
        id: SESSION_ID,
        title: "Cold history",
        workspaceId: WORKSPACE_ID,
        agentPrincipalId: "00000000-0000-4000-8000-0000000000a1",
        modelProvider: "deepseek",
        modelName: "deepseek-flash",
        providerConnectionId: "conn-1",
        connectionRevision: 2,
        createdAt: "2026-12-03T10:00:00.000Z",
        updatedAt: "2026-12-03T10:00:00.000Z",
    } as never);
    return mount(ChatPanel, {
        props: { sessionId: SESSION_ID, toolMode: "workspace" },
        global: {
            plugins: [i18n, router],
            stubs: {
                SessionSettingsPanel: true,
                ChatRunStatusBanners: true,
                SessionDerivedStatePanel: true,
                ChatFailedSendNotice: true,
                ChatRunStateMarkers: true,
                MessageList: MessageListStub,
                ChatEmptyState: true,
                GuidancePanel: true,
                TeamBoardPanel: true,
                FollowUpQueuePanel: true,
                ChatDispatchQueueNotice: true,
                ChatSteerBanner: true,
                InputArea: true,
                ChatPanelDialogs: true,
                SSEStream: true,
            },
        },
    });
}

beforeEach(() => {
    setActivePinia(createPinia());
    const participants = useSessionParticipantsStore();
    participants.sessionId = SESSION_ID;
    participants.participants = [
        {
            participantId: "p-agent",
            principalKind: "AGENT",
            principalId: "agent-1",
            displayName: "Agent",
            role: "MEMBER",
            deliveryDefaults: ["to"],
            orderIndex: 10,
            wakePolicy: "ALL_MESSAGES",
            respondPolicy: "ALWAYS",
            disabledAt: null,
            defaultModelProvider: "deepseek",
            defaultModelName: "deepseek-flash",
        },
    ];
    vi.mocked(api.getSessionBranches).mockReset();
    vi.mocked(api.getMessages).mockReset();
    vi.mocked(api.getFollowUpQueue).mockReset().mockResolvedValue({
        sessionId: SESSION_ID,
        queueState: "empty",
        outstandingCount: 0,
        capacityLimit: 5,
        pauseReason: null,
        items: [],
    });
    vi.mocked(api.getSessionDerivedState).mockReset().mockResolvedValue({
        sessionId: SESSION_ID,
        activeChildren: [],
        terminalNotices: [],
    });
    vi.mocked(api.listSessionRuns).mockReset().mockResolvedValue({
        sessionId: SESSION_ID,
        page: 0,
        size: 100,
        runs: [],
    });
    vi.mocked(api.getSessionDispatchQueue).mockReset().mockResolvedValue({
        sessionId: SESSION_ID,
        queue: [],
    });
    vi.mocked(api.getSession)
        .mockReset()
        .mockResolvedValue({
            id: SESSION_ID,
            title: "Cold history",
            workspaceId: WORKSPACE_ID,
            agentPrincipalId: "00000000-0000-4000-8000-0000000000a1",
            modelProvider: "deepseek",
            modelName: "deepseek-flash",
            providerConnectionId: "conn-1",
            connectionRevision: 2,
            createdAt: "2026-12-03T10:00:00.000Z",
            updatedAt: "2026-12-03T10:00:00.000Z",
        } as never);
    vi.mocked(api.getPendingApprovals).mockReset().mockResolvedValue([]);
    vi.mocked(api.getSessionTeamTasks).mockReset().mockResolvedValue([]);
});

describe("task-1813 direct-route history cold load", () => {
    it("requests messages after a late branch result survives a cache invalidation, exactly once", async () => {
        let releaseBranches!: (value: {
            sessionId: string;
            items: Array<{
                branchId: string;
                parentBranchId: null;
                forkPointMessageId: null;
                forkPointRunId: null;
                createdAt: string;
            }>;
        }) => void;
        vi.mocked(api.getSessionBranches).mockReturnValue(
            new Promise((resolve) => {
                releaseBranches = resolve;
            }),
        );
        vi.mocked(api.getMessages).mockResolvedValue({
            messages: [rawUser("u-1", "first prompt"), rawUser("u-2", "second prompt")],
            nextCursor: null,
            truncated: false,
        });

        const wrapper = await mountDirectRoute();
        await flushPromises();
        expect(vi.mocked(api.getSessionBranches)).toHaveBeenCalledTimes(1);
        expect(vi.mocked(api.getMessages)).not.toHaveBeenCalled();

        // A cold route can clear the branch cache while the one branch read is in flight.
        // The version guard rightly drops the store write; the returned rows must still
        // drive this history load.
        useChatStore().clearSessionBranches(SESSION_ID);
        releaseBranches({
            sessionId: SESSION_ID,
            items: [
                {
                    branchId: BRANCH_ID,
                    parentBranchId: null,
                    forkPointMessageId: null,
                    forkPointRunId: null,
                    createdAt: "2026-12-03T10:00:00.000Z",
                },
            ],
        });
        await flushPromises();
        await nextTick();
        await flushPromises();

        expect(vi.mocked(api.getMessages)).toHaveBeenCalledTimes(1);
        expect(vi.mocked(api.getMessages).mock.calls[0]?.[1]).toBe(BRANCH_ID);
        expect(
            useChatStore()
                .getMessages(SESSION_ID)
                .map((message) => message.content),
        ).toEqual(["first prompt", "second prompt"]);

        // The branch store write also wakes the branch watcher. The completed first load
        // owns that transition, so extra flushes must not replay the same history request.
        await nextTick();
        await flushPromises();
        expect(vi.mocked(api.getMessages)).toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });

    it("keeps the user prompt outside a collapsed failed-run block", async () => {
        vi.mocked(api.getSessionBranches).mockResolvedValue({
            sessionId: SESSION_ID,
            items: [
                {
                    branchId: BRANCH_ID,
                    parentBranchId: null,
                    forkPointMessageId: null,
                    forkPointRunId: null,
                    createdAt: "2026-12-03T10:00:00.000Z",
                },
            ],
        });
        vi.mocked(api.getMessages).mockResolvedValue({
            messages: [
                rawUser("ok-user", "successful prompt", RUN_OK, "succeeded"),
                rawAssistant("ok-assistant", "successful answer", RUN_OK, "succeeded"),
                rawUser("failed-user", "failed prompt", RUN_FAILED, "failed"),
                rawAssistant("failed-assistant", "failure detail", RUN_FAILED, "failed"),
            ],
            nextCursor: null,
            truncated: false,
        });
        vi.mocked(api.listSessionRuns).mockResolvedValue({
            sessionId: SESSION_ID,
            page: 0,
            size: 100,
            runs: [
                runSummary(RUN_OK, "succeeded", "success"),
                runSummary(RUN_FAILED, "failed", "error"),
            ],
        });

        const wrapper = await mountDirectRoute();
        await flushPromises();
        await nextTick();
        await flushPromises();

        const list = wrapper.findComponent({ name: "MessageList" });
        const projected = list.props("messages") as Message[];
        const byId = new Map(projected.map((message) => [message.id, message]));
        expect(byId.get("ok-user")?.runId).toBe(RUN_OK);
        expect(byId.get("failed-user")?.runId).toBeUndefined();
        expect(byId.get("failed-assistant")?.runId).toBe(RUN_FAILED);
        wrapper.unmount();
    });
});
