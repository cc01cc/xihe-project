import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { createPinia, setActivePinia } from "pinia";
import InputArea from "../components/InputArea.vue";
import RecipientField from "../components/RecipientField.vue";
import type { SessionParticipantView } from "../../../../types/participant";
import { useAuthStore } from "../../../../stores/auth";
import { api, apiAuthHeaders, type WorkspaceAgentBinding } from "../../../../composables/api";
import { clearTabWorkspace, writeTabWorkspace } from "../../../../lib/workspaceContext";

/**
 * composer「发送」多选 chips（1..N 个参与者，真人也算）。
 *
 * 候选不按 principalKind 过滤 —— CP 接受人类 TO（真人只收「重要通知」、不作答），
 * 所以「纯真人会话」里这一栏必须出现且能选中真人；只列 AGENT 或提示「只能选智能体」
 * 都是能力缺失。
 *
 * 与「代发」栏分开：代发是**身份**（单选），发送是**响应者集合**（多选，
 * 每个目标各起一个 run）。这里只钉渲染与发送契约（第 5 个 emit 参数 `toParticipantIds`）。
 *
 * 术语两词制「发送 / 抄送」：该栏 label 是「发送」，代发栏是「代发身份」，全仓不出现第三个词。
 */
const storeState = vi.hoisted(() => ({
    sessionId: "session-1" as string | null,
    canSpeakAs: false,
    speakAsCandidates: [] as SessionParticipantView[],
    participants: [] as SessionParticipantView[],
    /** This suite targets TO/CC composition, not the separate no-agent session state. */
    hasAgentRecipient: true,
    ensureLoaded: vi.fn<(id: string | null) => Promise<void>>(),
}));

vi.mock("../../stores/sessionParticipants", () => ({
    useSessionParticipantsStore: () => storeState,
}));

vi.mock("../../../../services/attachmentService", () => ({
    uploadAttachments: vi.fn<() => Promise<{ success: never[]; failed: never[] }>>(),
    validateAttachment: () => ({ valid: true }),
}));

const messages = {
    "zh-CN": {
        chat: {
            placeholder: "输入消息...",
            keyboardHelp: "Enter 发送 · Shift+Enter 换行",
            send: "发送",
            stop: "停止",
            followUpEnqueue: "排队发送",
            followUpEnqueuing: "加入中…",
            followUpPlaceholder: "添加后续任务…",
            followUpComposerNotice: "当前任务之后执行",
            followUpPausedNotice: "追加到暂停队列末尾",
            followUpFullNotice: "队列已满，草稿保留",
            composerMeta: {
                // 模型来源解析中的 chip 文案（组件挂载即读，缺键会被裸键护栏判红）。
                modelSourceResolving: "正在判定模型来源…",
            },
            input: {
                toLabel: "代发身份",
                // 夹具跟产品走（三栏都有栏外说明）。
                toLabelHint: "本条以所选身份的账号发出，对方看到的是它，不是你",
                toTargetsLabel: "发送给",
                toHint: "仅通知所选参与者；不选则消息只保存到会话，不触发智能体回复",
                toEmptyHint: "未指定智能体收件人，本次发送仅保存记录。",
                toEmptyHintDismiss: "知道了",
                ccLabel: "抄送",
                ccAdd: "添加…",
                ccRemove: "移除抄送",
                // 抄送空候选时的常驻说明（缺这条键挂载期就被裸键护栏判红）。
                ccEmptyHint: "暂无可抄送成员：把成员加进这个会话后就能抄送",
                recipientPlaceholder: "添加成员…",
                recipientHint: "输入名字搜索 · ↑↓ 选择 · Enter 确认 · Tab 补全 · Esc 关闭",
                recipientRemove: "移除",
                recipientRoleOwner: "所有者",
                recipientRoleMember: "成员",
                recipientRoleGuard: "内置",
                recipientUnknown: "没有找到这个成员",
                recipientEmpty: "没有匹配的成员",
            },
        },
        workspace: {
            participantUnknownName: "未知用户",
        },
        multimodal: { image: "图片", screenshot: "截图", voice: "语音" },
        common: { cancel: "取消" },
    },
};

const stubs = {
    ImageUpload: { template: "<div />" },
    FileUpload: { template: "<div />" },
    ScreenshotCapture: { template: "<div />" },
    VoiceInput: { template: "<div />" },
    LoaderCircle: { template: "<span />" },
    Image: { template: "<span />" },
    Camera: { template: "<span />" },
    Mic: { template: "<span />" },
    Send: { template: "<span />" },
};

const DEFAULT_TO_ID = "11111111-1111-4111-8111-111111111111";
const HELPER_ID = "33333333-3333-4333-8333-333333333333";
const HUMAN_ID = "44444444-4444-4444-8444-444444444444";
// 调用者本人（登录用户）的 user id —— 名册里那一行的 principalId 就是它。
const SELF_USER_ID = "77777777-7777-4777-8777-777777777777";

function participant(overrides: Partial<SessionParticipantView>): SessionParticipantView {
    return {
        participantId: "p",
        principalKind: "AGENT",
        principalId: "5a2b7c9d-2222-4222-8222-bbbbbbbbbbbb",
        displayName: "Agent",
        role: "MEMBER",
        orderIndex: 20,
        wakePolicy: "MENTION",
        respondPolicy: "WHEN_MENTIONED",
        disabledAt: null,
        readCursor: null,
        selfOwned: true,
        ...overrides,
    };
}

function roster(): SessionParticipantView[] {
    return [
        participant({
            participantId: DEFAULT_TO_ID,
            displayName: "Alpha",
            role: "MEMBER",
            deliveryDefaults: ["to"],
            orderIndex: 10,
        }),
        participant({ participantId: HELPER_ID, displayName: "Helper", orderIndex: 30 }),
    ];
}

/** Same roster with no stored default TO, for the plain-conversation hint contract. */

/** 名册里「我自己的真人行」：HUMAN + principalId === 当前用户 id（types/participant.ts:28）。 */
function selfHumanRow(): SessionParticipantView {
    return participant({
        participantId: "part-self-human",
        principalKind: "HUMAN",
        principalId: SELF_USER_ID,
        displayName: "Me",
        selfOwned: true,
    });
}

/** 读某个 RecipientField 实际收到的候选（props 是唯一真源，不猜 DOM 条数）。 */
function candidatesOf(
    fieldTestid: string,
    wrapper: ReturnType<typeof mountInputArea>,
): SessionParticipantView[] | null {
    const field = wrapper
        .findAllComponents(RecipientField)
        .find((item) => item.props("testid") === fieldTestid);
    return field ? (field.props("candidates") as SessionParticipantView[]) : null;
}

function mountInputArea(attachTo?: HTMLElement) {
    return mount(InputArea, {
        props: { sessionId: "session-1" },
        ...(attachTo ? { attachTo } : {}),
        global: {
            plugins: [
                createI18n({ legacy: false, locale: "zh-CN", fallbackLocale: "zh-CN", messages }),
            ],
            stubs,
        },
    });
}

beforeEach(() => {
    vi.restoreAllMocks();
    setActivePinia(createPinia());
    clearTabWorkspace();
    // 把「当前登录用户」显式钉成 SELF_USER_ID（真 store，不 mock）——
    // 否则 currentUserId 恒空、剔除逻辑永远不触发，新用例就等于没测。
    useAuthStore().user = { id: SELF_USER_ID, email: "me@example.com" };
    storeState.sessionId = "session-1";
    storeState.canSpeakAs = false;
    storeState.speakAsCandidates = [];
    storeState.participants = [];
    storeState.ensureLoaded.mockReset();
    storeState.ensureLoaded.mockResolvedValue(undefined);
});

/**
 * **省略**与**显式空集**是两种意图，不能混。
 * 清空全部 To chip 后若请求体根本没有 toParticipantIds 键，CP 会走默认路由、智能体照常回话，
 * 抑制分支不触发。这里钉住「触碰过 ⇒ 空集也要发」。
 */

/**
 * composer 恒不发 `asParticipantId`：任何 TO 形态下 `emit("send")` 第 3 位都是 undefined。
 *
 * 服务端对 TO 非空时的 `asParticipantId` 有联动校验（必须等于首目标或缺席，否则 400
 * INVALID_REQUEST）；UI 不提供代发入口 ⇒ 该字段恒省略，联动只剩这一条单向判据。
 * 实测：POST body 键集不含 asParticipantId、TO 只有一个目标时返回 202，run 归属该目标。
 */

/** （③）：原节钉「让位后抄送候选按**有效**代发排除」；入口移除后没有代发可排除。 */

/**
 * P0-02：会话里没有 TO/CC/mention 时，消息仍是合法的普通消息；发送前要说明
 * “只落库、暂不启动 Agent 回复”，且提示必须跟随接收人状态实时出现/消失。
 */

/**
 * **删光 TO chip 但保留 CC chip 时，emit 出去的是什么**。
 *
 * <p>TO 三态用例（省略 / 显式 `[]` / 非空）没有 CC 参与；这里要的前提是
 * 「显式空 TO **和** 非空 CC 同一次发送」⇒ 两参必须同时被钉住，
 * 否则「UI 吞了 CC」与「CP 抑制了 CC」无法区分。</p>
 *
 * <p>emit 参数位：`0 text / 1 attachments / 2 asParticipantId / 3 cc / 4 toParticipantIds`。</p>
 */

/**
 * 工作区切换时，composer 不能把旧 auth id 交给 config 当请求路径。
 *
 * 请求头读的是 tab/已提交路由；路径如果还读滞后的 auth，就会在切换窗口里拼出
 * `GET /workspaces/A/agents` + `X-Workspace-Id: B`。这里钉住两条：未收敛零请求；
 * 收敛后路径与头都是 B，且这次配置读取不阻塞发送/换会话。
 */

describe("TO/CC 候选排除「调用者自己的真人行」", () => {
    it("TO 候选不含自己，但别人的真人行与 AGENT 行都还在", async () => {
        storeState.participants = [
            ...roster(),
            selfHumanRow(),
            participant({ participantId: HUMAN_ID, principalKind: "HUMAN", displayName: "Ada" }),
        ];
        const wrapper = mountInputArea();
        await flushPromises();

        const candidates = candidatesOf("to-targets", wrapper);
        expect(candidates, "发送栏必须渲染").not.toBeNull();
        const ids = candidates!.map((item) => item.participantId);
        // ① 自己的真人行不在候选里（CP 对它会返回 400 PARTICIPANT_SELF_TARGET）。
        expect(ids).not.toContain("part-self-human");
        // ② 别人的真人行没被一起剔掉 —— 防「整栏过滤过宽」（的人类 TO 能力还在）。
        expect(ids).toContain(HUMAN_ID);
        // ③ AGENT 行也还在（202 的正常形态：as ∈ TO 合法，不得剔除）。
        expect(ids).toContain(DEFAULT_TO_ID);
        expect(ids).toContain(HELPER_ID);
        wrapper.unmount();
    });

    it("抄送候选同样不含自己（与发送同一口径）", async () => {
        storeState.participants = [
            ...roster(),
            selfHumanRow(),
            participant({ participantId: HUMAN_ID, principalKind: "HUMAN", displayName: "Ada" }),
        ];
        const wrapper = mountInputArea();
        await flushPromises();
        await wrapper.get('[data-testid="cc-expand"]').trigger("click");
        await flushPromises();

        const candidates = candidatesOf("cc", wrapper);
        expect(candidates, "抄送栏必须展开并带候选").not.toBeNull();
        const ids = candidates!.map((item) => item.participantId);
        expect(ids).not.toContain("part-self-human");
        expect(ids).toContain(HUMAN_ID);
        wrapper.unmount();
    });

    /**
     * TO 无候选时**不能整条静默消失**。
     * 会话只有创建者一人 ⇒ 「发送」栏仍可见，禁用态 + 说明普通消息语义，
     * 与抄送栏的空态同形（`cc-expand-empty`）。
     */
    it("TO 无候选：仍渲染禁用态入口并说明不选只保存到会话", async () => {
        storeState.participants = [selfHumanRow()];
        const wrapper = mountInputArea();
        await flushPromises();

        expect(wrapper.find('[data-testid="to-targets-bar"]').exists()).toBe(false);
        const entry = wrapper.find('[data-testid="to-expand-empty"]');
        expect(entry.exists(), "空候选不许把「发送」整条抹掉").toBe(true);
        expect(entry.attributes("aria-disabled")).toBe("true");
        expect(wrapper.get('[data-testid="to-empty-hint"]').text()).toContain("保存到会话");
        // 反证两侧同形：抄送空态也仍在。
        expect(wrapper.find('[data-testid="cc-expand-empty"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("原代发候选与某个 AGENT 目标同行时：TO 候选仍含它，但 as 不再发", async () => {
        // （③）改写。Lead 2026-11-15 的旧判据「以 A 代发 + TO=[A] ⇒ CP 判 202」仍然成立，
        // 但 UI 现在只走 TO 一条轴：候选照旧含 A，第 3 位恒 undefined ⇒ 归属由 TO 里第一个 AGENT 目标决定。
        storeState.canSpeakAs = true;
        storeState.speakAsCandidates = [roster()[0]];
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        expect(candidatesOf("to-targets", wrapper)!.map((item) => item.participantId)).toContain(
            DEFAULT_TO_ID,
        );

        await wrapper.get('[data-testid="to-targets-input"]').setValue("Alpha");
        await wrapper.get('[data-testid="to-targets-input"]').trigger("keydown", { key: " " });
        await flushPromises();
        expect(
            wrapper.findAll('[data-testid="speak-as-chip"]'),
            "代发面不得复活（D-1882③）",
        ).toHaveLength(0);

        await wrapper.get('[data-testid="chat-input"]').setValue("通知 A 并由 A 作答");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();
        const args = wrapper.emitted("send")![0];
        expect(args[2], "UI 恒不带 asParticipantId").toBeUndefined();
        expect(args[4]).toBeUndefined();
        wrapper.unmount();
    });

    it("store 的 speakAsCandidates 仍在（CP 投影未动），但 UI 不再渲染它的候选", async () => {
        // （③）：本卡只移除入口，store 面一律不动 —— speakAsCandidates 仍在原处产出，
        // 只是没有任何控件消费它。**两套候选仍是两个对象**，这条判据的轴从「候选形状」换成「不渲染」。
        storeState.canSpeakAs = true;
        storeState.speakAsCandidates = [selfHumanRow()];
        storeState.participants = [...roster(), selfHumanRow()];
        const wrapper = mountInputArea();
        await flushPromises();

        expect(storeState.speakAsCandidates.map((item) => item.participantId)).toContain(
            "part-self-human",
        );
        expect(
            candidatesOf("speak-as", wrapper),
            "代发面已移除，不该再有任何 speak-as 候选浮层（D-1882③）",
        ).toBeNull();
        wrapper.unmount();
    });
});

describe("InputArea · 显式空 TO 与非空 CC 同发", () => {
    it("删光 TO chip、保留 CC chip ⇒ 第 5 参 [] 且第 4 参非空", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        // 抄送栏默认收起，先展开才有 RecipientField（cc-expand）
        await wrapper.get('[data-testid="cc-expand"]').trigger("click");
        await flushPromises();
        await wrapper.get('[data-testid="cc-input"]').setValue("Helper");
        await wrapper.get('[data-testid="cc-input"]').trigger("keydown", { key: " " });
        await flushPromises();
        expect(wrapper.findAll('[data-testid="cc-chip"]').length, "CC chip 必须先落座").toBe(1);

        // The default TO is preselected; removing every TO chip expresses the explicit clear.
        while (wrapper.findAll('[data-testid="to-targets-chip-remove"]').length > 0) {
            await wrapper.get('[data-testid="to-targets-chip-remove"]').trigger("click");
        }
        await flushPromises();

        await wrapper.get('[data-testid="chat-input"]').setValue("hello");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();

        const emitted = wrapper.emitted("send")![0]!;
        // 索引 4 = toParticipantIds：必须是显式空集（省略会被 CP 读成「没提收件人」）。
        expect(emitted[4], "TO 必须是显式空集").toEqual([]);
        // 索引 3 = cc：必须照发 —— 这是「空 TO + 非空 CC」同时成立的前提。
        expect(Array.isArray(emitted[3]), "CC 必须存在").toBe(true);
        expect(emitted[3]).toEqual([HELPER_ID]);
    });
});

describe("InputArea · workspace identity for model source", () => {
    const WS_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    const WS_B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";

    it("waits for auth/tab convergence, then reads agents with path and header both B", async () => {
        const fetched: Array<{ workspaceId: string; header: string | undefined }> = [];
        const getAgents = vi
            .spyOn(api, "getWorkspaceAgents")
            .mockImplementation(async (workspaceId): Promise<WorkspaceAgentBinding[]> => {
                fetched.push({ workspaceId, header: apiAuthHeaders()["X-Workspace-Id"] });
                return [];
            });
        const auth = useAuthStore();
        storeState.participants = roster();
        auth.workspace = { id: WS_A } as never;
        writeTabWorkspace({ id: WS_B });

        const wrapper = mountInputArea();
        await flushPromises();

        expect(fetched, "auth=A/tab=B is not a settled workspace").toEqual([]);
        expect(getAgents).not.toHaveBeenCalled();

        auth.workspace = { id: WS_B } as never;
        await flushPromises();

        expect(fetched).toEqual([{ workspaceId: WS_B, header: WS_B }]);
        expect(getAgents).toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });

    it("keeps send and session switching responsive while the agents read is pending", async () => {
        const auth = useAuthStore();
        storeState.participants = roster();
        auth.workspace = { id: WS_B } as never;
        writeTabWorkspace({ id: WS_B });

        let resolveAgents!: (value: WorkspaceAgentBinding[]) => void;
        const getAgents = vi.spyOn(api, "getWorkspaceAgents").mockReturnValue(
            new Promise((resolve) => {
                resolveAgents = resolve;
            }),
        );

        const wrapper = mountInputArea();
        await flushPromises();
        expect(getAgents).toHaveBeenCalledWith(WS_B);

        await wrapper.get('[data-testid="chat-input"]').setValue("send while config loading");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();
        expect(wrapper.emitted("send")).toHaveLength(1);

        await wrapper.setProps({ sessionId: "session-2" });
        await flushPromises();
        expect(storeState.ensureLoaded).toHaveBeenCalledWith("session-2");

        resolveAgents([]);
        await flushPromises();
        wrapper.unmount();
    });
});
