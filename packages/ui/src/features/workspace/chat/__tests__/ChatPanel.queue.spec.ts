import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { useSessionStore } from "../../../../stores/session";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { useConfigStore } from "../../../../stores/config";
import ChatPanel from "../components/ChatPanel.vue";
import SessionDerivedStatePanel from "../components/SessionDerivedStatePanel.vue";
import SSEStream from "../components/SSEStream.vue";
import MessageList from "../components/MessageList.vue";
import InputArea from "../components/InputArea.vue";
import { i18n } from "../../../../i18n";
import { api, type ApiFollowUpQueueSnapshot } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import { messagePage } from "../../../../test-utils/messagePage";
import { toast } from "vue-sonner";
import { useAgentStore } from "../../../../stores/agent";
import { useChatStore } from "../stores/chat.ts";
import type { ApprovalRequest, SessionDerivedStateResponse } from "../../../../types";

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

function queuedFollowUpSnapshot(content: string): ApiFollowUpQueueSnapshot {
    return followUpSnapshot({
        queueState: "queued",
        outstandingCount: 1,
        items: [
            {
                queueItemId: "77777777-7777-4777-8777-777777777777",
                queueSequence: 1,
                status: "queued",
                content,
                attachments: [],
                branchId: ROOT_BRANCH_ID,
                anchorRunId: RUN_ID,
                pauseReason: null,
                childRunId: null,
                childMessageId: null,
                createdAt: "2026-10-06T00:00:00Z",
                updatedAt: "2026-10-06T00:00:00Z",
            },
        ],
    });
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

describe("ChatPanel derived child state", () => {
    const derivedState: SessionDerivedStateResponse = {
        sessionId: SESSION_ID,
        activeChildren: [
            {
                childSessionId: "44444444-4444-4444-8444-444444444444",
                runId: "55555555-5555-4555-8555-555555555555",
                name: "Research child",
                status: "running",
            },
        ],
        terminalNotices: [],
    };

    it("loads the API projection for the current Session and renders it separately from messages", async () => {
        vi.mocked(api.getSessionDerivedState).mockResolvedValue(derivedState);
        const wrapper = mountPanel();
        await flushPromises();

        expect(api.getSessionDerivedState).toHaveBeenCalledWith(SESSION_ID);
        const panel = wrapper.findComponent(SessionDerivedStatePanel);
        expect(panel.exists()).toBe(true);
        expect(panel.props("activeChildren")).toEqual(derivedState.activeChildren);
        expect(panel.props("terminalNotices")).toEqual([]);
    });

    it("treats the SSE event as a refresh hint and associates tool waiting by durable childRunId", async () => {
        const response = vi.mocked(api.getSessionDerivedState);
        response.mockResolvedValue(derivedState);
        const wrapper = mountPanel();
        await flushPromises();

        const chatStore = useChatStore();
        chatStore.addMessage(SESSION_ID, {
            id: "parent-user-message",
            sessionId: SESSION_ID,
            role: "user",
            content: "run spawn_agent",
            timestamp: "2026-09-27T00:00:00Z",
            runId: RUN_ID,
        });
        chatStore.addMessage(SESSION_ID, {
            id: "message-tool-call",
            sessionId: SESSION_ID,
            role: "assistant",
            content: "",
            timestamp: "2026-09-27T00:00:00Z",
            toolCalls: [
                {
                    id: "spawn-tool-call",
                    runId: "agent-tool-run",
                    name: "spawn_agent",
                    arguments: "{}",
                    status: "completed",
                },
            ],
        });
        // the waiting link lives on the child ChatRun row, so
        // the panel reads the child Session's run page instead of paging
        // Operations and fetching every trace.
        vi.mocked(api.listSessionRuns).mockResolvedValue({
            sessionId: derivedState.activeChildren[0].childSessionId,
            page: 0,
            size: 200,
            runs: [
                {
                    runId: derivedState.activeChildren[0].runId,
                    sessionId: derivedState.activeChildren[0].childSessionId,
                    origin: "spawn",
                    status: "running",
                    terminalOutcome: null,
                    errorCode: null,
                    createdAt: "2026-09-27T00:00:00Z",
                    terminalAt: null,
                    waitingOnRunId: RUN_ID,
                    waitingToolCallId: "spawn-tool-call",
                },
            ],
        });

        const stream = wrapper.findComponent(SSEStream);
        stream.vm.$emit("derivedStateRefresh");
        await flushPromises();

        expect(response).toHaveBeenCalledTimes(2);
        expect(api.listSessionRuns).toHaveBeenCalledWith(
            derivedState.activeChildren[0].childSessionId,
            { page: 0, size: 200 },
        );
        const rendered = wrapper.findComponent(MessageList).props("messages") as Array<{
            id: string;
            toolCalls?: Array<{
                waitingOn?: { childRunId: string; name: string | null; status: string } | null;
            }>;
        }>;
        expect(
            rendered.find((message) => message.id === "message-tool-call")?.toolCalls?.[0]
                ?.waitingOn,
        ).toEqual({
            childRunId: derivedState.activeChildren[0].runId,
            name: "Research child",
            status: "running",
        });
    });
});

describe("ChatPanel Follow-up queue", () => {
    it("reloads the owner Message when a child approval reveals admission", async () => {
        const content = "run the next check",
            childRunId = "88888888-8888-4888-8888-888888888888";
        const childMessageId = "99999999-9999-4999-8999-999999999999";
        const queued = queuedFollowUpSnapshot(content).items[0]!;
        const admitted = followUpSnapshot({
            queueState: "queued",
            outstandingCount: 1,
            items: [
                {
                    ...queued,
                    status: "admitted",
                    content: null,
                    childRunId,
                    childMessageId,
                },
            ],
        });
        vi.mocked(api.getFollowUpQueue)
            .mockResolvedValueOnce(followUpSnapshot())
            .mockResolvedValue(admitted);
        let admissionVisible = false;
        vi.mocked(api.getMessages).mockImplementation(async () =>
            messagePage(
                admissionVisible
                    ? [
                          {
                              id: childMessageId,
                              sessionId: SESSION_ID,
                              role: "USER",
                              content,
                              createdAt: "2026-10-08T00:00:00Z",
                              runId: childRunId,
                              runStatus: undefined,
                              terminalOutcome: undefined,
                              errorCode: undefined,
                              error: undefined,
                              retryable: undefined,
                          },
                      ]
                    : [],
            ),
        );

        const wrapper = mountPanel();
        await flushPromises();
        admissionVisible = true;
        useAgentStore().addApprovalRequest({
            ...approval,
            requestId: "abababab-abab-4bab-8bab-abababababab",
            runId: childRunId,
        });
        await flushPromises();

        expect(api.getFollowUpQueue).toHaveBeenCalledTimes(2);
        expect(api.getMessages).toHaveBeenCalledWith(
            SESSION_ID,
            ROOT_BRANCH_ID,
            expect.objectContaining({ limit: expect.any(Number) }),
        );
        expect(
            wrapper.find('[data-testid="follow-up-item-status"]').attributes("data-status"),
        ).toBe("admitted");
        expect(wrapper.find('[data-testid="follow-up-queue-item"]').text()).toContain(content);
    });

    it("enqueues through CP with the selected branch and renders the authoritative snapshot", async () => {
        const snapshot = queuedFollowUpSnapshot("run the next check");
        vi.mocked(api.getFollowUpQueue)
            .mockReset()
            .mockResolvedValueOnce(followUpSnapshot())
            .mockResolvedValue(snapshot);
        vi.mocked(api.enqueueFollowUpDetailed).mockResolvedValue({ snapshot, replayed: false });
        const wrapper = mountPanel();
        await flushPromises();

        wrapper.findComponent(InputArea).vm.$emit("queue", "run the next check", []);
        await flushPromises();

        const [sessionArg, body, idempotencyKey] =
            vi.mocked(api.enqueueFollowUpDetailed).mock.calls.at(-1) ?? [];
        expect(sessionArg).toBe(SESSION_ID);
        expect(body).toMatchObject({
            content: "run the next check",
            branchId: ROOT_BRANCH_ID,
        });
        expect(body).not.toHaveProperty("toolMode");
        expect(idempotencyKey).toEqual(expect.any(String));
        expect(wrapper.find('[data-testid="follow-up-queue"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="follow-up-queue-item"]').text()).toContain(
            "run the next check",
        );
        expect(wrapper.findComponent(InputArea).props("queueMode")).toBe(true);
    });

    it("shows explicit continuation while paused and sends the continue action", async () => {
        const paused = queuedFollowUpSnapshot("resume the remaining steps");
        paused.queueState = "paused";
        paused.pauseReason = "parent_cancelled";
        paused.items[0]!.status = "paused";
        vi.mocked(api.getFollowUpQueue)
            .mockResolvedValueOnce(paused)
            .mockResolvedValue(followUpSnapshot());
        vi.mocked(api.continueFollowUpQueue).mockResolvedValue(followUpSnapshot());

        const wrapper = mountPanel();
        await flushPromises();
        expect(wrapper.find('[data-testid="follow-up-pause-reason"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="follow-up-continue-button"]').exists()).toBe(true);

        await wrapper.find('[data-testid="follow-up-continue-button"]').trigger("click");
        await flushPromises();
        expect(api.continueFollowUpQueue).toHaveBeenCalledWith(SESSION_ID);
    });

    it("reuses the request key for an identical retry after an ambiguous network failure", async () => {
        vi.mocked(api.enqueueFollowUpDetailed)
            .mockRejectedValueOnce(new Error("connection lost"))
            .mockResolvedValue({
                snapshot: queuedFollowUpSnapshot("retry the same queue action"),
                replayed: false,
            });
        const wrapper = mountPanel();
        await flushPromises();
        const input = wrapper.findComponent(InputArea);

        input.vm.$emit("queue", "retry the same queue action", []);
        await flushPromises();
        input.vm.$emit("queue", "retry the same queue action", []);
        await flushPromises();

        const calls = vi.mocked(api.enqueueFollowUpDetailed).mock.calls;
        expect(calls).toHaveLength(2);
        expect(calls[0]?.[2]).toBe(calls[1]?.[2]);
    });

    /**
     * **陈旧键**才是缺陷。
     *
     * <p>「失败后立即重发」是正确重试（上一条用例钉着），不能改；缺陷在于失败留下的幂等键
     * **没有寿命**：用户 abandon 这次失败（改稿 / 切走 / 隔了很久），之后再发**同一内容**时，
     * 判据仍复用旧键 ⇒ CP 按幂等键把它当重放 ⇒ 返回旧 snapshot ⇒ 前端照常提示「已排队」并清稿 ⇒
     * **这一条真实的新消息没有入队**。所以键必须在「重试窗口」之后失效。</p>
     *
     * <p>窗口取值依据：失败分支本身会 refreshFollowUpQueue（首次请求其实已落地时队列会把它显示出来），
     * 所以需要复用键保护的真实重试只发生在**秒级**；超过窗口就按「新动作」处理。</p>
     */
    it("失败后过了保留窗口，再发同内容必须换新键（陈旧键不得把新消息当重放）", async () => {
        const clock = vi.spyOn(Date, "now").mockReturnValue(1_700_000_000_000);
        try {
            vi.mocked(api.enqueueFollowUpDetailed)
                .mockRejectedValueOnce(new Error("connection lost"))
                .mockResolvedValue({
                    snapshot: queuedFollowUpSnapshot("same content"),
                    replayed: false,
                });
            const wrapper = mountPanel();
            await flushPromises();
            const input = wrapper.findComponent(InputArea);

            input.vm.$emit("queue", "same content", []);
            await flushPromises();

            // 用户 abandon 这次失败；很久之后才再次主动发**同一内容**。
            clock.mockReturnValue(1_700_000_000_000 + 31 * 60_000);
            input.vm.$emit("queue", "same content", []);
            await flushPromises();

            const calls = vi.mocked(api.enqueueFollowUpDetailed).mock.calls;
            expect(calls).toHaveLength(2);
            expect(calls[0]?.[2]).not.toBe(calls[1]?.[2]);
        } finally {
            clock.mockRestore();
        }
    });

    /**
     * (c′)：**重放必须被说出来**。
     *
     * <p>CP 用状态码区分「命中既有幂等键（200）」与「新建（202）」（`ChatController:364-365`），
     * 而 UI 原来只看 body ⇒ 重放被当成新入队：报「已排队」并清稿 ⇒ 用户以为这条新消息进了队列。
     * 正确行为 = 提示「此前已提交，未新建」且**不清稿**（这条内容并没有被入队）。</p>
     */
    it("命中 CP 的重放 ⇒ 提示此前已提交且不清稿", async () => {
        vi.mocked(api.enqueueFollowUpDetailed).mockResolvedValue({
            snapshot: queuedFollowUpSnapshot("already there"),
            replayed: true,
        });
        // InputArea 真身在这里被桩掉（mountPanel 用 auto-stub），拿不到暴露的 clearDraft ⇒
        // 用一个记账桩把「有没有清稿」变成可断言的事实。
        const clearDraft = vi.fn<() => void>();
        const wrapper = mount(ChatPanel, {
            props: { sessionId: SESSION_ID },
            global: {
                plugins: [i18n, testRouter()],
                stubs: {
                    SSEStream: true,
                    InputArea: { template: "<span />", methods: { clearDraft } },
                    MessageList: true,
                    SessionPolicyControls: true,
                    SessionContextTemplate: true,
                    ContextSourcesU1: true,
                },
            },
        });
        await flushPromises();
        vi.mocked(toast.success).mockClear();
        vi.mocked(toast.info).mockClear();
        // 挂载期可能已经清过一次稿（chatPanel:1158 的另一条路径）⇒ 只观察这次排队动作。
        clearDraft.mockClear();

        wrapper.findComponent(InputArea).vm.$emit("queue", "already there", []);
        await flushPromises();

        expect(vi.mocked(toast.info)).toHaveBeenCalledWith(
            i18n.global.t("chat.followUpAlreadyQueued"),
        );
        // 精确到「没有报已排队」：同一次交互里别的成功提示不归这条用例管。
        expect(vi.mocked(toast.success)).not.toHaveBeenCalledWith(
            i18n.global.t("chat.followUpQueued"),
        );
        // 没有新建 ⇒ 不能清稿，否则等于替用户丢掉这条内容。
        expect(clearDraft).not.toHaveBeenCalled();
    });

    /**
     * **「改稿 → 改回」也是新动作**。
     *
     * <p>只比内容不够：用户把稿改成 B 再改回 A，内容与旧稿相同，但中途稿变了 ⇒ 代次变了 ⇒
     * 这是新动作。若复用旧键，CP 会把它当重放（首请求其实已落地时），这条新消息就静默消失。</p>
     */
    it("改稿后再改回原样，60 s 内发送也必须换新键", async () => {
        vi.mocked(api.enqueueFollowUpDetailed).mockRejectedValue(new Error("connection lost"));
        const wrapper = mountPanel();
        await flushPromises();
        const input = wrapper.findComponent(InputArea);

        // 同一代次：这是「同一份稿的连续两次尝试」，第二次必须复用（真重试语义）。
        input.vm.$emit("queue", "edited back", [], undefined, undefined, undefined, 0);
        await flushPromises();
        input.vm.$emit("queue", "edited back", [], undefined, undefined, undefined, 0);
        await flushPromises();
        // 改稿再改回：内容相同但代次前进 ⇒ 必须是新键。
        input.vm.$emit("queue", "edited back", [], undefined, undefined, undefined, 2);
        await flushPromises();

        const calls = vi.mocked(api.enqueueFollowUpDetailed).mock.calls;
        expect(calls).toHaveLength(3);
        expect(calls[1]?.[2]).toBe(calls[0]?.[2]);
        expect(calls[2]?.[2]).not.toBe(calls[0]?.[2]);
    });
});
