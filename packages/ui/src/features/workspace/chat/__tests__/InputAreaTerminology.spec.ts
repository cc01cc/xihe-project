import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { createPinia, setActivePinia } from "pinia";
import InputArea from "../components/InputArea.vue";
import RecipientField from "../components/RecipientField.vue";
import type { SessionParticipantView } from "../../../../types/participant";

/**
 * task-50（用户裁定 P-6）：composer 术语两词制 —— 「发送」= @ 重要通知，「抄送」= 普通通知。
 *
 * <p>钉四件事，任何一条单独成立都不够：
 * ① 两个栏的 label 就是「发送 / 抄送」，身份选择叫「代发身份」（字典里不能再出现两个「发送」）；
 * ② 两栏各自的语义说明**可见**（用户看不出差别时，两个词等于一个词）；
 * ③ 抄送候选里**必须有人类参与者**（改前读数：mock 花名册 1 HUMAN + 1 AGENT，抄送栏有真人）；
 * ④ 发送候选仍**只列智能体** —— CP 侧对人类目标硬抛 400（`SessionParticipantService`
 *    `authorizeToTargets`，注释挂 BL-238），放开要等 task-48/task-49。这条是**护栏**，
 *    等 CP 放开时由 task-49 翻转成「人类也在发送候选里」。</p>
 */
const storeState = vi.hoisted(() => ({
    canSpeakAs: true,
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
            placeholder: "输入消息…",
            keyboardHelp: "Enter 发送 · Shift+Enter 换行",
            send: "发送",
            stop: "停止",
            // task-135 起 InputArea 恒渲染 composer 元信息行；本夹具原先没这几个键，
            // 自 5829a5cf5 起就落在「裸 i18n 键」护栏上（既有红，非 task-154 引入）。
            // task-154 按台账口径「补齐夹具」修掉：键与值逐字对齐 src/i18n 的 zh-CN。
            composerMeta: {
                model: "模型 · 路由",
                modelUnbound: "未绑定模型",
                modelUnboundHint: "发送前需绑定 provider 连接（点此打开模型设置）",
                modelChangeHint: "点此打开模型设置",
                rounds: "轮 {value}",
                steps: "步 {value}",
                speed: "{value} tok/s",
                tokens: "{used} / {limit}",
                cacheHit: "缓存命中 {percent}",
                // task-140：chip 三态来源文案（夹具跟产品走，断言不放宽）。
                modelSourceSession: "会话覆盖",
                modelSourcePrincipal: "主体默认",
                modelSourceProfile: "全局配置",
                modelSourceNone: "无可用来源",
                modelSourceHint: "来源：{source} · {model}",
                modelSourceResolving: "正在判定模型来源…",
                modelOutOfCatalogBadge: "本地清单未发现",
                modelOutOfCatalogHint:
                    "本地模型清单里没有它；发送方式仍以来源为准，清单只用于候选项与角标。",
            },
            followUpComposerNotice: "当前任务之后执行",
            followUpPausedNotice: "追加到暂停队列末尾",
            followUpFullNotice: "队列已满，草稿保留",
            delegation: { button: "委派", reasonUnknown: "未知原因" },
            input: {
                toLabel: "代发身份",
                // task-114：夹具跟产品走（三栏都有栏外说明）。
                toLabelHint: "本条以所选身份的账号发出，对方看到的是它，不是你",
                toTargetsLabel: "发送给",
                // task-102：夹具跟产品走 —— 两条都回答「会不会被免打扰屏蔽」（旧夹具只有 cc 回答，
                // 且写的是「可能被」而代码两侧都不吃 muted，等于夹具在替过期文案背书）。
                toHint: "相当于 {'@'}，会作为重要通知送达，不会被免打扰屏蔽（可多选）",
                ccHint: "普通抄送通知（不会被免打扰屏蔽）",
                toEmptyHint: "未指定智能体收件人，本次发送仅保存记录。",
                toEmptyHintDismiss: "知道了",
                ccLabel: "抄送",
                ccAdd: "添加…",
                ccRemove: "移除抄送",
                ccCollapse: "收起抄送",
                recipientPlaceholder: "添加成员…",
                recipientRemove: "移除",
                recipientRoleOwner: "所有者",
                recipientRoleMember: "成员",
                recipientRoleGuard: "内置",
                recipientHint: "输入名字搜索 · ↑↓ 选择 · Enter 确认 · Tab 补全 · Esc 关闭",
                recipientEmpty: "没有匹配的成员",
                recipientUnknown: "没有找到这个成员",
            },
        },
        workspace: {
            participantUnknownName: "未知用户",
            viewerReadOnly: "当前工作区为只读（VIEWER），无法修改内容",
        },
        multimodal: { image: "图片", screenshot: "截屏", voice: "语音" },
        common: { cancel: "取消" },
    },
};

const stubs = {
    ImageUpload: { template: "<div />" },
    FileUpload: { template: "<div />" },
    ScreenshotCapture: { template: "<div />" },
    VoiceInput: { template: "<div />" },
};

const DEFAULT_TO_ID = "11111111-1111-4111-8111-111111111111";
const SELF_ID = "22222222-2222-4222-8222-222222222222";
const HELPER_ID = "33333333-3333-4333-8333-333333333333";
const COLLEAGUE_ID = "44444444-4444-4444-8444-444444444444";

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

/** 花名册与 mock 夹具同形（1 个真人 + 1 个智能体），另加一个真人同事与一个智能体助手。 */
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
        participant({ participantId: SELF_ID, displayName: "Ada Lovelace" }),
        participant({
            participantId: HELPER_ID,
            principalKind: "AGENT",
            displayName: "Helper",
            orderIndex: 30,
        }),
        participant({ participantId: COLLEAGUE_ID, displayName: "Grace Hopper", selfOwned: false }),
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

function candidateKinds(fieldTestid: string, wrapper: ReturnType<typeof mountInputArea>) {
    const field = wrapper
        .findAllComponents(RecipientField)
        .find((item) => item.props("testid") === fieldTestid);
    if (!field) return null;
    const candidates = field.props("candidates") as SessionParticipantView[];
    return {
        total: candidates.length,
        humans: candidates.filter((item) => item.principalKind === "HUMAN").length,
        agents: candidates.filter((item) => item.principalKind === "AGENT").length,
        names: candidates.map((item) => item.displayName),
    };
}

beforeEach(() => {
    setActivePinia(createPinia());
    storeState.canSpeakAs = true;
    storeState.participants = roster();
    storeState.speakAsCandidates = roster().filter((item) => item.selfOwned);
    storeState.ensureLoaded.mockReset();
    storeState.ensureLoaded.mockResolvedValue(undefined);
});

describe("task-50 composer 两词制（发送 / 抄送）", () => {
    it("① 栏位定义：发送 = 收件人（多选），抄送 = 抄送；代发身份栏已移除（task-55 / D-1882③）", async () => {
        const wrapper = mountInputArea();
        await flushPromises();

        expect(wrapper.get('[data-testid="to-targets-bar"]').attributes("data-testid")).toBe(
            "to-targets-bar",
        );
        // RecipientField 把 label 渲染成首段文本；这里断言两个栏各自的 label 不再互相撞词。
        expect(wrapper.get('[data-testid="to-targets-bar"]').text()).toContain("发送给");
        expect(wrapper.get('[data-testid="to-targets-bar"]').text()).not.toContain("代发");
        expect(wrapper.get('[data-testid="chat-send-button"]').attributes("aria-label")).toBe(
            "发送",
        );
        const keyboardHelp = wrapper.get('[data-testid="composer-keyboard-help-trigger"]');
        expect(keyboardHelp.element.tagName).toBe("BUTTON");
        expect(keyboardHelp.attributes("aria-label")).toContain("Enter 发送");
        expect(wrapper.get('[data-testid="chat-input"]').attributes("placeholder")).toBe(
            "输入消息…",
        );
        expect(wrapper.text()).not.toContain("Shift+Enter 换行");
        expect(wrapper.text()).not.toContain("未选择接收人时");
        // 负判据（防复活）：第三个栏不存在，界面上也不该再出现「代发身份」这四个字。
        expect(
            wrapper.find('[data-testid="speak-as-bar"]').exists(),
            "代发身份栏不得复活（D-1882③）",
        ).toBe(false);
        expect(wrapper.text()).not.toContain("代发身份");

        await wrapper.get('[data-testid="cc-expand"]').trigger("click");
        await flushPromises();
        expect(wrapper.get('[data-testid="cc-bar"]').text()).toContain("抄送");
        wrapper.unmount();
    });

    it("② 两栏的语义说明可见：发送 = @ 重要通知；抄送 = 普通通知", async () => {
        const wrapper = mountInputArea();
        await flushPromises();

        expect(wrapper.get('[data-testid="composer-send-hint"]').text()).toContain("相当于 @");
        expect(wrapper.get('[data-testid="composer-send-hint"]').text()).toContain("重要通知");
        expect(wrapper.get('[data-testid="composer-send-hint"]').text()).toContain("可多选");
        // task-102：**同一条问题两条都要回答** —— 只让抄送说「不会被免打扰屏蔽」，读者会以为
        // 重要通知会被屏蔽（事实：HUMAN TO 在 muted 闸之前就 return 了）。
        expect(wrapper.get('[data-testid="composer-send-hint"]').text()).toContain("免打扰");

        await wrapper.get('[data-testid="cc-expand"]').trigger("click");
        await flushPromises();
        // 产品文案是「普通**抄送**通知（…）」—— 用户裁定 P-6 的原话里「抄送」是必须保留的词，
        // 所以这里断两个片段而不是「普通通知」（后者在「普通抄送通知」里不连续，会假红）。
        expect(wrapper.get('[data-testid="composer-cc-hint"]').text()).toContain("普通");
        expect(wrapper.get('[data-testid="composer-cc-hint"]').text()).toContain("抄送通知");
        expect(wrapper.get('[data-testid="composer-cc-hint"]').text()).toContain("免打扰");
        wrapper.unmount();
    });

    /**
     * task-55（D-1882③）改写：代发身份栏的栏外说明随入口一起消失。
     * 原判据里**仍然成立**的两条留着：① 说明是「tooltip 触发器 + sr-only 常驻文本」（task-38 C2，
     * DEV-011 §13.4），不是整幅占行的段落；② 发送与抄送两条说明类名元组逐字相同（同一种东西）。
     * 新增一条负判据：代发文案不得在没有代发控件时残留成幽灵说明。
     */
    it("②b 代发栏说明随入口移除；发送/抄送两条说明仍同构（task-114 / task-38 C2）", async () => {
        const wrapper = mountInputArea();
        await flushPromises();

        expect(
            wrapper.find('[data-testid="composer-speak-as-hint"]').exists(),
            "代发说明不得在入口移除后残留（D-1882③）",
        ).toBe(false);

        const trigger = wrapper.get('[data-testid="composer-send-hint-trigger"]');
        expect(trigger.element.tagName).toBe("BUTTON");
        expect(wrapper.get('[data-testid="composer-send-hint"]').classes()).toContain("sr-only");

        const permanentHintRows = wrapper
            .findAll("p")
            .filter((n) => String(n.attributes("data-testid") ?? "").includes("hint"));
        expect(permanentHintRows.map((n) => n.attributes("data-testid"))).toEqual([]);

        await wrapper.get('[data-testid="cc-expand"]').trigger("click");
        await flushPromises();
        // 同构判据：两栏说明必须是同一种东西（类名元组逐字相同），不是「看起来差不多」。
        expect(wrapper.get('[data-testid="composer-cc-hint"]').classes()).toEqual(
            wrapper.get('[data-testid="composer-send-hint"]').classes(),
        );
        // 原先回答「本条以谁的账号发出」的那句文案已无渲染处 —— 留着就是假话（没有可选的身份了）。
        expect(wrapper.text()).not.toContain("账号发出");
    });

    it("③ 抄送候选里有人类参与者（改前/改后都成立，防线不是本次新增）", async () => {
        const wrapper = mountInputArea();
        await flushPromises();
        await wrapper.get('[data-testid="cc-expand"]').trigger("click");
        await flushPromises();

        const kinds = candidateKinds("cc", wrapper);
        expect(kinds, "抄送栏必须渲染并带候选").not.toBeNull();
        // task-2197: Alpha is the active default TO, so CC and TO stay disjoint while it is
        // selected. The remaining two humans and one agent are the CC pool.
        expect(kinds).toEqual({
            total: 3,
            humans: 2,
            agents: 1,
            names: ["Ada Lovelace", "Helper", "Grace Hopper"],
        });
        wrapper.unmount();
    });

    it("④ 发送候选含真人（task-88 放开；改前读数 humans=0 / agents=2）", async () => {
        // task-88：task-65 起 CP 接受人类 TO（真人只收通知、不作答），UI 的 kind 过滤是能力缺失。
        // 读数：花名册 2 AGENT + 2 HUMAN，两者都进候选 ⇒ total 4。
        const wrapper = mountInputArea();
        await flushPromises();

        const kinds = candidateKinds("to-targets", wrapper);
        expect(kinds, "发送栏必须在有候选时渲染").not.toBeNull();
        expect(kinds).toEqual({
            total: 4,
            humans: 2,
            agents: 2,
            names: ["Alpha", "Ada Lovelace", "Helper", "Grace Hopper"],
        });
        wrapper.unmount();
    });
});
