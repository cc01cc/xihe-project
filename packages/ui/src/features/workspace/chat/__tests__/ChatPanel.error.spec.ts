import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { nextTick } from "vue";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { useSessionStore } from "../../../../stores/session";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { useConfigStore } from "../../../../stores/config";
import ChatPanel from "../components/ChatPanel.vue";
import { i18n } from "../../../../i18n";
import { api, type ApiFollowUpQueueSnapshot } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import { messagePage } from "../../../../test-utils/messagePage";
import { useChatStore } from "../stores/chat.ts";
import type { Message } from "../../../../types";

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

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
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

describe("· 失败发送指名连接与模型", () => {
    const FAILED_MESSAGE_ID = "99999999-9999-4999-8999-999999999999";
    const TARGET = '[data-testid="chat-failed-send-context"]';

    async function expandDiagnostics(wrapper: ReturnType<typeof mountPanel>) {
        await wrapper.get('[data-testid="chat-failed-send-detail-toggle"]').trigger("click");
        await nextTick();
        return wrapper;
    }

    async function mountWithFailedSend(extra: Record<string, unknown> = {}) {
        const wrapper = mountPanel();
        await flushPromises();
        useChatStore().addMessage(SESSION_ID, {
            id: FAILED_MESSAGE_ID,
            sessionId: SESSION_ID,
            role: "user",
            content: "hello",
            timestamp: "2026-11-24T23:00:00Z",
            runStatus: "failed",
            errorCode: "LLM_NOT_CONFIGURED",
            ...extra,
        } as Message);
        await flushPromises();
        return wrapper;
    }

    it("失败消息自带连接与模型时，错误条点名二者（不被会话行覆盖）", async () => {
        const wrapper = await mountWithFailedSend({
            providerConnectionId: "conn-abcdef123456",
            modelName: "deepseek-chat",
        });

        const line = (await expandDiagnostics(wrapper)).get(TARGET).text();
        expect(line).toContain("123456");
        expect(line).toContain("deepseek-chat");
        // 会话行夹具是 conn-1 / deepseek-flash；消息侧字段优先，不得展示会话行的值。
        expect(line).not.toContain("conn-1");
        expect(line).not.toContain("deepseek-flash");
        wrapper.unmount();
    });

    it("失败消息缺连接字段时回落到会话行，仍点名连接与模型", async () => {
        const wrapper = await mountWithFailedSend();

        const line = (await expandDiagnostics(wrapper)).get(TARGET).text();
        expect(line).toContain("conn-1");
        expect(line).toContain("deepseek-flash");
        wrapper.unmount();
    });

    it("失败消息点名本轮目标 Agent，而不只显示连接与模型", async () => {
        const wrapper = await mountWithFailedSend({
            delivery: { to: ["p-other"] },
        });

        expect(wrapper.get('[data-testid="chat-failed-send-agent"]').text()).toBe(
            i18n.global.t("chat.delivery.failureTarget", { name: "Agent Other" }),
        );
        wrapper.unmount();
    });

    it("连接与模型都取不到时整行不渲染（不写「未知」）", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        const row = useSessionStore().sessions.find((item) => item.id === SESSION_ID)!;
        row.providerConnectionId = undefined;
        row.modelName = undefined;
        useChatStore().addMessage(SESSION_ID, {
            id: FAILED_MESSAGE_ID,
            sessionId: SESSION_ID,
            role: "user",
            content: "hello",
            timestamp: "2026-11-24T23:00:00Z",
            runStatus: "failed",
            errorCode: "LLM_NOT_CONFIGURED",
        } as Message);
        await nextTick();
        await flushPromises();

        expect(wrapper.find('[data-testid="chat-failed-send"]').exists()).toBe(true);
        await expandDiagnostics(wrapper);
        expect(wrapper.find(TARGET).exists()).toBe(false);
        wrapper.unmount();
    });

    it.each(["succeeded", "streaming"] as const)(
        "较新用户回合为 %s 时隐藏旧失败提示但保留原消息",
        async (runStatus) => {
            const wrapper = await mountWithFailedSend();
            expect(wrapper.find('[data-testid="chat-failed-send-action-repair"]').exists()).toBe(
                true,
            );
            useChatStore().addMessage(SESSION_ID, {
                id: "new-user",
                sessionId: SESSION_ID,
                role: "user",
                content: "new question",
                timestamp: "2026-11-24T23:01:00Z",
                runStatus,
            });
            await nextTick();
            expect(wrapper.find('[data-testid="chat-failed-send"]').exists()).toBe(false);
            expect(
                useChatStore()
                    .getMessages(SESSION_ID)
                    .find((m) => m.id === FAILED_MESSAGE_ID),
            ).toMatchObject({ runStatus: "failed", errorCode: "LLM_NOT_CONFIGURED" });
            wrapper.unmount();
        },
    );

    it("刷新后按持久化消息顺序隐藏旧失败提示", async () => {
        vi.mocked(api.getMessages).mockResolvedValue(
            messagePage([
                {
                    id: FAILED_MESSAGE_ID,
                    sessionId: SESSION_ID,
                    role: "user",
                    content: "old",
                    createdAt: "2026-11-24T23:00:00Z",
                    runStatus: "failed",
                    errorCode: "LLM_NOT_CONFIGURED",
                },
                {
                    id: "new-user",
                    sessionId: SESSION_ID,
                    role: "user",
                    content: "new",
                    createdAt: "2026-11-24T23:01:00Z",
                    runStatus: "succeeded",
                },
            ]) as never,
        );
        const wrapper = mountPanel();
        await flushPromises();
        expect(api.getMessages).toHaveBeenCalled();
        expect(useChatStore().getMessages(SESSION_ID)).toHaveLength(2);
        expect(wrapper.find('[data-testid="chat-failed-send"]').exists()).toBe(false);
        wrapper.unmount();
    });
});
