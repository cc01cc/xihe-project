import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { i18n as sourceI18n } from "../../../../i18n";
import { createPinia, setActivePinia } from "pinia";
import { nextTick } from "vue";
import type * as ConfigModule from "../../../../stores/config";
import {
    openSelect,
    selectItemTextsFor,
    selectItemValuesFor,
    setSelectValue,
} from "../../../../test-utils/select";
import { useChatStore } from "../stores/chat.ts";
import InputArea from "../components/InputArea.vue";
import ComposerModelChip from "../components/ComposerModelChip.vue";

/**
 * task-133（DSD-1508 ①② / DSD-1507 ④）：composer 的三个「有源才说、无源不占位」判据。
 *
 * <ol>
 *   <li><b>元信息行</b>：只有 token 用量有数据源（chat store 的上次 usage）。没有 usage 时
 *       <b>整行不渲染</b>，不许留一排 "—" 占位（旧 task-135 口径已被 task-133 取代）；轮 / 步 /
 *       tok·s / 缓存命中四条<b>代码路径与文案键仍在</b>，接上数据源即显示。</li>
 *   <li><b>模型 chip</b>：未绑定 = 警示态（虚线 + amber，aria 写明「发送前需绑定」）；已绑定 =
 *       中性态 provider · model；两态都可点，点开交给宿主页去 llm-provider 域。</li>
 *   <li><b>权限档位 chip</b>：复用 SessionTierSelect 的行内紧凑形态挂进工具行，不新增行高
 *       （h-7 + 说明压成 sr-only），点开仍能选三档并走既有 store 写路径。</li>
 * </ol>
 *
 * <p>高度与「token 变化时 composer 高度差 0」是排版判据，jsdom 没有布局引擎，由真机读数验
 * （证据档 readings 段）；本 spec 只钉机制：min-h-4 + leading-4 + tabular-nums 三个 class 仍在。</p>
 */
const modelBinding = vi.hoisted(() => ({
    value: null as null | { provider?: string; model: string },
}));

/** task-140：chip 的来源判定来自 config store 的 getChatModelSource；替身只提供可写的返回面。 */
const modelSource = vi.hoisted(() => ({
    value: {
        status: "ready",
        provider: null,
        model: null,
        source: "none",
        inDiscoveredList: null,
    } as {
        status: "loading" | "ready" | "unavailable";
        provider: string | null;
        model: string | null;
        source: "session" | "agent-principal" | "llm-profile" | "none";
        inDiscoveredList: boolean | null;
    },
}));

/** 档位 store 的最小替身：真 store 的 load 会打 /api/v1/sessions/:id/tier，jsdom 里没有 origin。 */
const tierMock = vi.hoisted(() => ({
    state: {
        tier: "workspace",
        source: "workspace",
        workspaceTier: "workspace",
        canConfigure: true,
        denyReason: null,
        available: ["view", "workspace", "full"],
        loading: false,
        changing: false,
        loaded: true,
        error: null,
    } as Record<string, unknown>,
    loads: [] as string[],
    changes: [] as [string, string][],
}));

vi.mock("../../../../stores/config", async (importOriginal) => {
    const actual = await importOriginal<typeof ConfigModule>();
    return {
        ...actual,
        useConfigStore: () => ({
            getEffectiveModel: () => modelBinding.value,
            getChatModelSource: () => modelSource.value,
            ensureChatModelSource: async () => {},
        }),
    };
});

vi.mock("../../../../stores/sessionTier", () => ({
    useSessionTierStore: () => ({
        getState: () => tierMock.state,
        load: async (sessionId: string) => {
            tierMock.loads.push(sessionId);
        },
        change: async (sessionId: string, tier: string) => {
            tierMock.changes.push([sessionId, tier]);
            return tierMock.state;
        },
    }),
}));

vi.mock("../../../../stores/auth", () => ({
    useAuthStore: () => ({
        canWriteWorkspace: true,
        currentWorkspaceId: "ws-meta",
        user: { id: "user-meta" },
    }),
}));

vi.mock("../composables/useSessionCommands", async () => {
    const { ref } = await import("vue");
    return {
        commandReasonKey: () => "chat.commands.reason.unknown",
        useSessionCommands: () => ({ commands: ref([]) }),
    };
});

vi.mock("../../../../services/attachmentService", () => ({
    uploadAttachments: vi.fn<(sessionId: string, files: File[]) => Promise<never>>(),
    validateAttachment: () => ({ valid: true }),
}));

vi.mock("vue-sonner", () => ({
    toast: {
        error: vi.fn<(message: string) => void>(),
        success: vi.fn<(message: string) => void>(),
    },
}));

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

const CHIP = '[data-testid="composer-model-chip"]';
const TIER_CHIP = '[data-testid="composer-tier-chip"]';

// task-1366：多 TO 时 chip 只说「本次将作答 N 个模型」并在 title 列全，不再暗示「主智能体」。
it("reports the answering set size when multiple TO targets are selected", async () => {
    modelSource.value = {
        status: "ready",
        provider: "openai",
        model: "gpt-5",
        source: "session",
        inDiscoveredList: true,
    };
    const wrapper = mount(ComposerModelChip, {
        props: { sessionId: "meta-session", responderNames: ["Alpha", "Beta"] },
        global: { plugins: [sourceI18n] },
    });
    await flushPromises();
    const chip = wrapper.find(CHIP);
    expect(chip.text()).toBe("作答模型：本次将作答 2 个模型");
    expect(chip.attributes("title")).toContain("Alpha、Beta");
});

function mountInputArea(props: Record<string, unknown> = {}) {
    return mount(InputArea, {
        props: { sessionId: "meta-session", ...props },
        global: {
            plugins: [sourceI18n],
            stubs,
        },
    });
}

async function mountWithUsage(usage: Record<string, number | null>) {
    const wrapper = mountInputArea();
    useChatStore().setSessionLastUsage("meta-session", usage);
    await nextTick();
    return wrapper;
}

/** task-140：造一个 ready 的来源判定结果（status 固定 ready，只改来源面）。 */
function readySource(partial: Partial<typeof modelSource.value>) {
    modelSource.value = {
        status: "ready",
        provider: null,
        model: null,
        source: "none",
        inDiscoveredList: null,
        ...partial,
    };
}

beforeEach(() => {
    setActivePinia(createPinia());
    modelBinding.value = null;
    modelSource.value = {
        status: "ready",
        provider: null,
        model: null,
        source: "none",
        inDiscoveredList: null,
    };
    tierMock.loads.length = 0;
    tierMock.changes.length = 0;
});

/** task-1161：VTU 默认 stub Teleport，弹窗内容仍挂在 wrapper 里（不查 document.body）。 */
function dialogEl(
    wrapper: ReturnType<typeof mountInputArea>,
    testid = "composer-model-source-dialog",
) {
    return wrapper.find(`[data-testid="${testid}"]`);
}

async function clickDialogButton(
    wrapper: ReturnType<typeof mountInputArea>,
    testid: string,
): Promise<void> {
    const button = dialogEl(wrapper, testid);
    expect(button.exists()).toBe(true);
    await button.trigger("click");
    await flushPromises();
}

describe("task-133 元信息行：有值才渲染", () => {
    it("没有 usage 时整行不渲染，不留一排 — 占位", () => {
        const wrapper = mountInputArea();
        expect(wrapper.find('[data-testid="composer-meta"]').exists()).toBe(false);
        expect(wrapper.html()).not.toContain("轮 —");
    });

    it("有 usage 时只渲染 tokens 一项；无数据源的轮 / 步 / 缓存命中不出现", async () => {
        const wrapper = await mountWithUsage({ inputTokens: 1000, outputTokens: 234 });
        const meta = wrapper.find('[data-testid="composer-meta"]');
        expect(meta.exists()).toBe(true);
        expect(wrapper.findAll('[data-testid="composer-meta-tokens"]')).toHaveLength(1);
        expect(wrapper.find('[data-testid="composer-meta-tokens"]').text()).toBe("1,234 / 200k");
        expect(wrapper.find('[data-testid="composer-meta-run"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="composer-meta-cache"]').exists()).toBe(false);
        expect(meta.text()).not.toContain("—");
    });

    it("抗抖动的机制在模板里：min-h-4 + leading-4 + tabular-nums", async () => {
        const wrapper = await mountWithUsage({ totalTokens: 10 });
        const classes = wrapper.find('[data-testid="composer-meta"]').classes();
        expect(classes).toContain("min-h-4");
        expect(classes).toContain("leading-4");
        expect(classes).toContain("tabular-nums");
        expect(classes).toContain("flex");
        expect(classes).toContain("flex-wrap");
    });

    it("token 用量按千分位显示，仍是单个 span", async () => {
        const wrapper = await mountWithUsage({ inputTokens: 1000, outputTokens: 234 });
        const tokens = wrapper.findAll('[data-testid="composer-meta-tokens"]');
        expect(tokens).toHaveLength(1);
        expect(tokens[0]!.text()).toBe("1,234 / 200k");
    });

    it("有 totalTokens 时优先用它", async () => {
        const wrapper = await mountWithUsage({
            inputTokens: 10,
            outputTokens: 20,
            totalTokens: 1234567,
        });
        expect(wrapper.find('[data-testid="composer-meta-tokens"]').text()).toBe(
            "1,234,567 / 200k",
        );
    });

    it("分母优先取 usage.windowTokens 真值（131072 → 131k）", async () => {
        const wrapper = await mountWithUsage({ totalTokens: 12345, windowTokens: 131_072 });
        expect(wrapper.find('[data-testid="composer-meta-tokens"]').text()).toBe("12,345 / 131k");
    });

    it("windowTokens 缺失 / 为 null / 非正数时回落到 200k 兜底（兜底不是真值）", async () => {
        const wrapper = await mountWithUsage({ totalTokens: 500 });
        expect(wrapper.find('[data-testid="composer-meta-tokens"]').text()).toBe("500 / 200k");

        const chat = useChatStore();
        chat.setSessionLastUsage("meta-session", { totalTokens: 500, windowTokens: null });
        await nextTick();
        expect(wrapper.find('[data-testid="composer-meta-tokens"]').text()).toBe("500 / 200k");

        chat.setSessionLastUsage("meta-session", { totalTokens: 7, windowTokens: 0 });
        await nextTick();
        expect(wrapper.find('[data-testid="composer-meta-tokens"]').text()).toBe("7 / 200k");
    });
});

describe("task-140 模型 chip：来源三态化，清单只做角标", () => {
    it("会话覆盖命中时按 session 来源出文案，点击先给出本会话来源再交给宿主页", async () => {
        readySource({
            provider: "openai",
            model: "gpt-5",
            source: "session",
            inDiscoveredList: true,
        });
        const wrapper = mountInputArea();
        const chip = wrapper.find(CHIP);
        expect(chip.exists()).toBe(true);
        expect(chip.text()).toBe("作答模型：openai · gpt-5 · 会话设置");
        expect(chip.attributes("data-bound")).toBe("true");
        expect(chip.attributes("data-source")).toBe("session");
        expect(chip.attributes("data-in-catalog")).toBe("true");
        expect(chip.attributes("title")).toBe(
            "来源：会话设置 · openai · gpt-5 本会话由该模型作答；TO/CC 决定谁来读，不改变模型。 点此打开模型设置",
        );
        expect(chip.attributes("aria-label")).toContain("openai · gpt-5 · 会话设置");
        expect(chip.classes()).not.toContain("border-dashed");
        await chip.trigger("click");
        await flushPromises();
        // F23：点击不再直达用户层设置，而是先给出本会话实际生效模型与来源。
        expect(wrapper.emitted("settings")).toBeUndefined();
        expect(dialogEl(wrapper).exists()).toBe(true);
        expect(dialogEl(wrapper, "composer-model-source-dialog-model").text()).toContain(
            "openai · gpt-5",
        );
        expect(dialogEl(wrapper, "composer-model-source-dialog-source").text()).toContain(
            "会话设置",
        );
        await clickDialogButton(wrapper, "composer-model-source-dialog-open-settings");
        expect(wrapper.emitted("settings")).toHaveLength(1);
    });

    it("会话覆盖的模型不在本地清单时仍可发送：加中性角标，不禁用不转警示态", async () => {
        readySource({
            provider: "anthropic",
            model: "claude-experimental",
            source: "session",
            inDiscoveredList: false,
        });
        const wrapper = mountInputArea();
        const chip = wrapper.find(CHIP);
        expect(chip.text()).toBe(
            "作答模型：anthropic · claude-experimental · 会话设置 · 本地清单未发现",
        );
        expect(chip.attributes("data-bound")).toBe("true");
        expect(chip.attributes("data-in-catalog")).toBe("false");
        // J3：清单外不得变成不可发送 —— 警示态 class 与 disabled 都不许出现。
        expect(chip.classes()).not.toContain("border-dashed");
        expect(chip.attributes("disabled")).toBeUndefined();
        expect(chip.attributes("title")).toContain("本地模型清单里没有它");
    });

    it("主体默认与全局配置各自出对应来源文案（同一份解析结果）", async () => {
        readySource({
            provider: "deepseek",
            model: "deepseek-flash",
            source: "agent-principal",
            inDiscoveredList: true,
        });
        const wrapper = mountInputArea();
        expect(wrapper.find(CHIP).text()).toBe("作答模型：deepseek · deepseek-flash · 智能体默认");
        expect(wrapper.find(CHIP).attributes("data-source")).toBe("agent-principal");

        readySource({
            provider: "google",
            model: "gemini-2.0-flash",
            source: "llm-profile",
            inDiscoveredList: null,
        });
        // 替身是普通对象（非响应式），换来源后重新挂载一次即可重新求值 computed。
        const profileWrapper = mountInputArea();
        expect(profileWrapper.find(CHIP).text()).toBe(
            "作答模型：google · gemini-2.0-flash · 全局配置",
        );
        expect(profileWrapper.find(CHIP).attributes("data-source")).toBe("llm-profile");
        expect(profileWrapper.find(CHIP).attributes("data-in-catalog")).toBe("unknown");
    });

    it("全无来源时是警示态：虚线 + amber，aria 写明发送前需绑定", async () => {
        const wrapper = mountInputArea();
        const chip = wrapper.find(CHIP);
        // task-1410 N4：主语是作答智能体，且说清缺的是「可用模型连接」。
        expect(chip.text()).toBe("无可用模型连接");
        expect(chip.attributes("data-bound")).toBe("false");
        expect(chip.attributes("data-source")).toBe("none");
        expect(chip.classes()).toContain("border-dashed");
        expect(chip.classes()).toContain("border-amber-500/60");
        expect(chip.attributes("title")).toBe(
            "来源：无可用来源 · 无可用模型连接 当前没有可用模型连接；点此打开模型设置补上连接",
        );
        expect(chip.attributes("aria-label")).toContain("当前没有可用模型连接");
        await chip.trigger("click");
        await flushPromises();
        expect(wrapper.emitted("settings")).toBeUndefined();
        expect(dialogEl(wrapper, "composer-model-source-dialog-model").text()).toContain(
            "无可用模型连接",
        );
        await clickDialogButton(wrapper, "composer-model-source-dialog-open-settings");
        expect(wrapper.emitted("settings")).toHaveLength(1);
    });

    it("来源读不到时画「来源未知」：既不画成未绑定，也不冒充某个来源", () => {
        modelSource.value = {
            status: "unavailable",
            provider: null,
            model: null,
            source: "none",
            inDiscoveredList: null,
        };
        const wrapper = mountInputArea();
        const chip = wrapper.find(CHIP);
        // 名册/主体默认读取失败 ⇒ 读不到 ≠ 没有来源，画成「未绑定模型」就是假否定。
        expect(chip.text()).toBe("来源未知");
        expect(chip.attributes("data-source")).toBe("unknown");
        expect(chip.classes()).toContain("border-dashed");
        // 但不是 amber 警示：不该催用户去绑定 provider（来源可能本来就在）。
        expect(chip.classes()).not.toContain("border-amber-500/60");
        expect(chip.attributes("title")).toContain("读不到");
        expect(chip.attributes("aria-label")).toContain("不代表没有来源");
        expect(chip.attributes("aria-label")).toContain("点此打开模型设置");
    });

    it("判定中不画成未绑定：文案是「正在判定模型来源…」，且没有 amber", () => {
        modelSource.value = {
            status: "loading",
            provider: null,
            model: null,
            source: "none",
            inDiscoveredList: null,
        };
        const wrapper = mountInputArea();
        const chip = wrapper.find(CHIP);
        expect(chip.text()).toBe("正在判定模型来源…");
        expect(chip.attributes("data-bound")).toBe("true");
        expect(chip.attributes("data-source")).toBe("loading");
        expect(chip.classes()).not.toContain("border-dashed");
    });
});

describe("task-133 权限档位 chip：进工具行、不新增行高、可切三档", () => {
    it("工具行里有一个紧凑形态的档位 chip，说明压成 sr-only（不占行高）", () => {
        const wrapper = mountInputArea();
        const chips = wrapper.findAll(TIER_CHIP);
        expect(chips).toHaveLength(1);
        const chip = chips[0]!;
        // jsdom 里 SelectValue 取不到 item 文案（弹层未真正挂载），标签走 title 这条真实路径。
        expect(chip.attributes("title")).toBe("工作区内修改");
        expect(chip.attributes("aria-label")).toBe("权限档位");
        expect(chip.classes()).toContain("h-7");
        const hint = wrapper.find('[data-testid="composer-tier-chip-hint"]');
        expect(hint.exists()).toBe(true);
        expect(hint.classes()).toContain("sr-only");
        expect(wrapper.find('[data-testid="session-tier-select"]').exists()).toBe(false);
        expect(tierMock.loads).toContain("meta-session");
    });

    it("点开就是三档，且文案取自 sessionSettings 三档键（与面板选择器同源）", async () => {
        const wrapper = mountInputArea();
        await openSelect(wrapper, TIER_CHIP);
        expect(selectItemValuesFor(wrapper, TIER_CHIP)).toEqual(["view", "workspace", "full"]);
        expect(selectItemTextsFor(wrapper, TIER_CHIP)).toEqual([
            "仅可查看",
            "工作区内修改",
            "完全权限",
        ]);
    });

    it("切档走既有 store 写路径（composer 不自己发请求）", async () => {
        const wrapper = mountInputArea();
        await setSelectValue(wrapper, TIER_CHIP, "full");
        expect(tierMock.changes).toEqual([["meta-session", "full"]]);
    });
});
