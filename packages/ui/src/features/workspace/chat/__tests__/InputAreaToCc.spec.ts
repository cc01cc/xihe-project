import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { createPinia, setActivePinia } from "pinia";
import InputArea from "../components/InputArea.vue";
import type { SessionParticipantView } from "../../../../types/participant";
import { useAuthStore } from "../../../../stores/auth";

/**
 * composer to/cc 的单元契约。
 *
 * store 被替换为受控替身：这里只验证**渲染与发送契约**——
 * to 默认 = 会话的 default TO、cc 初始为空、chips 增删、@自动入 TO、to 改变不写回任何绑定。
 */
const storeState = vi.hoisted(() => ({
    canSpeakAs: false,
    speakAsCandidates: [] as SessionParticipantView[],
    participants: [] as SessionParticipantView[],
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
            composerMeta: { modelSourceResolving: "正在判定模型来源…" },
            delegation: { button: "委派", reasonUnknown: "暂时无法确认委派能力，请稍后重试" },
            input: {
                toLabel: "收件人",
                // 夹具跟产品走（三栏都有栏外说明）。
                toLabelHint: "本条以所选身份的账号发出，对方看到的是它，不是你",
                ccLabel: "抄送",
                ccAdd: "添加…",
                ccRemove: "移除抄送",
                ccEmptyHint: "暂无可抄送成员：在右侧成员面板加入成员即可抄送",
                toTargetsLabel: "发送给",
                toHint: "仅通知所选参与者（相当于 {'@'}，不受免打扰影响，可多选）；不选则消息只保存到会话，不触发智能体回复",
                recipientPlaceholder: "添加成员…",
                recipientHint: "输入名字搜索 · ↑↓ 选择 · Enter 确认 · Tab 补全 · Esc 关闭",
                recipientRemove: "移除",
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
const SELF_ID = "22222222-2222-4222-8222-222222222222";
const HELPER_ID = "33333333-3333-4333-8333-333333333333";
/** 当前登录用户（`authStore.user.id`）—— 名册里自己的真人行 `principalId` 就是它。 */
const SELF_USER_ID = "77777777-7777-4777-8777-777777777777";
/** 与「自己」**同名**的另一个人（用于证明剔除发生在名册层、不是结果层）。 */
const OTHER_ADA_ID = "44444444-4444-4444-8444-444444444444";

function participant(overrides: Partial<SessionParticipantView>): SessionParticipantView {
    return {
        participantId: "p",
        principalKind: "HUMAN",
        principalId: "5a2b7c9d-2222-4222-8222-bbbbbbbbbbbb",
        displayName: "Ada Lovelace",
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

/** 典型会话：默认 TO agent（我能代发）+ 我自己 + 一个 MEMBER agent Helper。 */
function roster(): SessionParticipantView[] {
    return [
        participant({
            participantId: DEFAULT_TO_ID,
            principalKind: "AGENT",
            displayName: "Alpha",
            role: "MEMBER",
            deliveryDefaults: ["to"],
            orderIndex: 10,
        }),
        // 自己的行按真判据钉住 —— HUMAN + `principalId === user id`（`types/participant.ts:28`）。
        participant({
            participantId: SELF_ID,
            principalId: SELF_USER_ID,
            displayName: "Ada Lovelace",
        }),
        participant({
            participantId: HELPER_ID,
            principalKind: "AGENT",
            displayName: "Helper",
            orderIndex: 30,
        }),
    ];
}

function mountInputArea() {
    return mount(InputArea, {
        props: { sessionId: "session-1" },
        global: {
            plugins: [
                createI18n({ legacy: false, locale: "zh-CN", fallbackLocale: "zh-CN", messages }),
            ],
            stubs,
        },
    });
}

/**
 * 2026-11-04 composer 打磨：抄送栏**默认收起**为「抄送 +」小按钮 —— 需要输入框的用例先点开。
 * （旧断言"挂载即见 cc-input"已随折叠模型废止。）
 */
async function openCcBar(wrapper: ReturnType<typeof mountInputArea>) {
    await wrapper.get('[data-testid="cc-expand"]').trigger("click");
    await flushPromises();
}

beforeEach(() => {
    setActivePinia(createPinia());
    storeState.canSpeakAs = false;
    storeState.speakAsCandidates = [];
    storeState.participants = [];
    storeState.ensureLoaded.mockReset();
    storeState.ensureLoaded.mockResolvedValue(undefined);
});

describe("InputArea to/cc", () => {
    // 2026-11-04 用户裁定：「发送 / 抄送」都是「输入 + 候选浮层」，空格结束一个名字。
    it("不再有代发默认选中：speak-as 面全缺，发送不带 as", async () => {
        // 改前这条钉的是「代发栏自动默认选中默认 TO」；入口移除后判据换轴 —— **没有任何代发面**，
        // 且发送的第 3 位恒 undefined（CP 靠会话默认 TO 成员行 + TO 决定归属）。
        storeState.canSpeakAs = true;
        storeState.speakAsCandidates = roster().filter((item) => item.selfOwned);
        const wrapper = mountInputArea();
        await flushPromises();

        expect(wrapper.findAll('[data-testid="speak-as-chip"]')).toHaveLength(0);
        expect(wrapper.findAll('[data-testid="speak-as-input"]')).toHaveLength(0);

        await wrapper.get('[data-testid="chat-input"]').setValue("hi");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();
        expect(wrapper.emitted("send")![0][2], "UI 恒不带 asParticipantId").toBeUndefined();
    });

    it("抄送默认收起为「抄送 +」，点击后才出现输入行", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        // 2026-11-04 裁定：有候选也不再常驻占一行 —— 默认只给一个小按钮。
        expect(wrapper.find('[data-testid="cc-chip"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="cc-input"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="cc-bar"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="cc-expand"]').exists()).toBe(true);
        expect(wrapper.findAll('[data-testid="cc-chip"]')).toHaveLength(0);

        await openCcBar(wrapper);
        expect(wrapper.find('[data-testid="cc-input"]').exists()).toBe(true);
    });

    it("抄送 chips 可输入添加、可 × 移除、可再次添加", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();
        await openCcBar(wrapper);

        const field = wrapper.get('[data-testid="cc-input"]');
        await field.setValue("Helper");
        await field.trigger("keydown", { key: " " });
        await flushPromises();
        expect(
            wrapper
                .findAll('[data-testid="cc-chip"]')
                .map((chip) => chip.attributes("data-participant-id")),
        ).toEqual([HELPER_ID]);

        await wrapper.get('[data-testid="cc-chip-remove"]').trigger("click");
        await flushPromises();
        expect(wrapper.findAll('[data-testid="cc-chip"]')).toHaveLength(0);
        expect(wrapper.text()).not.toContain("undefined");

        // 移除后候选里还能再选回同一个人。
        await wrapper.get('[data-testid="cc-input"]').setValue("Helper");
        await wrapper.get('[data-testid="cc-input"]').trigger("keydown", { key: "Enter" });
        await flushPromises();
        expect(
            wrapper
                .findAll('[data-testid="cc-chip"]')
                .map((chip) => chip.attributes("data-participant-id")),
        ).toEqual([HELPER_ID]);
    });

    it("多个名字用空格分隔，一次可以加入多条抄送", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();
        await wrapper
            .get(
                '[data-testid="to-targets-chip"][data-participant-id="' +
                    DEFAULT_TO_ID +
                    '"] [data-testid="to-targets-chip-remove"]',
            )
            .trigger("click");
        await openCcBar(wrapper);

        await wrapper.get('[data-testid="cc-input"]').setValue("Helper Alpha");
        await wrapper.get('[data-testid="cc-input"]').trigger("keydown", { key: " " });
        await flushPromises();
        expect(
            wrapper
                .findAll('[data-testid="cc-chip"]')
                .map((chip) => chip.attributes("data-participant-id"))
                .sort(),
        ).toEqual([HELPER_ID, DEFAULT_TO_ID].sort());
    });

    it("输入不存在的人名时不落 chip，并给出提示", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();
        await openCcBar(wrapper);

        await wrapper.get('[data-testid="cc-input"]').setValue("Nobody");
        await wrapper.get('[data-testid="cc-input"]').trigger("keydown", { key: " " });
        await flushPromises();

        expect(wrapper.findAll('[data-testid="cc-chip"]')).toHaveLength(0);
        expect(wrapper.find('[data-testid="cc-unknown"]').exists()).toBe(true);
    });

    it("改「发送（TO）」不写回 Session 绑定（store 数据源不被触碰）", async () => {
        // （③）：判据主体不变（改收件人只改本地态），只是原先动的是代发栏、现在动 TO 栏。
        storeState.canSpeakAs = true;
        storeState.speakAsCandidates = roster().filter((item) => item.selfOwned);
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        const participantsBefore = storeState.participants;
        const callsBefore = storeState.ensureLoaded.mock.calls.length;
        await wrapper.get('[data-testid="to-targets-input"]').setValue("Ada Lovelace");
        await wrapper.get('[data-testid="to-targets-input"]').trigger("keydown", { key: "Enter" });
        await flushPromises();

        expect(
            wrapper.findAll('[data-testid="speak-as-chip"]'),
            "代发面不得复活（D-1882③）",
        ).toHaveLength(0);
        expect(storeState.participants).toBe(participantsBefore);
        expect(storeState.ensureLoaded.mock.calls.length).toBe(callsBefore);
    });

    it("发送时把 cc participantId 数组作为第四个参数发出", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();
        await openCcBar(wrapper);

        await wrapper.get('[data-testid="cc-input"]').setValue("Helper");
        await wrapper.get('[data-testid="cc-input"]').trigger("keydown", { key: " " });
        await flushPromises();
        await wrapper.get('[data-testid="chat-input"]').setValue("hello");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();

        const emitted = wrapper.emitted("send");
        expect(emitted).toBeTruthy();
        expect(emitted![0][3]).toEqual([HELPER_ID]);
    });

    it("输入 @displayName 自动把被提及的 Agent 加入 TO", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        await wrapper.get('[data-testid="chat-input"]').setValue("@Helper 看下这个");
        await flushPromises();

        const chips = wrapper.findAll('[data-testid="to-targets-chip"]');
        expect(chips.map((chip) => chip.attributes("data-participant-id"))).toEqual([
            DEFAULT_TO_ID,
            HELPER_ID,
        ]);
    });

    it("自动入 TO 后发送，TO 字段含被 @ 的 participantId", async () => {
        storeState.canSpeakAs = true;
        storeState.speakAsCandidates = roster().filter((item) => item.selfOwned);
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        await wrapper.get('[data-testid="chat-input"]').setValue("@Helper 看下这个");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();

        const emitted = wrapper.emitted("send");
        expect(emitted).toBeTruthy();
        expect(emitted![0][4]).toEqual([DEFAULT_TO_ID, HELPER_ID]);
    });

    it("手动移除的 chip 不会被同一个 @ 自动加回（直到该 @ 从文本消失）", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        await wrapper.get('[data-testid="chat-input"]').setValue("@Helper 看下这个");
        await flushPromises();
        expect(wrapper.findAll('[data-testid="to-targets-chip"]')).toHaveLength(2);

        await wrapper
            .get(
                '[data-testid="to-targets-chip"][data-participant-id="' +
                    HELPER_ID +
                    '"] [data-testid="to-targets-chip-remove"]',
            )
            .trigger("click");
        expect(wrapper.findAll('[data-testid="to-targets-chip"]')).toHaveLength(1);

        // 文本里仍挂着 @Helper —— 继续输入不自动加回。
        await wrapper.get('[data-testid="chat-input"]').setValue("@Helper 再看下这个");
        await flushPromises();
        expect(wrapper.findAll('[data-testid="to-targets-chip"]')).toHaveLength(1);

        // @ 消失后再重新 @，自动入 cc 恢复。
        await wrapper.get('[data-testid="chat-input"]').setValue("没有提及");
        await flushPromises();
        await wrapper.get('[data-testid="chat-input"]').setValue("@Helper 重新提及");
        await flushPromises();
        expect(
            wrapper
                .findAll('[data-testid="to-targets-chip"]')
                .map((chip) => chip.attributes("data-participant-id")),
        ).toEqual([DEFAULT_TO_ID, HELPER_ID]);
    });

    it("@all 不自动入 cc（保留 token 由 mention fan-out 处理）", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        await wrapper.get('[data-testid="chat-input"]').setValue("@all 大家看");
        await flushPromises();

        expect(wrapper.findAll('[data-testid="cc-chip"]')).toHaveLength(0);
    });
});

describe("composer 打磨", () => {
    it("抄送三态：默认收起 → 手动展开 → 手动收起（chips 清空后）", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        expect(wrapper.find('[data-testid="cc-expand"]').exists()).toBe(true);
        await openCcBar(wrapper);
        expect(wrapper.find('[data-testid="cc-input"]').exists()).toBe(true);
        // 展开态且无 chips → 允许手动收起。
        expect(wrapper.find('[data-testid="cc-collapse"]').exists()).toBe(true);
        await wrapper.get('[data-testid="cc-collapse"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="cc-input"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="cc-expand"]').exists()).toBe(true);
    });

    it("已有 chips 时不允许收起（名字必须可见）；chips 清空后可收起", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();
        await openCcBar(wrapper);

        await wrapper.get('[data-testid="cc-input"]').setValue("Helper");
        await wrapper.get('[data-testid="cc-input"]').trigger("keydown", { key: " " });
        await flushPromises();
        expect(wrapper.findAll('[data-testid="cc-chip"]')).toHaveLength(1);
        // 有 chips → 收起按钮不渲染（避免把名字藏起来）。
        expect(wrapper.find('[data-testid="cc-collapse"]').exists()).toBe(false);

        await wrapper.get('[data-testid="cc-chip-remove"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="cc-collapse"]').exists()).toBe(true);
        await wrapper.get('[data-testid="cc-collapse"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="cc-expand"]').exists()).toBe(true);
    });

    it("手动展开按会话记忆：切走再切回保持展开，新会话回到默认收起", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();
        await openCcBar(wrapper);

        // 切到另一个会话 → 未记忆过 ⇒ 默认收起。
        await wrapper.setProps({ sessionId: "session-2" });
        await flushPromises();
        expect(wrapper.find('[data-testid="cc-expand"]').exists()).toBe(true);

        // 切回 session-1 → 记得上次手动展开。
        await wrapper.setProps({ sessionId: "session-1" });
        await flushPromises();
        expect(wrapper.find('[data-testid="cc-input"]').exists()).toBe(true);
    });

    it("TO/CC 与正文共用 composer surface，字段和输入框不再各画一套焦点环", async () => {
        storeState.participants = roster();
        const wrapper = mountInputArea();
        await flushPromises();

        const textarea = wrapper.get('[data-testid="chat-input"]');
        const surface = wrapper.get('[data-testid="composer-surface"]');
        const surfaceClass = surface.element.className;
        expect(surfaceClass).toContain("has-[:is(input,textarea):focus-visible]:ring-2");
        expect(surfaceClass).toContain("has-[:is(input,textarea):focus-visible]:ring-ring/50");
        expect(surfaceClass).not.toContain("ring-1");
        // 反向钉：textarea 自己不得再挂一套 focus-visible ring（去掉的那套不许回流）。
        const own = textarea.classes().join(" ");
        expect(own, "textarea 不再自绘第二套焦点环").not.toContain("focus-visible:ring-3");
        expect(own).not.toContain("focus-visible:ring-1");
        const editorWrapClass = textarea.element.parentElement?.className ?? "";
        expect(editorWrapClass).not.toContain("ring-");
        const fieldClass = wrapper.get('[data-testid="to-targets-bar"]').classes().join(" ");
        expect(fieldClass).not.toContain("ring-2");
        expect(surface.find('[data-testid="to-targets-bar"]').exists()).toBe(true);
        expect(surface.find('[data-testid="chat-input"]').exists()).toBe(true);
    });
});

describe("@ 自己不再把自己塞进抄送（名册口径对齐 CP mentionRoster）", () => {
    function selfAndOthers(): SessionParticipantView[] {
        return [
            ...roster(),
            participant({ participantId: OTHER_ADA_ID, displayName: "Ada Lovelace" }),
        ];
    }

    beforeEach(() => {
        // 真 store：把「当前登录用户」钉住 —— 否则 `isSelfPrincipalRow` 恒 false，用例等于没测
        // （的教训：夹具身份没钉到用例声称要验的那个主体，变异能穿过去）。
        useAuthStore().user = { id: SELF_USER_ID, email: "me@example.com" };
        storeState.participants = roster();
    });

    it("① @ 自己 ⇒ 抄送 chips 不含自己，且正文一字不改", async () => {
        const wrapper = mountInputArea();
        await flushPromises();
        const draft = "@Ada Lovelace 记一下这个";
        await wrapper.get('[data-testid="chat-input"]').setValue(draft);
        await flushPromises();

        expect(wrapper.findAll('[data-testid="cc-chip"]')).toHaveLength(0);
        // 不改写用户输入：CP 的判据是「名字出现在正文里是文本、不是寻址行为」
        // （ChatController:1147-1148），所以 UI 也不能把这段文本吃掉。
        expect(
            (wrapper.get('[data-testid="chat-input"]').element as HTMLTextAreaElement).value,
        ).toBe(draft);
        wrapper.unmount();
    });

    it("② @ 自己 + @ 别人 ⇒ 只把 Agent 别人加入 TO，自己不进任何面", async () => {
        const wrapper = mountInputArea();
        await flushPromises();
        await wrapper.get('[data-testid="chat-input"]').setValue("@Helper 和 @Ada Lovelace 都看下");
        await flushPromises();

        expect(
            wrapper
                .findAll('[data-testid="to-targets-chip"]')
                .map((chip) => chip.attributes("data-participant-id")),
        ).toEqual([DEFAULT_TO_ID, HELPER_ID]);
        wrapper.unmount();
    });

    it("③ @ AGENT 不受自己剔除影响，进入 TO", async () => {
        storeState.canSpeakAs = true;
        storeState.speakAsCandidates = roster().filter((item) => item.selfOwned);
        const wrapper = mountInputArea();
        await flushPromises();
        await wrapper.get('[data-testid="chat-input"]').setValue("@Alpha 看下这个");
        await flushPromises();

        expect(
            wrapper
                .findAll('[data-testid="to-targets-chip"]')
                .map((chip) => chip.attributes("data-participant-id")),
        ).toEqual([DEFAULT_TO_ID]);
        wrapper.unmount();
    });

    it("④ 发送时 cc 字段不含自己（显式 cc 通道没有自投递门 ⇒ 这里必须为空）", async () => {
        const wrapper = mountInputArea();
        await flushPromises();
        await wrapper.get('[data-testid="chat-input"]').setValue("@Ada Lovelace 记一下");
        await wrapper.get('[data-testid="chat-send-button"]').trigger("click");
        await flushPromises();

        const emitted = wrapper.emitted("send");
        expect(emitted).toBeTruthy();
        // 空 cc = 不带第四个参数（`InputArea.vue` 的三态契约）；带上的话 CP 会照单全收并给本人投递。
        expect(emitted![0][3]).toBeUndefined();
        wrapper.unmount();
    });

    it("⑤ 剔除发生在**名册层**：自己与他人同名时，@ 命中他人而不是因歧义落空", async () => {
        // 这是「解析的输入口径」唯一的可观测差别：
        //  - 名册层剔除（本卡做法，= CP `mentionRoster`）：重名只剩一个 ⇒ 正常命中**他人**；
        //  - 结果层过滤（先按原始名册解析）：两条同名按 CP 的歧义规则（重名不落座）⇒ 解析为空，
        //  结果是「谁都没被 @ 到」，用户写的 @ 白写 —— 与 CP 的答案不同。
        storeState.participants = selfAndOthers();
        const wrapper = mountInputArea();
        await flushPromises();
        await wrapper.get('[data-testid="chat-input"]').setValue("@Ada Lovelace 记一下");
        await flushPromises();

        expect(
            wrapper
                .findAll('[data-testid="cc-chip"]')
                .map((chip) => chip.attributes("data-participant-id")),
        ).toEqual([OTHER_ADA_ID]);
        wrapper.unmount();
    });
});
