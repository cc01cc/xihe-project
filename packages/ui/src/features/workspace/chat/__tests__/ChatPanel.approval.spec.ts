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
import { i18n } from "../../../../i18n";
import { api, ApiError, type ApiFollowUpQueueSnapshot } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import { messagePage } from "../../../../test-utils/messagePage";
import { toast } from "vue-sonner";
import { useAgentStore } from "../../../../stores/agent";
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
const STALE_REQUEST_ID = "22222222-2222-4222-8222-222222222222",
    RUN_ID = "33333333-3333-4333-8333-333333333333";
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

describe("ChatPanel approval decision correlation", () => {
    it("ignores a decision whose requestId is not the actionable pending request", async () => {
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
        expect(modal.exists()).toBe(true);
        modal.vm.$emit("approve", { decision: "once", requestId: STALE_REQUEST_ID });
        await flushPromises();

        // A stale continuation can never approve a different (or no longer actionable) request.
        expect(decideChatApproval).not.toHaveBeenCalled();
        // The dropped event must not leave the panel busy: the real request still decides.
        await wrapper.find('[data-testid="approval-approve"]').trigger("click");
        await flushPromises();
        expect(decideChatApproval).toHaveBeenCalledTimes(1);
        expect(decideChatApproval).toHaveBeenCalledWith(REQUEST_ID, { decision: "once" });
    });

    it("marks a queued decision with its CP-reported position and jumps to the run", async () => {
        // 决定已作出但会话执行数到 cap ⇒ CP 返回 status=queued，位置来自
        // GET /chat/sessions/{id}/dispatch-queue（position 0 = 前面没有别人）。
        vi.mocked(api.decideChatApproval).mockResolvedValue({
            status: "queued",
            requestId: REQUEST_ID,
            approved: true,
            decision: "once",
            propagated: 0,
        });
        vi.mocked(api.getSessionDispatchQueue).mockResolvedValue({
            sessionId: SESSION_ID,
            queue: [{ runId: RUN_ID, position: 1 }],
        });
        const wrapper = mountPanel();
        useAgentStore().addApprovalRequest(approval);
        await nextTick();
        await flushPromises();

        await wrapper.find('[data-testid="approval-approve"]').trigger("click");
        await flushPromises();

        const notice = wrapper.find('[data-testid="dispatch-queue-notice"]');
        expect(notice.exists()).toBe(true);
        // 位置是事实：文案里的数字就是 CP 给的 position，不是本地推算的顺序。
        expect(notice.text()).toContain("1");

        // 跳转目标：消息列表的 run 头（data-run-id）。方位由实现负责，这里只钉"点了会跳"。
        const target = document.createElement("div");
        target.setAttribute("data-run-id", RUN_ID);
        target.scrollIntoView = vi.fn<(arg?: boolean | ScrollIntoViewOptions) => void>();
        document.body.append(target);

        await wrapper.find(`[data-testid="dispatch-queue-jump-${RUN_ID}"]`).trigger("click");

        expect(target.scrollIntoView).toHaveBeenCalled();
        target.remove();
    });

    it("shows the serial queue progress (1/N) and only the first approval", async () => {
        const wrapper = mountPanel();
        useAgentStore().addApprovalRequest(approval);
        useAgentStore().addApprovalRequest({
            ...approval,
            requestId: "req-second",
            runId: "run-second",
        });
        await nextTick();
        await flushPromises();

        const modal = wrapper.findComponent(ApprovalModal);
        expect(modal.exists()).toBe(true);
        // 只弹队首；第二张留在队列里等第一张决定后再弹（串行，不批量）。
        expect(modal.props("approval")?.requestId).toBe(REQUEST_ID);
        expect(modal.props("queueTotal")).toBe(2);
        expect(wrapper.findAll('[data-testid="approval-tool"]')).toHaveLength(1);
    });

    it("strips the requestId envelope before calling the decision API", async () => {
        const decideChatApproval = vi.mocked(api.decideChatApproval);
        decideChatApproval.mockResolvedValue({
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
            decision: "session",
        });
        const wrapper = mountPanel();
        useAgentStore().addApprovalRequest(approval);
        await nextTick();
        await flushPromises();

        await wrapper.find('[data-testid="approval-allow-session"]').trigger("click");
        await flushPromises();

        expect(decideChatApproval).toHaveBeenCalledTimes(1);
        expect(decideChatApproval).toHaveBeenCalledWith(REQUEST_ID, { decision: "session" });
    });
});

describe("ChatPanel approval terminal states", () => {
    function apiProblem(code: string, status: number): ApiError {
        return new ApiError({
            type: "about:blank",
            title: "problem",
            status,
            code,
            detail: code,
            requestId: "00000000-0000-4000-8000-0000000000ff",
        } as never);
    }

    async function mountWithPendingApproval() {
        const wrapper = mountPanel();
        useAgentStore().addApprovalRequest(approval);
        await nextTick();
        await flushPromises();
        expect(wrapper.findComponent(ApprovalModal).exists()).toBe(true);
        return wrapper;
    }

    it("closes the modal after an accepted approve decision", async () => {
        vi.mocked(api.decideChatApproval).mockResolvedValue({
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
            decision: "once",
        });
        const wrapper = await mountWithPendingApproval();

        await wrapper.find('[data-testid="approval-approve"]').trigger("click");
        await flushPromises();
        await nextTick();

        expect(wrapper.findComponent(ApprovalModal).props("show")).toBe(false);
    });

    it("closes the modal after an accepted reject decision", async () => {
        vi.mocked(api.decideChatApproval).mockResolvedValue({
            status: "accepted",
            requestId: REQUEST_ID,
            approved: false,
            decision: "once",
        });
        const wrapper = await mountWithPendingApproval();

        await wrapper.find('[data-testid="approval-reject"]').trigger("click");
        await flushPromises();
        await nextTick();

        expect(wrapper.findComponent(ApprovalModal).props("show")).toBe(false);
    });

    it("retires an EXPIRED approval, closes the modal and explains it non-modally", async () => {
        // `expired` is terminal — the modal must not keep asking for a decision that
        // can no longer be taken; the reason is surfaced through the existing toast channel.
        vi.mocked(api.decideChatApproval).mockRejectedValue(apiProblem("APPROVAL_EXPIRED", 410));
        const wrapper = await mountWithPendingApproval();

        await wrapper.find('[data-testid="approval-approve"]').trigger("click");
        await flushPromises();
        await nextTick();
        await nextTick();

        expect(wrapper.findComponent(ApprovalModal).props("show")).toBe(false);
        expect(toast.error).toHaveBeenCalledWith(
            expect.stringContaining("过期"),
            expect.objectContaining({
                action: expect.objectContaining({
                    label: expect.stringContaining("重新发起"),
                    onClick: expect.any(Function),
                }),
            }),
        );
    });
});
