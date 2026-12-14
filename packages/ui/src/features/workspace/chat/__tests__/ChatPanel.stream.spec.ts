import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { nextTick, ref } from "vue";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { useSessionStore } from "../../../../stores/session";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { useConfigStore } from "../../../../stores/config";
import ChatPanel from "../components/ChatPanel.vue";
import ApprovalModal from "../components/ApprovalModal.vue";
import { i18n } from "../../../../i18n";
import { api, type ApiFollowUpQueueSnapshot } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import { messagePage } from "../../../../test-utils/messagePage";
import { useAgentStore } from "../../../../stores/agent";
import { useChatStore } from "../stores/chat.ts";
import type { ApprovalRequest } from "../../../../types";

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
            decideChatApproval: vi.fn<typeof api.decideChatApproval>(),
            getPendingApprovals: vi.fn<typeof api.getPendingApprovals>(),
            getMessages: vi.fn<typeof api.getMessages>(),
            getSessionBranches: vi.fn<typeof api.getSessionBranches>(),
            createSessionBranch: vi.fn<typeof api.createSessionBranch>(),
            getFollowUpQueue: vi.fn<typeof api.getFollowUpQueue>(),
            enqueueFollowUp: vi.fn<typeof api.enqueueFollowUp>(),
            enqueueFollowUpDetailed: vi.fn<typeof api.enqueueFollowUpDetailed>(),
            withdrawFollowUp: vi.fn<typeof api.withdrawFollowUp>(),
            continueFollowUpQueue: vi.fn<typeof api.continueFollowUpQueue>(),
            getSessionDerivedState: vi.fn<typeof api.getSessionDerivedState>(),
            listSessionRuns: vi.fn<typeof api.listSessionRuns>(),
            getSessionDispatchQueue: vi.fn<typeof api.getSessionDispatchQueue>(),
            // 首条消息后的那一次会话重读走这里，必须可计数（否则测不到「只读一次」）。
            getSession: vi.fn<typeof api.getSession>(),
        },
    };
});

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    REQUEST_ID = "11111111-1111-4111-8111-111111111111";
const RUN_ID = "33333333-3333-4333-8333-333333333333";
const ROOT_BRANCH_ID = "44444444-4444-4444-8444-444444444444";

function followUpSnapshot(
    overrides: Partial<ApiFollowUpQueueSnapshot> = {},
): ApiFollowUpQueueSnapshot {
    return {
        sessionId: SESSION_ID,
        queueState: "empty",
        outstandingCount: 0,
        capacityLimit: 5,
        pauseReason: null,
        items: [],
        ...overrides,
    };
}

const approval: ApprovalRequest = {
    requestId: REQUEST_ID,
    runId: RUN_ID,
    sessionId: SESSION_ID,
    tool: "write_file",
    action: "write file",
    details: "/test.txt",
    state: "pending",
    policy: {
        effect: "ask",
        sourceLayer: "workspace",
        matchedRule: null,
        reason: "No matching allow rule",
        mode: "manual",
        actionClass: "write",
        shape: "structured",
    },
};

/**
 * 挂载 ChatPanel。
 *
 * `attachedTo` 只在**焦点用例**里传 `document.body`：jsdom 对脱离文档树的元素调用 `focus`
 * 不会改变 `document.activeElement`，不挂载就测不到"焦点去哪了"。
 */
/**
 * 最小 router：`useComposeDeeplink`在 setup 期调用 `useRouter`，
 * 缺注入会让整个 spec 的 28 个用例在 mount 阶段抛
 * `TypeError: Cannot read properties of undefined (reading 'currentRoute')`（2026-11-06 实测基线红）。
 * 这里给一个内存 router 兜住注入，路由能力本身不在本 spec 的验证范围内。
 */
function testRouter() {
    return createRouter({
        history: createMemoryHistory(),
        routes: [{ path: "/:pathMatch(.*)*", component: { template: "<div />" } }],
    });
}

function mountPanel(attachedTo?: HTMLElement) {
    // 这些用例钉 enqueue/branch 契约；会话行模型列不参与 Agent Run 守卫。
    useSessionStore().applySessionRecord({
        id: SESSION_ID,
        title: "T",
        workspaceId: "workspace-1",
        agentPrincipalId: "00000000-0000-4000-8000-0000000000a1",
        modelProvider: "deepseek",
        modelName: "deepseek-flash",
        providerConnectionId: "conn-1",
        connectionRevision: 2,
        createdAt: "2026-11-04T10:00:00Z",
        updatedAt: "2026-11-04T10:00:00Z",
    } as never);

    return mount(ChatPanel, {
        props: { sessionId: SESSION_ID },
        // 焦点用例必须挂到 `document`，否则 jsdom 里 `element.focus` 不生效
        // （脱离文档树的元素调用 focus 后 `document.activeElement` 仍是 body）。
        attachTo: attachedTo,
        global: {
            plugins: [i18n, testRouter()],
            stubs: {
                SSEStream: true,
                InputArea: true,
                MessageList: true,
                SessionPolicyControls: true,
                SessionContextTemplate: true,
                ContextSourcesU1: true,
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
            participantId: "p-other",
            principalKind: "AGENT",
            principalId: "agent-other",
            displayName: "Agent Other",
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
    const config = useConfigStore();
    config.providerConnections = [
        {
            id: "connection-deepseek-default",
            providerId: "deepseek",
            connectionKey: "default",
            apiTypeId: "openai-chat",
            apiTypeVersion: 1,
            operation: "chat",
            label: "DeepSeek default",
            scope: "USER",
            modelDiscovery: "curated",
            manualModels: [],
            hasKey: true,
            enabled: true,
            status: "READY",
            revision: 1,
        } as never,
    ];
    config.providerConnectionsLoaded = true;
    vi.mocked(api.decideChatApproval).mockReset();
    vi.mocked(api.getPendingApprovals).mockReset();
    vi.mocked(api.getPendingApprovals).mockResolvedValue([]);
    vi.mocked(api.getMessages).mockReset();
    vi.mocked(api.getMessages).mockResolvedValue(messagePage([]));
    vi.mocked(api.getSessionBranches).mockReset();
    vi.mocked(api.getSessionBranches).mockResolvedValue({
        sessionId: SESSION_ID,
        items: [
            {
                branchId: ROOT_BRANCH_ID,
                parentBranchId: null,
                forkPointMessageId: null,
                forkPointRunId: null,
                createdAt: "2026-09-29T00:00:00Z",
            },
        ],
    });
    vi.mocked(api.createSessionBranch).mockReset();
    vi.mocked(api.getFollowUpQueue).mockReset().mockResolvedValue(followUpSnapshot());
    vi.mocked(api.enqueueFollowUp).mockReset();
    vi.mocked(api.enqueueFollowUpDetailed).mockReset();
    vi.mocked(api.withdrawFollowUp).mockReset();
    vi.mocked(api.continueFollowUpQueue).mockReset();
    vi.mocked(api.getSessionDerivedState).mockReset();
    vi.mocked(api.getSessionDerivedState).mockResolvedValue({
        sessionId: SESSION_ID,
        activeChildren: [],
        terminalNotices: [],
    });
    vi.mocked(api.listSessionRuns).mockReset();
    vi.mocked(api.getSessionDispatchQueue).mockReset().mockResolvedValue({
        sessionId: SESSION_ID,
        queue: [],
    });
    vi.mocked(api.listSessionRuns).mockResolvedValue({
        sessionId: SESSION_ID,
        page: 0,
        size: 100,
        runs: [],
    });
    // 默认给一份「重读回来的会话」，让不关心这条路径的用例（发送边界）
    // 不会因为重读拿到 undefined 而多打一行 warn。
    vi.mocked(api.getSession).mockReset().mockResolvedValue({
        id: SESSION_ID,
        title: "T",
        workspaceId: "workspace-1",
        agentPrincipalId: "00000000-0000-4000-8000-0000000000a1",
        modelProvider: "deepseek",
        modelName: "deepseek-flash",
        providerConnectionId: "conn-1",
        connectionRevision: 2,
        createdAt: "2026-11-04T10:00:00Z",
        updatedAt: "2026-11-04T10:00:00Z",
    });
});

// 停泊态：CP 说 run 在排队时显示原因，run 一开始就消失。

// 审批等待面：弹窗关掉后仍有可读的状态区。

/**
 * 真栈首屏实测 `GET /api/v1/sessions/:id/messages?branchId=…&limit=50` 连发两条
 * （t=1453 / t=1455，同参数）。第一条来自 `watch(selectedBranchId)`（分支解析写回后触发），
 * 第二条来自 `watch(() => props.sessionId, …, { immediate: true })` 的 await 续体。
 * 修法是在「本会话正在解析分支」的窗口内让分支 watcher 让路，由首屏那一次自己发请求。
 * 该窗口判据（`branchesResolvingForSession`）删掉后本用例即红。
 */

/**
 * 判据 **2a（mock 层证据）**：独立会话发送前的**兜底预剥离**只允许吃掉附件。
 *
 * <p>⚠️ 这条**不覆盖 wire**：请求体字段是否真被 CP 接受、是否真起 run，要 2b 真栈另跑。
 * 这里钉的是**函数边界**（`ChatPanel.handleSend` → `SSEStream.sendMessage` 的实参）—— 即
 * 「UI 有没有在发出去之前把用户选的 to/cc/as 悄悄删掉」这件事，它在哪一层被决定就在哪一层被断言。</p>
 *
 * <p>这里断言的是函数边界：Agent Run 的模型守卫不能改写 TO/CC/AS 三个字段。
 * 线级行为由 mock spec 发送真实 `POST /api/v1/chat` 覆盖。</p>
 */

/**
 * （后续）：**首条消息之后**重读该会话一次。
 *
 * <p>事实：CP 已在首条 user-facing 消息落库的同一事务里把默认标题改成派生标题（`0cc9fb449`），
 * 但仓库没有 session-updated SSE、`POST /chat` 响应也不带标题 ⇒ 不重读就得刷新页面/切会话才见新名。
 * 这里钉的是 UI 欠下的那一次重读；wire 层（真浏览器 ≤2 s、不整页刷新）由 Playwright 另证。</p>
 *
 * <p>四条判据：① 首条消息 ⇒ **恰好一次** `GET /sessions/{id}`，新标题落进侧栏渲染的 live 投影；
 * ② 后续消息 ⇒ **不再重读**（每条都读等于每次对话多拉一遍会话投影）；③ 有历史的会话不算首条
 * ⇒ 零重读；④ 重读失败只留痕、不改投影、不重试。</p>
 */

describe("ChatPanel parked run", () => {
    it("explains a parked run with the CP reason instead of staying silent", async () => {
        const wrapper = mountPanel();
        useChatStore().setRunQueued(SESSION_ID, { runId: RUN_ID, reason: "agent_down" });
        await nextTick();

        const row = wrapper.find('[data-testid="chat-run-queued"]');
        expect(row.exists()).toBe(true);
        // Readable status region, not a colour-only signal (spec/ui/accessibility.md:16).
        expect(row.attributes("role")).toBe("status");
        expect(row.attributes("aria-live")).toBe("polite");
        expect(row.text()).toContain(i18n.global.t("chat.runState.queued"));
        expect(row.text()).toContain(i18n.global.t("chat.runState.reasonAgentDown"));

        // The parked view lives exactly as long as the wire fact does.
        useChatStore().createStreamingMessage(SESSION_ID, RUN_ID);
        await nextTick();
        expect(wrapper.find('[data-testid="chat-run-queued"]').exists()).toBe(false);
    });

    it("falls back to the generic hint when CP gives no reason or an unknown one", async () => {
        const wrapper = mountPanel();
        useChatStore().setRunQueued(SESSION_ID, { runId: RUN_ID });
        await nextTick();
        expect(wrapper.find('[data-testid="chat-run-queued"]').text()).toContain(
            i18n.global.t("chat.runState.queuedHint"),
        );

        useChatStore().setRunQueued(SESSION_ID, { runId: RUN_ID, reason: "something_new" });
        await nextTick();
        expect(wrapper.find('[data-testid="chat-run-queued"]').text()).toContain(
            i18n.global.t("chat.runState.queuedHint"),
        );
        expect(wrapper.find('[data-testid="chat-run-queued"]').text()).not.toContain(
            i18n.global.t("chat.runState.reasonAgentDown"),
        );
    });
});

describe("ChatPanel approval waiting surface", () => {
    it("keeps a readable status region after the modal is dismissed, wording shared with the pill", async () => {
        const wrapper = mountPanel();
        useAgentStore().addApprovalRequest(approval);
        await nextTick();
        await flushPromises();

        const row = wrapper.get('[data-testid="chat-approval-waiting"]');
        expect(row.attributes("role")).toBe("status");
        expect(row.attributes("aria-live")).toBe("polite");
        expect(row.text()).toContain(i18n.global.t("chat.runState.awaitingApproval"));
        expect(row.text()).toContain("write_file");

        wrapper.findComponent(ApprovalModal).vm.$emit("dismiss");
        await nextTick();

        // One resolver labelKey ⇒ the pill and the status row cannot drift apart.
        const pill = wrapper.get('[data-testid="pending-approval-reopen-pill"]');
        expect(pill.text()).toContain(i18n.global.t("chat.runState.awaitingApproval"));
        // The status row is not dismissible: it follows CP's pending state only.
        expect(wrapper.find('[data-testid="chat-approval-waiting"]').exists()).toBe(true);
    });

    it("upgrades the recovery banner to alert only for a failed state", async () => {
        const wrapper = mountPanel();
        const store = useChatStore();

        store.runRecovery[SESSION_ID] = {
            state: "resumed",
            runId: RUN_ID,
            message: "still running",
        };
        await nextTick();
        expect(wrapper.get('[data-testid="run-recovery-banner"]').attributes("role")).toBe(
            "status",
        );

        store.runRecovery[SESSION_ID] = {
            state: "failed",
            runId: RUN_ID,
            message: "guard stopped the run",
        };
        await nextTick();
        expect(wrapper.get('[data-testid="run-recovery-banner"]').attributes("role")).toBe("alert");
    });
});

describe("session stream status wiring", () => {
    function mountWithStream(
        connectionState: "connected" | "reconnecting" | "disconnected",
        reconnect = vi.fn<() => void>(),
    ) {
        return mount(ChatPanel, {
            props: { sessionId: SESSION_ID },
            global: {
                plugins: [i18n, testRouter()],
                stubs: {
                    SSEStream: {
                        template: "<span />",
                        setup: () => ({
                            connectionState: ref(connectionState),
                            connectionError: ref(null),
                            reconnect,
                        }),
                    },
                    InputArea: true,
                    MessageList: true,
                    SessionPolicyControls: true,
                    SessionContextTemplate: true,
                    ContextSourcesU1: true,
                },
            },
        });
    }

    it("shows a reconnectable banner only when the session stream is disconnected", async () => {
        const wrapper = mountWithStream("connected");
        expect(wrapper.find('[data-testid="session-stream-banner"]').exists()).toBe(false);
        wrapper.unmount();

        const reconnecting = mountWithStream("reconnecting");
        await nextTick();
        const status = reconnecting.get('[data-testid="session-stream-banner"]');
        expect(status.attributes("role")).toBe("status");
        expect(status.text()).toContain(i18n.global.t("chat.sessionStreamReconnecting"));
        expect(reconnecting.find('[data-testid="session-stream-reconnect"]').exists()).toBe(false);
        reconnecting.unmount();

        const reconnect = vi.fn<() => void>();
        const disconnected = mountWithStream("disconnected", reconnect);
        await nextTick();
        expect(disconnected.get('[data-testid="session-stream-banner"]').attributes("role")).toBe(
            "alert",
        );
        expect(disconnected.text()).toContain(i18n.global.t("chat.sessionStreamDisconnected"));
        const reconnectButton = disconnected.find('[data-testid="session-stream-reconnect"]');
        expect(reconnectButton.exists()).toBe(true);
        await reconnectButton.trigger("click");
        expect(reconnect).toHaveBeenCalledTimes(1);
        disconnected.unmount();
    });
});

describe("刷新重开（冷启动）在途 run 的投影追平", () => {
    it("存在非终态 run 时周期性重拉历史，终态补齐后停止", async () => {
        vi.useFakeTimers();
        try {
            // 计数驱动（不是 mockResolvedValueOnce 链）： 起 `listSessionRuns` 的
            // 消费者可能不止一个（会话激活期的追平循环 + 终态点刷新），"谁先调用"不该改变
            // 语义。这里钉的是**第 N 次看到的状态序列**：前两次仍在途，第三次起终态。
            let listCalls = 0;
            vi.mocked(api.listSessionRuns)
                .mockReset()
                .mockImplementation(async () => {
                    listCalls += 1;
                    const status = listCalls <= 2 ? "streaming" : "succeeded";
                    return {
                        sessionId: SESSION_ID,
                        page: 0,
                        size: 50,
                        runs: [{ runId: "run-active", status }],
                    } as never;
                });
            const wrapper = mountPanel();
            await flushPromises();

            // 基线：挂载的历史加载 + immediate tick 见到在途 run 的第一次追平。
            const baseline = vi.mocked(api.getMessages).mock.calls.length;
            expect(baseline).toBeGreaterThanOrEqual(1);

            // 第 2 次 tick：仍在途（streaming）→ 继续重拉（追平不中断）。
            await vi.advanceTimersByTimeAsync(1000);
            await flushPromises();
            const afterInFlightTick = vi.mocked(api.getMessages).mock.calls.length;
            expect(afterInFlightTick).toBeGreaterThan(baseline);

            // 第 3 次 tick：已终态（succeeded）→ 再拉一次（把补齐的 assistant 消息带回来）后停止。
            await vi.advanceTimersByTimeAsync(1000);
            await flushPromises();
            expect(vi.mocked(api.getMessages).mock.calls.length).toBe(afterInFlightTick + 1);

            // 停止后不再增长。
            await vi.advanceTimersByTimeAsync(5000);
            await flushPromises();
            expect(vi.mocked(api.getMessages).mock.calls.length).toBe(afterInFlightTick + 1);

            wrapper.unmount();
        } finally {
            vi.useRealTimers();
        }
    });

    it("冷启动无在途 run 时不产生额外历史请求", async () => {
        vi.useFakeTimers();
        try {
            // 计数驱动：会话激活期只有追平循环这一个 `listSessionRuns` 消费者（
            // 起会话切换不再另发一次），因此断言强度保持「恰好 1 次」。
            let listCalls = 0;
            vi.mocked(api.listSessionRuns)
                .mockReset()
                .mockImplementation(async () => {
                    listCalls += 1;
                    return {
                        sessionId: SESSION_ID,
                        page: 0,
                        size: 50,
                        runs: [],
                    } as never;
                });
            const wrapper = mountPanel();
            await flushPromises();
            const mountCalls = vi.mocked(api.getMessages).mock.calls.length;

            await vi.advanceTimersByTimeAsync(5000);
            await flushPromises();
            expect(vi.mocked(api.getMessages).mock.calls.length).toBe(mountCalls);
            expect(vi.mocked(api.listSessionRuns).mock.calls.length).toBe(1);
            expect(listCalls).toBe(1);

            wrapper.unmount();
        } finally {
            vi.useRealTimers();
        }
    });
});

describe("ChatPanel first-screen message history", () => {
    it("requests the first message page once while branches resolve", async () => {
        // 首屏请求故意挂在途：重复请求的真实形态是「两条同时在飞」，
        // 若让第一条先落地再断言，Vue 的 watcher 冲刷时机差异会掩盖问题。
        let releaseFirstPage: () => void = () => undefined;
        vi.mocked(api.getMessages).mockImplementation(
            () => new Promise((resolve) => (releaseFirstPage = () => resolve(messagePage([])))),
        );

        const wrapper = mountPanel();
        await nextTick();
        await flushPromises();

        expect(vi.mocked(api.getSessionBranches)).toHaveBeenCalledTimes(1);
        expect(vi.mocked(api.getMessages)).toHaveBeenCalledTimes(1);
        expect(vi.mocked(api.getMessages).mock.calls[0]?.[1]).toBe(ROOT_BRANCH_ID);

        releaseFirstPage();
        await flushPromises();
        expect(vi.mocked(api.getMessages)).toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });
});
