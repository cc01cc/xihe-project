import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { createPinia, setActivePinia } from "pinia";
import InputArea from "../components/InputArea.vue";
import RecipientField from "../components/RecipientField.vue";
import type { SessionParticipantView } from "../../../../types/participant";
import { useAuthStore } from "../../../../stores/auth";
import { messages as productMessages } from "../../../../i18n";
import { clearTabWorkspace } from "../../../../lib/workspaceContext";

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
            delegation: { button: "委派", reasonUnknown: "暂时无法确认委派能力，请稍后重试" },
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
function rosterWithoutDefault(): SessionParticipantView[] {
    return roster().map((item) =>
        item.participantId === DEFAULT_TO_ID
            ? Object.assign(structuredClone(item), { deliveryDefaults: [] as [] })
            : item,
    );
}

/** 名册里「我自己的真人行」：HUMAN + principalId === 当前用户 id（types/participant.ts:28）。 */

/** 读某个 RecipientField 实际收到的候选（props 是唯一真源，不猜 DOM 条数）。 */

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

describe("InputArea 发送多选", () => {
    it("renders for ANY selectable participant — a humans-only session included", async () => {
        // 改前：纯真人会话里「发送」栏整栏消失（候选被 principalKind === "AGENT" 过滤掉，
        // showToTargets 又要求「≥1 个 AGENT」）⇒ 用户 P-6 要的「发送也能给实人」在 UI 上不可达。
        storeState.participants = [
            participant({ participantId: HUMAN_ID, principalKind: "HUMAN" }),
        ];
        const humansOnly = mountInputArea();
        await flushPromises();
        expect(humansOnly.find('[data-testid="to-targets-bar"]').exists()).toBe(true);
        // 「只能选智能体」那条会骗人的提示已删（i18n 键同批删除）——留着它就与产品行为相反。
        expect(humansOnly.find('[data-testid="to-agents-only-hint"]').exists()).toBe(false);

        storeState.participants = roster();
        const withAgents = mountInputArea();
        await flushPromises();
        expect(withAgents.find('[data-testid="to-targets-bar"]').exists()).toBe(true);
    });

    it("selects a HUMAN target and puts it on the wire", async () => {
        storeState.participants = [
            participant({ participantId: HUMAN_ID, principalKind: "HUMAN", displayName: "Ada" }),
        ];
        const wrapper = mountInputArea();
        await flushPromises();

        await wrapper.get('[data-testid="to-targets-input"]').setValue("Ada");
        await wrapper.get('[data-testid="to-targets-input"]').trigger("keydown", { key: " " });
        await flushPromises();
        expect(
            wrapper
                .findAll('[data-testid="to-targets-chip"]')
                .map((chip) => chip.attributes("data-participant-id")),
        ).toEqual([HUMAN_ID]);

        await wrapper.get('[data-testid="chat-input"]').setValue("给同事的重要通知");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();
        expect(wrapper.emitted("send")![0][4]).toEqual([HUMAN_ID]);
    });

    it("preselects the stored default TO chip but keeps the payload omitted", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        expect(
            wrapper
                .findAll('[data-testid="to-targets-chip"]')
                .map((chip) => chip.attributes("data-participant-id")),
        ).toEqual([DEFAULT_TO_ID]);
        await wrapper.get('[data-testid="chat-input"]').setValue("use the stored default");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();
        expect(wrapper.emitted("send")![0][4]).toBeUndefined();
    });

    it("collects multiple targets and emits them as the 5th send argument", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        await wrapper.get('[data-testid="to-targets-input"]').setValue("Alpha Helper");
        await wrapper.get('[data-testid="to-targets-input"]').trigger("keydown", { key: " " });
        await flushPromises();
        expect(
            wrapper
                .findAll('[data-testid="to-targets-chip"]')
                .map((chip) => chip.attributes("data-participant-id"))
                .sort(),
        ).toEqual([DEFAULT_TO_ID, HELPER_ID].sort());

        await wrapper.get('[data-testid="chat-input"]').setValue("hello both");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();

        const emitted = wrapper.emitted("send");
        expect(emitted).toBeTruthy();
        expect(emitted![0][4]).toEqual([DEFAULT_TO_ID, HELPER_ID]);
    });

    it("removes the last target chip ⇒ emits an EXPLICIT empty set", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        await wrapper.get('[data-testid="to-targets-input"]').setValue("Helper");
        await wrapper.get('[data-testid="to-targets-input"]').trigger("keydown", { key: " " });
        await flushPromises();
        while (wrapper.findAll('[data-testid="to-targets-chip-remove"]').length > 0) {
            await wrapper.get('[data-testid="to-targets-chip-remove"]').trigger("click");
        }
        await flushPromises();

        expect(wrapper.findAll('[data-testid="to-targets-chip"]')).toHaveLength(0);
        await wrapper.get('[data-testid="chat-input"]').setValue("hello");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();
        // 「用户显式清空收件人」不能表达成「没提收件人」，否则 CP 按默认路由 fanOut。
        // CP 只认**显式空数组**才抑制（ChatToTargets.isExplicitEmpty），所以这里必须是 []。
        expect(wrapper.emitted("send")![0][4]).toEqual([]);
    });
});

describe("InputArea · 省略 vs 显式空集", () => {
    it("从未触碰定向栏 ⇒ 第 5 个参数仍是 undefined（保留旧单响应者路径）", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();
        await wrapper.get('[data-testid="chat-input"]').setValue("no recipients touched");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();
        expect(wrapper.emitted("send")![0][4]).toBeUndefined();
    });

    it("排队路径同样带显式空集（不能只有立即发送修了）", async () => {
        storeState.participants = roster();
        const wrapper = mount(InputArea, {
            props: { sessionId: "session-1", queueMode: true },
            global: {
                plugins: [
                    createI18n({
                        legacy: false,
                        locale: "zh-CN",
                        fallbackLocale: "zh-CN",
                        messages,
                    }),
                ],
                stubs,
            },
        });
        await flushPromises();
        await wrapper.get('[data-testid="to-targets-input"]').setValue("Helper");
        await wrapper.get('[data-testid="to-targets-input"]').trigger("keydown", { key: " " });
        await flushPromises();
        while (wrapper.findAll('[data-testid="to-targets-chip-remove"]').length > 0) {
            await wrapper.get('[data-testid="to-targets-chip-remove"]').trigger("click");
        }
        await flushPromises();
        await wrapper.get('[data-testid="chat-input"]').setValue("queued, nobody addressed");
        // 排队态的按钮是 chat-queue-button（InputArea.vue:1503），不是 chat-send-button
        await wrapper.get('[data-testid="chat-queue-button"]').trigger("click");
        await flushPromises();
        expect(wrapper.emitted("queue")![0][4]).toEqual([]);
    });
});

describe("InputArea · 发送让位默认代发", () => {
    function mountWithSpeakAs() {
        storeState.canSpeakAs = true;
        storeState.speakAsCandidates = roster();
        storeState.participants = roster();
        return mountInputArea();
    }

    async function pickTo(wrapper: ReturnType<typeof mountInputArea>, name: string) {
        await wrapper.get('[data-testid="to-targets-input"]').setValue(name);
        await wrapper.get('[data-testid="to-targets-input"]').trigger("keydown", { key: " " });
        await flushPromises();
    }

    async function send(wrapper: ReturnType<typeof mountInputArea>) {
        await wrapper.get('[data-testid="chat-input"]').setValue("hello");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();
        return wrapper.emitted("send")![0];
    }

    it("To 非空 ⇒ 第 5 位是 TO、第 3 位恒 undefined（代发入口已移除）", async () => {
        const wrapper = mountWithSpeakAs();
        await flushPromises();
        expect(
            wrapper.findAll('[data-testid="speak-as-chip"]'),
            "composer 不得再渲染代发面（D-1882③）",
        ).toHaveLength(0);
        await pickTo(wrapper, "Helper");
        const args = await send(wrapper);
        expect(args[4]).toEqual([DEFAULT_TO_ID, HELPER_ID]);
        expect(args[2]).toBeUndefined();
    });

    /**
     * 的栏外说明与 的让位提示描述的都是**已经不存在的控件** ⇒ 两个 testid 必须都不出现。
     * 只钉「新元素不在」而不钉「旧元素也不在」，就会留下幽灵说明：DOM 里有文案、界面上没控件。
     */
    it("composer 不渲染任何代发说明（入口缺席时不留幽灵文案）", async () => {
        const wrapper = mountWithSpeakAs();
        await flushPromises();
        for (const id of ["composer-speak-as-hint", "speak-as-overridden-hint"]) {
            expect(
                wrapper.find('[data-testid="' + id + '"]').exists(),
                id + " 必须随代发入口一起移除（D-1882③）",
            ).toBe(false);
        }
        await pickTo(wrapper, "Helper");
        expect(wrapper.find('[data-testid="speak-as-overridden-hint"]').exists()).toBe(false);
    });

    it("To 首目标 == 原默认代发 ⇒ 仍不带 as（相等分支随入口一起消失）", async () => {
        const wrapper = mountWithSpeakAs();
        await flushPromises();
        while (wrapper.findAll('[data-testid="to-targets-chip-remove"]').length > 0) {
            await wrapper.get('[data-testid="to-targets-chip-remove"]').trigger("click");
        }
        await pickTo(wrapper, "Alpha");
        const args = await send(wrapper);
        expect(args[4]).toEqual([DEFAULT_TO_ID]);
        expect(args[2], "缺席是 CP 允许的形态：归属由 TO 里第一个 AGENT 目标决定").toBeUndefined();
    });

    it("To 为空 ⇒ 第 5 位省略、第 3 位同样省略（旧单响应者路径由 CP 默认）", async () => {
        const wrapper = mountWithSpeakAs();
        await flushPromises();
        const args = await send(wrapper);
        expect(args[4]).toBeUndefined();
        expect(args[2], "入口移除后 UI 不再自动带默认 TO 代发（D-1882③）").toBeUndefined();
    });
});

describe("InputArea · 抄送候选不再排除代发身份", () => {
    it("原默认代发（默认 TO）现在恒在抄送候选里", async () => {
        storeState.canSpeakAs = true;
        storeState.speakAsCandidates = roster();
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();
        // 抄送栏默认收起，先展开才有 RecipientField（cc-expand）
        await wrapper.get('[data-testid="cc-expand"]').trigger("click");
        await flushPromises();
        const ccField = () =>
            wrapper.findAllComponents(RecipientField).find((f) => f.props("testid") === "cc");
        const candidateIds = () => {
            const field = ccField();
            expect(field, "抄送栏必须已展开").toBeTruthy();
            return (field!.props("candidates") as { participantId: string }[]).map(
                (c) => c.participantId,
            );
        };
        // The active TO is excluded from CC candidates and returns to the CC pool once
        // removed from TO. TO and CC stay disjoint per turn.
        expect(candidateIds()).not.toContain(DEFAULT_TO_ID);
        await wrapper.get('[data-testid="to-targets-input"]').setValue("Helper");
        await wrapper.get('[data-testid="to-targets-input"]').trigger("keydown", { key: " " });
        await flushPromises();
        await wrapper
            .get(
                '[data-testid="to-targets-chip"][data-participant-id="' +
                    DEFAULT_TO_ID +
                    '"] [data-testid="to-targets-chip-remove"]',
            )
            .trigger("click");
        await flushPromises();
        const idsAfter = candidateIds();
        expect(idsAfter).toContain(DEFAULT_TO_ID);
        expect(idsAfter).not.toContain(HELPER_ID);
    });
});

describe("InputArea · P0-02 无接收人普通消息提示", () => {
    const HINT = '[data-testid="composer-no-recipient-hint"]';
    const RECEIPT = '[data-testid="composer-no-recipient-receipt"]';

    async function pickTo(wrapper: ReturnType<typeof mountInputArea>, name: string) {
        await wrapper.get('[data-testid="to-targets-input"]').setValue(name);
        await wrapper.get('[data-testid="to-targets-input"]').trigger("keydown", { key: " " });
        await flushPromises();
    }

    it("stays out of the empty resting state, appears with a draft, and never creates a composer receipt", async () => {
        storeState.participants = rosterWithoutDefault();
        const wrapper = mountInputArea(document.body);
        await flushPromises();

        expect(wrapper.find(HINT).exists()).toBe(false);

        await wrapper.get('[data-testid="chat-input"]').setValue("plain message");
        expect(wrapper.get(HINT).text()).toContain("未指定智能体收件人");
        expect(wrapper.get(HINT).text()).toContain("仅保存记录");
        const send = wrapper.get('[data-testid="chat-send-button"]');
        expect(send.attributes("aria-label")).toBe("发送");
        expect(send.attributes("disabled")).toBeUndefined();
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();

        const emitted = wrapper.emitted("send")![0]!;
        expect(emitted[0]).toBe("plain message");
        expect(emitted[3], "UI must not invent a CC recipient").toBeUndefined();
        expect(emitted[4], "UI must keep omitted TO as undefined").toBeUndefined();
        expect(wrapper.find(HINT).exists()).toBe(true);

        (wrapper.vm as unknown as { clearDraft: () => void }).clearDraft();
        await flushPromises();
        expect(wrapper.find(HINT).exists()).toBe(false);
        expect(wrapper.find(RECEIPT).exists()).toBe(false);

        const recipientInput = wrapper.get('[data-testid="to-targets-input"]');
        const focusRecipient = vi.spyOn(recipientInput.element as HTMLInputElement, "focus");
        (
            wrapper.vm as unknown as { recoverForRecipients: (content: string) => void }
        ).recoverForRecipients("plain message");
        await flushPromises();
        expect(
            (wrapper.get('[data-testid="chat-input"]').element as HTMLTextAreaElement).value,
        ).toBe("plain message");
        expect(wrapper.find(RECEIPT).exists()).toBe(false);
        expect(wrapper.find(HINT).exists()).toBe(true);
        expect(focusRecipient).toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });

    it("keeps the Enter send path equivalent to the button", async () => {
        storeState.participants = rosterWithoutDefault();
        const wrapper = mountInputArea();
        await flushPromises();

        await wrapper.get('[data-testid="chat-input"]').setValue("keyboard message");
        await wrapper
            .get('[data-testid="chat-input"]')
            .trigger("keydown", { key: "Enter", shiftKey: false, isComposing: false });
        await flushPromises();

        const emitted = wrapper.emitted("send")![0]!;
        expect(emitted[0]).toBe("keyboard message");
        expect(emitted[3]).toBeUndefined();
        expect(emitted[4]).toBeUndefined();
    });

    it("disappears when TO is selected and returns when it is cleared", async () => {
        storeState.participants = rosterWithoutDefault();
        const wrapper = mountInputArea();
        await flushPromises();
        await wrapper.get('[data-testid="chat-input"]').setValue("draft");
        expect(wrapper.find(HINT).exists()).toBe(true);

        await pickTo(wrapper, "Helper");
        expect(wrapper.find(HINT).exists()).toBe(false);

        await wrapper.get('[data-testid="to-targets-chip-remove"]').trigger("click");
        await flushPromises();
        expect(wrapper.find(HINT).exists()).toBe(true);
    });

    it("disappears when CC is selected", async () => {
        storeState.participants = rosterWithoutDefault();
        const wrapper = mountInputArea();
        await flushPromises();
        await wrapper.get('[data-testid="chat-input"]').setValue("draft");
        expect(wrapper.find(HINT).exists()).toBe(true);

        await wrapper.get('[data-testid="cc-expand"]').trigger("click");
        await flushPromises();
        await wrapper.get('[data-testid="cc-input"]').setValue("Alpha");
        await wrapper.get('[data-testid="cc-input"]').trigger("keydown", { key: " " });
        await flushPromises();

        expect(wrapper.findAll('[data-testid="cc-chip"]')).toHaveLength(1);
        expect(wrapper.find(HINT).exists()).toBe(false);
    });

    it("disappears when the draft mentions a participant", async () => {
        storeState.participants = rosterWithoutDefault();
        const wrapper = mountInputArea();
        await flushPromises();

        await wrapper.get('[data-testid="chat-input"]').setValue("@Alpha ");
        await flushPromises();

        // @Agent joins the current TO, not CC.
        expect(wrapper.findAll('[data-testid="to-targets-chip"]')).toHaveLength(1);
        expect(wrapper.find(HINT).exists()).toBe(false);
    });

    it("uses the exact zh-Hans and en copy", async () => {
        storeState.participants = rosterWithoutDefault();
        const zh = mount(InputArea, {
            props: { sessionId: "session-1" },
            global: {
                plugins: [
                    createI18n({
                        legacy: false,
                        locale: "zh-Hans",
                        fallbackLocale: "en",
                        messages: productMessages,
                    }),
                ],
                stubs,
            },
        });
        await flushPromises();
        await zh.get('[data-testid="chat-input"]').setValue("draft");
        expect(zh.get(HINT).text()).toBe("未指定智能体收件人，本次发送仅保存记录。");

        const en = mount(InputArea, {
            props: { sessionId: "session-1" },
            global: {
                plugins: [
                    createI18n({
                        legacy: false,
                        locale: "en",
                        fallbackLocale: "zh-Hans",
                        messages: productMessages,
                    }),
                ],
                stubs,
            },
        });
        await flushPromises();
        await en.get('[data-testid="chat-input"]').setValue("draft");
        expect(en.get(HINT).text()).toBe(
            "No agent recipient specified; this send is saved as a record only.",
        );
    });
});

describe("InputArea · empty TO/CC matrix keeps sending enabled", () => {
    it.each([
        ["TO empty / CC empty", false, false],
        ["TO empty / CC present", false, true],
        ["TO present / CC empty", true, false],
        ["TO present / CC present", true, true],
    ])("%s", async (_name, withTo, withCc) => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        if (!withTo) {
            while (wrapper.findAll('[data-testid="to-targets-chip-remove"]').length > 0) {
                await wrapper.get('[data-testid="to-targets-chip-remove"]').trigger("click");
            }
            await flushPromises();
        }
        if (withCc) {
            await wrapper.get('[data-testid="cc-expand"]').trigger("click");
            await flushPromises();
            await wrapper.get('[data-testid="cc-input"]').setValue("Helper");
            await wrapper.get('[data-testid="cc-input"]').trigger("keydown", { key: " " });
            await flushPromises();
        }

        await wrapper.get('[data-testid="chat-input"]').setValue("matrix");
        const send = wrapper.get('[data-testid="chat-send-button"]');
        expect(send.attributes("aria-label"), "the main action stays Send").toBe("发送");
        expect(send.attributes("disabled")).toBeUndefined();
        expect(
            wrapper.find('[data-testid="composer-no-recipient-hint"]').exists(),
            "the plain-record hint belongs to the no-recipient state, not CC-only",
        ).toBe(!withTo && !withCc);
        expect(wrapper.findAll('[data-testid="to-targets-chip"]')).toHaveLength(withTo ? 1 : 0);
        expect(wrapper.findAll('[data-testid="cc-chip"]')).toHaveLength(withCc ? 1 : 0);

        await send.trigger("click");
        await flushPromises();
        const emitted = wrapper.emitted("send")![0]!;
        expect(emitted[4], "empty TO is explicit only after the user clears it").toEqual(
            withTo ? undefined : [],
        );
        expect(emitted[3]).toEqual(withCc ? [HELPER_ID] : undefined);
    });
});
