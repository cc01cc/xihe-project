import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { nextTick } from "vue";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { useSessionStore } from "../../../../stores/session";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { useConfigStore } from "../../../../stores/config";
import ChatPanel from "../components/ChatPanel.vue";
import InputArea from "../components/InputArea.vue";
import { i18n } from "../../../../i18n";
import { api, ApiError, type ApiFollowUpQueueSnapshot } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import { messagePage } from "../../../../test-utils/messagePage";
import { toast } from "vue-sonner";
import { useChatStore } from "../stores/chat.ts";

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

describe("错误面本地化（ ，替代 的 detail 直显）", () => {
    it("413 PAGINATION_REQUIRED：本地化文案 + 错误码，英文 detail 不原样出现", async () => {
        vi.mocked(toast.error).mockClear();
        vi.mocked(api.getMessages).mockRejectedValueOnce(
            new ApiError({
                status: 413,
                code: "PAGINATION_REQUIRED",
                requestId: "req-288",
                detail: "会话 20001 条超过单次读取上限 20000；请改用分页读取或导出",
            }),
        );
        mountPanel();
        await flushPromises();
        await nextTick();
        const calls = vi.mocked(toast.error).mock.calls.map(([message]) => String(message));
        expect(calls.some((message) => message.includes("（PAGINATION_REQUIRED）"))).toBe(true);
        expect(calls.some((message) => message.includes("加载消息失败"))).toBe(true);
        expect(calls.join("\n")).not.toContain("20001");
    });

    it("无 detail 时仍给中文主文案与错误码，不走英文兜底", async () => {
        vi.mocked(toast.error).mockClear();
        vi.mocked(api.getMessages).mockRejectedValueOnce(
            new ApiError({
                status: 413,
                code: "PAGINATION_REQUIRED",
                requestId: "req-288b",
            }),
        );
        mountPanel();
        await flushPromises();
        await nextTick();
        const calls = vi.mocked(toast.error).mock.calls.map(([message]) => String(message));
        expect(calls.some((message) => message.includes("加载消息失败"))).toBe(true);
        expect(calls.some((message) => message.includes("（PAGINATION_REQUIRED）"))).toBe(true);
        expect(calls.join("\n")).not.toContain("Failed to load messages");
    });

    it("英文 detail 不得成为用户文案（只认本地化文案 + 错误码）", async () => {
        vi.mocked(toast.error).mockClear();
        const englishDetail =
            "Session 20001 exceeds the single-read limit; paginate or export instead";
        vi.mocked(api.getMessages).mockRejectedValueOnce(
            new ApiError({
                status: 413,
                code: "PAGINATION_REQUIRED",
                requestId: "req-846",
                detail: englishDetail,
            }),
        );
        mountPanel();
        await flushPromises();
        await nextTick();
        const calls = vi.mocked(toast.error).mock.calls.map(([message]) => String(message));
        // 本地化文案来自 i18n（不写死中文），错误码以稳定形式附在尾部。
        expect(
            calls.some((message) => message.includes(i18n.global.t("chat.loadMessagesFailed"))),
        ).toBe(true);
        expect(calls.some((message) => message.includes("（PAGINATION_REQUIRED）"))).toBe(true);
        // 英文原文只允许进技术详情/日志，不得出现在 toast。
        expect(calls.join("\n")).not.toContain("single-read limit");
    });
});

describe("独立会话预剥离（2a：函数边界，非 wire）", () => {
    const WORKSPACE_LESS_SID = SESSION_ID;

    function workspaceLessRouter() {
        const router = createRouter({
            history: createMemoryHistory(),
            routes: [{ path: "/chat/:sessionId", component: { template: "<div />" } }],
        });
        return router;
    }

    /** 独立会话（`/chat/:sessionId`，无 workspaceId 段）+ 已绑会话 ⇒ 绑定守卫零开销放行。 */
    async function mountWorkspaceLess() {
        const sendMessage = vi.fn<(...args: unknown[]) => Promise<{ runId: string }>>(async () => ({
            runId: RUN_ID,
        }));
        useSessionStore().applySessionRecord({
            id: WORKSPACE_LESS_SID,
            title: "独立会话",
            workspaceId: null,
            agentPrincipalId: "00000000-0000-4000-8000-0000000000a1",
            modelProvider: "deepseek",
            modelName: "deepseek-flash",
            providerConnectionId: "conn-1",
            connectionRevision: 2,
            createdAt: "2026-11-04T10:00:00Z",
            updatedAt: "2026-11-04T10:00:00Z",
        } as never);
        const router = workspaceLessRouter();
        await router.push("/chat/" + WORKSPACE_LESS_SID);
        await router.isReady();
        const wrapper = mount(ChatPanel, {
            props: { sessionId: WORKSPACE_LESS_SID },
            global: {
                plugins: [i18n, router],
                stubs: {
                    // 只桩「发送出口」：SSEStream 被替换成带 sendMessage 的替身 ⇒ 我们断言的是**实参**。
                    SSEStream: { template: "<span />", methods: { sendMessage } },
                    // InputArea 真身的 clearDraft 会在发送后被调用；桩掉后必须也提供，否则
                    // 抛 unhandled rejection（`inputComponent.value?.clearDraft is not a function`）。
                    InputArea: { template: "<span />", methods: { clearDraft: () => undefined } },
                    MessageList: true,
                    SessionPolicyControls: true,
                    SessionContextTemplate: true,
                    ContextSourcesU1: true,
                },
            },
        });
        await flushPromises();
        return { wrapper, sendMessage };
    }

    /**
     * 从 composer 侧触发一次发送（InputArea 的真身已被桩掉，这里发它本该发的事件）。
     *
     * ⚠️ `ChatPanel.onInputSend` 是**位置参数**（`:1060-1068`：content, attachments, asParticipantId, cc,
     * toParticipantIds），不是对象 —— 传对象会让五个值全落到 `content` 上，断言会红在
     * "字段 undefined" 而误判成产品缺陷（本卡实测踩过：见 commit body 的 2a 段）。
     */
    async function emitSend(
        wrapper: Awaited<ReturnType<typeof mountWorkspaceLess>>["wrapper"],
        payload: {
            attachments?: unknown[];
            asParticipantId?: string;
            cc?: string[];
            toParticipantIds?: string[];
        },
    ) {
        wrapper
            .findComponent(InputArea)
            .vm.$emit(
                "send",
                "task-49 2a",
                payload.attachments,
                payload.asParticipantId,
                payload.cc,
                payload.toParticipantIds,
            );
        await flushPromises();
    }

    it("正例：to / cc / as 三样都必须原样交给发送出口", async () => {
        const { wrapper, sendMessage } = await mountWorkspaceLess();
        await emitSend(wrapper, {
            asParticipantId: "p-self",
            cc: ["p-human"],
            toParticipantIds: ["p-other"],
        });

        expect(sendMessage).toHaveBeenCalledTimes(1);
        const [, options] = sendMessage.mock.calls[0] as [string, Record<string, unknown>];
        // 断言的是**有值**（不是"存在这个字段"）：空数组/undefined 都算失败 ——
        // 这正是 修的缺陷形态（字段被剥成 undefined，用户面前零效果）。
        expect(options.asParticipantId, "代发身份被预剥离吃掉了").toBe("p-self");
        expect(options.cc, "抄送被预剥离吃掉了").toEqual(["p-human"]);
        expect(options.toParticipantIds, "发送目标被预剥离吃掉了").toEqual(["p-other"]);
        expect(vi.mocked(toast.warning), "没有附件时不该弹「已丢弃」").not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("负例：附件仍必须被剥掉，并且**说出来**（有附件才响 warning）", async () => {
        const { wrapper, sendMessage } = await mountWorkspaceLess();
        await emitSend(wrapper, {
            attachments: [{ fileId: "file-1", name: "a.txt", size: 1, mimeType: "text/plain" }],
        });

        expect(sendMessage).toHaveBeenCalledTimes(1);
        const [, options] = sendMessage.mock.calls[0] as [string, Record<string, unknown>];
        expect(options.attachments, "独立会话附件仍 400（D-1436 裁定 3）⇒ 必须剥").toBeUndefined();
        expect(vi.mocked(toast.warning), "剥了东西就必须说出来").toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });
});

describe("首条消息后重读会话标题（零刷新）", () => {
    const DERIVED = "解释一下这个概念";

    function sessionRecord(title: string) {
        return {
            id: SESSION_ID,
            title,
            workspaceId: "workspace-1",
            agentPrincipalId: "00000000-0000-4000-8000-0000000000a1",
            modelProvider: "deepseek",
            modelName: "deepseek-flash",
            providerConnectionId: "conn-1",
            connectionRevision: 2,
            createdAt: "2026-11-04T10:00:00Z",
            updatedAt: "2026-11-04T10:00:00Z",
        };
    }

    /** 默认标题 + 已绑定的**空会话**（= 用户刚点「新建对话」落进侧栏的那个状态）。 */
    async function mountUnnamedPanel() {
        const sendMessage = vi.fn<
            (...args: unknown[]) => Promise<{ runId: string; messageId: string; status: string }>
        >(async () => ({
            runId: RUN_ID,
            messageId: "55555555-5555-4555-8555-555555555555",
            status: "thinking",
        }));
        useSessionStore().applySessionRecord(
            sessionRecord(i18n.global.t("workspace.sessionDefaultTitle")) as never,
        );
        // 重读回来的是派生标题（CP 的 durable 事实）⇒ 钉这一次读确实把新名带回投影。
        vi.mocked(api.getSession).mockResolvedValue(sessionRecord(DERIVED));
        const router = createRouter({
            history: createMemoryHistory(),
            routes: [{ path: "/:pathMatch(.*)*", component: { template: "<div />" } }],
        });
        const wrapper = mount(ChatPanel, {
            props: { sessionId: SESSION_ID },
            global: {
                plugins: [i18n, router],
                stubs: {
                    // 桩"发送出口"：sendMessage 成功返回 ⇒ 走完整 submitMessage 路径。
                    SSEStream: { template: "<span />", methods: { sendMessage } },
                    InputArea: { template: "<span />", methods: { clearDraft: () => undefined } },
                    MessageList: true,
                    SessionPolicyControls: true,
                    SessionContextTemplate: true,
                    ContextSourcesU1: true,
                },
            },
        });
        await flushPromises();
        // 只统计发送之后的重读；挂载期若有人替我们读了一次，也应该被算进"每条都读"的账。
        vi.mocked(api.getSession).mockClear();
        return { wrapper, sendMessage };
    }

    async function emitSend(wrapper: Awaited<ReturnType<typeof mountUnnamedPanel>>["wrapper"]) {
        wrapper.findComponent(InputArea).vm.$emit("send", DERIVED);
        await flushPromises();
    }

    it("首条消息发出后恰好重读一次，新标题进入侧栏读的 live 投影", async () => {
        const { wrapper } = await mountUnnamedPanel();
        await emitSend(wrapper);

        expect(api.getSession).toHaveBeenCalledTimes(1);
        expect(api.getSession).toHaveBeenCalledWith(SESSION_ID);
        expect(
            useSessionStore().sessions.find((item) => item.id === SESSION_ID)?.title,
            "重读回来的派生标题必须落进侧栏渲染的那份投影",
        ).toBe(DERIVED);
        wrapper.unmount();
    });

    it("后续消息不得再重读（每条都读 = 每次对话多拉一遍会话投影）", async () => {
        const { wrapper } = await mountUnnamedPanel();
        await emitSend(wrapper);
        await emitSend(wrapper);
        await emitSend(wrapper);

        expect(api.getSession, "重读只属于首条消息").toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });

    it("已有历史的会话不是首条 ⇒ 零重读", async () => {
        const { wrapper } = await mountUnnamedPanel();
        useChatStore().addMessage(SESSION_ID, {
            id: "88888888-8888-4888-8888-888888888888",
            sessionId: SESSION_ID,
            role: "user",
            content: "earlier",
            timestamp: "2026-11-04T10:00:00Z",
        });
        await emitSend(wrapper);

        expect(api.getSession).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("重读失败：不改投影、不重试，只留痕", async () => {
        const { wrapper } = await mountUnnamedPanel();
        vi.mocked(api.getSession).mockRejectedValueOnce(new Error("network down"));
        await emitSend(wrapper);

        expect(api.getSession).toHaveBeenCalledTimes(1);
        expect(
            useSessionStore().sessions.find((item) => item.id === SESSION_ID)?.title,
            "读失败不得把默认名抹成 undefined，也不得改动会话行",
        ).toBe(i18n.global.t("workspace.sessionDefaultTitle"));

        // 失败后也不重试：重试判据（发送前无消息）在乐观消息入表后已不成立。
        await emitSend(wrapper);
        expect(api.getSession, "重读按会话至多一次").toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });
});
