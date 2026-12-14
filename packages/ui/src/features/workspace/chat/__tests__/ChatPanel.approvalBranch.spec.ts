import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { nextTick } from "vue";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { useSessionStore } from "../../../../stores/session";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { useConfigStore } from "../../../../stores/config";
import ChatPanel from "../components/ChatPanel.vue";
import ApprovalModal from "../components/ApprovalModal.vue";
import MessageList from "../components/MessageList.vue";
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

describe("ChatPanel branch actions", () => {
    it("creates a branch from a message, reloads the list and selects the result", async () => {
        const anchorMessageId = "55555555-5555-4555-8555-555555555555";
        const childBranchId = "66666666-6666-4666-8666-666666666666";
        const root = {
            branchId: ROOT_BRANCH_ID,
            parentBranchId: null,
            forkPointMessageId: null,
            forkPointRunId: null,
            createdAt: "2026-09-29T00:00:00Z",
        };
        const child = {
            branchId: childBranchId,
            parentBranchId: ROOT_BRANCH_ID,
            forkPointMessageId: anchorMessageId,
            forkPointRunId: RUN_ID,
            createdAt: "2026-09-29T00:01:00Z",
        };
        vi.mocked(api.getSessionBranches)
            .mockReset()
            .mockResolvedValueOnce({ sessionId: SESSION_ID, items: [root] })
            .mockResolvedValueOnce({ sessionId: SESSION_ID, items: [root, child] });
        vi.mocked(api.createSessionBranch).mockReset().mockResolvedValue({
            branchId: childBranchId,
            parentBranchId: ROOT_BRANCH_ID,
            forkPointMessageId: anchorMessageId,
        });
        vi.mocked(api.getMessages).mockResolvedValue(
            messagePage([
                {
                    id: anchorMessageId,
                    sessionId: SESSION_ID,
                    role: "ASSISTANT",
                    content: "terminal anchor",
                    createdAt: "2026-09-29T00:00:00Z",
                    runId: RUN_ID,
                    runStatus: "succeeded",
                    attachments: [],
                },
            ]),
        );
        useChatStore().addMessage(SESSION_ID, {
            id: anchorMessageId,
            sessionId: SESSION_ID,
            role: "assistant",
            content: "terminal anchor",
            timestamp: "2026-09-29T00:00:00Z",
            runId: RUN_ID,
            runStatus: "succeeded",
        });

        const wrapper = mountPanel();
        await flushPromises();
        wrapper.findComponent(MessageList).vm.$emit("branch", anchorMessageId);
        await flushPromises();

        expect(api.createSessionBranch).toHaveBeenCalledWith(
            SESSION_ID,
            { sourceBranchId: ROOT_BRANCH_ID, anchorMessageId },
            expect.any(String),
        );
        expect(useChatStore().getSelectedBranchId(SESSION_ID)).toBe(childBranchId);
        wrapper.unmount();
    });

    it("replaces optimistic streaming IDs with canonical persisted message IDs on terminal", async () => {
        const canonicalId = "77777777-7777-4777-8777-777777777777";
        vi.mocked(api.getMessages).mockResolvedValue(
            messagePage([
                {
                    id: canonicalId,
                    sessionId: SESSION_ID,
                    role: "ASSISTANT",
                    content: "persisted answer",
                    createdAt: "2026-09-29T00:00:00Z",
                    runId: RUN_ID,
                    runStatus: "succeeded",
                    attachments: [],
                },
            ]),
        );
        const wrapper = mountPanel();
        await flushPromises();
        const store = useChatStore();
        store.setSessionRunState(SESSION_ID, "thinking", RUN_ID);
        store.addMessage(SESSION_ID, {
            id: "client-stream-id",
            sessionId: SESSION_ID,
            role: "assistant",
            content: "streaming answer",
            timestamp: "2026-09-29T00:00:00Z",
            runId: RUN_ID,
            branchId: ROOT_BRANCH_ID,
            runStatus: "streaming",
        });
        expect(store.isStreaming(SESSION_ID)).toBe(true);
        await nextTick();

        store.setSessionRunState(SESSION_ID, "idle");
        expect(store.isStreaming(SESSION_ID)).toBe(false);
        await nextTick();
        await flushPromises();

        expect(api.getMessages).toHaveBeenLastCalledWith(
            SESSION_ID,
            ROOT_BRANCH_ID,
            expect.objectContaining({ limit: expect.any(Number) }),
        );
        expect(store.getMessages(SESSION_ID).map((message) => message.id)).toEqual([canonicalId]);
        wrapper.unmount();
    });

    it("keeps the terminal error detail through a history refresh", async () => {
        const canonicalId = "88888888-8888-4888-8888-888888888888";
        vi.mocked(api.getMessages).mockResolvedValue(
            messagePage([
                {
                    id: canonicalId,
                    sessionId: SESSION_ID,
                    role: "ASSISTANT",
                    content: "partial answer",
                    createdAt: "2026-10-12T00:00:00Z",
                    runId: RUN_ID,
                    runStatus: "failed",
                    terminalOutcome: "error",
                    errorCode: "RUN_BUDGET_EXHAUSTED",
                    errorDetail: "budgetDimension=tokens",
                    attachments: [],
                },
            ]),
        );
        const wrapper = mountPanel();
        await flushPromises();

        const refreshed = useChatStore()
            .getMessages(SESSION_ID)
            .find((message) => message.id === canonicalId);
        expect(refreshed?.errorCode).toBe("RUN_BUDGET_EXHAUSTED");
        expect(refreshed?.error).toBe("budgetDimension=tokens");
        wrapper.unmount();
    });

    // 快照截断态随历史 DTO 映射进 Message（渲染侧据此显示已保留/总数）。
    it("carries the persisted toolCalls truncation state through a history refresh", async () => {
        const canonicalId = "aaaaaaaa-1111-4111-8111-111111111111";
        vi.mocked(api.getMessages).mockResolvedValue(
            messagePage([
                {
                    id: canonicalId,
                    sessionId: SESSION_ID,
                    role: "ASSISTANT",
                    content: "",
                    createdAt: "2026-11-10T00:00:00Z",
                    runId: RUN_ID,
                    runStatus: "succeeded",
                    attachments: [],
                    toolCalls: [
                        {
                            id: "tc-persisted-1",
                            name: "read_file",
                            arguments: "{}",
                            status: "completed",
                            startedAt: "2026-11-28T00:00:00Z",
                        },
                    ],
                    toolCallsTruncated: true,
                    toolCallsTotal: 250,
                },
            ]),
        );
        const wrapper = mountPanel();
        await flushPromises();

        const refreshed = useChatStore()
            .getMessages(SESSION_ID)
            .find((message) => message.id === canonicalId);
        expect(refreshed?.toolCallsTruncated).toBe(true);
        expect(refreshed?.toolCallsTotal).toBe(250);
        expect(refreshed?.toolCalls).toHaveLength(1);
        wrapper.unmount();
    });

    /**
     * the user-visible symptom is "a session reload loses the thinking".
     * This pins the history path end-to-end at the panel level — a persisted assistant Message
     * carrying `reasoning` must re-render as a thinking part after a refresh, and a row
     * persisted without the field must render none.
     */
    it("replays persisted reasoning after a history refresh", async () => {
        const reasoningId = "99999999-9999-4999-8999-999999999999";
        const legacyId = "99999999-9999-4999-8999-888888888888";
        vi.mocked(api.getMessages).mockResolvedValue(
            messagePage([
                {
                    id: reasoningId,
                    sessionId: SESSION_ID,
                    role: "ASSISTANT",
                    content: "persisted answer",
                    reasoning: "思考过程第一行\n思考过程第二行",
                    createdAt: "2026-11-10T00:00:00Z",
                    runId: RUN_ID,
                    runStatus: "succeeded",
                    attachments: [],
                },
                {
                    id: legacyId,
                    sessionId: SESSION_ID,
                    role: "ASSISTANT",
                    content: "pre-V150 answer",
                    createdAt: "2026-11-01T00:00:00Z",
                    runId: RUN_ID,
                    runStatus: "succeeded",
                    attachments: [],
                },
            ]),
        );
        const wrapper = mountPanel();
        await flushPromises();

        const messages = useChatStore().getMessages(SESSION_ID);
        const withReasoning = messages.find((message) => message.id === reasoningId);
        expect(withReasoning?.parts).toEqual([
            { type: "reasoning", content: "思考过程第一行\n思考过程第二行" },
            { type: "text", content: "persisted answer" },
        ]);

        // A row persisted without `reasoning` keeps the "no reasoning ⇒ no thinking block" path.
        const legacy = messages.find((message) => message.id === legacyId);
        expect(legacy?.parts ?? []).toEqual([{ type: "text", content: "pre-V150 answer" }]);
        wrapper.unmount();
    });
});

describe("ChatPanel approval dismiss and reopen pill", () => {
    it("dismisses locally with zero decisions and reopens from the pill", async () => {
        const decideChatApproval = vi.mocked(api.decideChatApproval);
        decideChatApproval.mockResolvedValue({
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
            decision: "once",
        });
        const wrapper = mountPanel();
        useAgentStore().addApprovalRequest(approval);
        await nextTick();
        await flushPromises();

        const modal = wrapper.findComponent(ApprovalModal);
        expect(modal.props("show")).toBe(true);

        modal.vm.$emit("dismiss");
        await nextTick();

        expect(decideChatApproval).not.toHaveBeenCalled();
        expect(modal.props("show")).toBe(false);
        const pill = wrapper.find('[data-testid="pending-approval-reopen-pill"]');
        expect(pill.exists()).toBe(true);
        expect(pill.attributes("type")).toBe("button");
        expect((pill.text() ?? "").trim().length).toBeGreaterThan(0);

        await pill.trigger("click");
        await nextTick();

        expect(modal.props("show")).toBe(true);
        expect(wrapper.find('[data-testid="pending-approval-reopen-pill"]').exists()).toBe(false);

        await wrapper.find('[data-testid="approval-approve"]').trigger("click");
        await flushPromises();

        expect(decideChatApproval).toHaveBeenCalledTimes(1);
        expect(decideChatApproval).toHaveBeenCalledWith(REQUEST_ID, { decision: "once" });
    });

    it("keeps the dispatch_unknown recovery entry shown after a dismiss", async () => {
        const wrapper = mountPanel();
        useAgentStore().addApprovalRequest({ ...approval, state: "dispatch_unknown" });
        await nextTick();
        await flushPromises();

        const modal = wrapper.findComponent(ApprovalModal);
        expect(modal.props("show")).toBe(true);

        modal.vm.$emit("dismiss");
        await nextTick();

        expect(modal.props("show")).toBe(true);
        expect(wrapper.find('[data-testid="pending-approval-reopen-pill"]').exists()).toBe(false);
        expect(vi.mocked(api.decideChatApproval)).not.toHaveBeenCalled();
    });

    // a decision that can no longer be taken must not keep asking for one.
    it("retires the reopen pill once the approval's run is terminal", async () => {
        const wrapper = mountPanel();
        await flushPromises();

        useChatStore().addMessage(SESSION_ID, {
            id: "message-terminal",
            sessionId: SESSION_ID,
            role: "assistant",
            content: "cancelled before deciding",
            timestamp: "2026-11-02T00:00:00Z",
            runId: RUN_ID,
            runStatus: "cancelled",
            terminalOutcome: "cancelled",
        });
        useAgentStore().addApprovalRequest(approval);
        await nextTick();
        await flushPromises();

        const modal = wrapper.findComponent(ApprovalModal);
        expect(modal.props("show")).toBe(true);
        modal.vm.$emit("dismiss");
        await nextTick();

        // Dismissal still closes the modal (it never means reject) …
        expect(modal.props("show")).toBe(false);
        // … but there is no way back in: the Run is over, the decision is moot.
        expect(wrapper.find('[data-testid="pending-approval-reopen-pill"]').exists()).toBe(false);
    });

    it("keeps the reopen pill while the approval's run is still live", async () => {
        const wrapper = mountPanel();
        await flushPromises();

        useChatStore().addMessage(SESSION_ID, {
            id: "message-live",
            sessionId: SESSION_ID,
            role: "assistant",
            content: "waiting for a decision",
            timestamp: "2026-11-02T00:00:00Z",
            runId: RUN_ID,
            runStatus: "awaiting_approval",
        });
        useAgentStore().addApprovalRequest(approval);
        await nextTick();
        await flushPromises();

        wrapper.findComponent(ApprovalModal).vm.$emit("dismiss");
        await nextTick();

        // Unknown/live is never treated as terminal — the shortcut must stay.
        expect(wrapper.find('[data-testid="pending-approval-reopen-pill"]').exists()).toBe(true);
    });

    it("moves focus to the reopen pill when the approval card is dismissed", async () => {
        const wrapper = mountPanel(document.body);
        try {
            await flushPromises();

            useChatStore().addMessage(SESSION_ID, {
                id: "message-focus",
                sessionId: SESSION_ID,
                role: "assistant",
                content: "waiting for a decision",
                timestamp: "2026-11-02T00:00:00Z",
                runId: RUN_ID,
                runStatus: "awaiting_approval",
            });
            useAgentStore().addApprovalRequest(approval);
            await nextTick();
            await flushPromises();

            wrapper.findComponent(ApprovalModal).vm.$emit("dismiss");
            // 焦点在 `nextTick` 里落到 pill：多等一次 tick，模拟浏览器渲染完成。
            await nextTick();
            await nextTick();

            const pill = wrapper.get('[data-testid="pending-approval-reopen-pill"]');
            // 关掉的是"可恢复的"卡 ⇒ 焦点必须回到恢复入口；掉到 body 等于键盘用户丢失落点。
            expect(document.activeElement).toBe(pill.element);
        } finally {
            wrapper.unmount();
        }
    });

    it("drops the local dismiss record once the pending approval disappears", async () => {
        const wrapper = mountPanel(),
            store = useAgentStore();
        store.addApprovalRequest(approval);
        await nextTick();
        await flushPromises();

        const modal = wrapper.findComponent(ApprovalModal);
        modal.vm.$emit("dismiss");
        await nextTick();
        expect(modal.props("show")).toBe(false);
        expect(wrapper.find('[data-testid="pending-approval-reopen-pill"]').exists()).toBe(true);

        store.agentState.pendingApprovals.splice(0);
        await nextTick();
        expect(wrapper.find('[data-testid="pending-approval-reopen-pill"]').exists()).toBe(false);

        store.addApprovalRequest(approval);
        await nextTick();
        expect(modal.props("show")).toBe(true);
        expect(wrapper.find('[data-testid="pending-approval-reopen-pill"]').exists()).toBe(false);
    });

    it("ships reopen pill i18n keys in zh-Hans and en without placeholders", () => {
        const keys = ["pendingApprovalReopenLabel", "pendingApprovalReopenAction"];
        for (const locale of ["zh-Hans", "en"] as const) {
            const messages = i18n.global.getLocaleMessage(locale) as {
                chat: Record<string, string>;
            };
            for (const key of keys) {
                expect(messages.chat[key], `${locale}.${key}`).toBeTruthy();
                expect(messages.chat[key], `${locale}.${key}`).not.toMatch(/\{[^}]*\}/);
            }
        }
    });
});
