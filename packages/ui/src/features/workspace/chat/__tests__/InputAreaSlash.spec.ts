import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type DOMWrapper } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { createPinia, setActivePinia } from "pinia";
import InputArea from "../components/InputArea.vue";
import type { SessionParticipantView } from "../../../../types/participant";

/**
 * `/` 命令面。
 *
 * `/` 是**纯本地命令**，断言方向统一为"**不产生 send**"：选 `/help` 后 `emit("send")` 必须为假，
 * 不能把一句固定英文提示当用户消息发给模型。
 *
 * `/search` 与 `/export` 不是本栈命令，故同时断言它们**不出现**。
 */
const storeState = vi.hoisted(() => ({
    canSpeakAs: false,
    speakAsCandidates: [] as SessionParticipantView[],
    participants: null as SessionParticipantView[] | null,
    ensureLoaded: vi.fn<(id: string | null) => Promise<void>>(),
}));

vi.mock("../../stores/sessionParticipants", () => ({
    useSessionParticipantsStore: () => storeState,
}));

// the component also reads the workspace tree for `@文件`; `/` never uses it.
vi.mock("../../stores/workspace", () => ({
    useWorkspaceStore: () => ({ fileTree: [] }),
}));

vi.mock("../../../../services/attachmentService", () => ({
    uploadAttachments: vi.fn<() => Promise<{ success: never[]; failed: never[] }>>(),
    validateAttachment: () => ({ valid: true }),
}));

const messages = {
    en: {
        chat: {
            placeholder: "Type a message...",
            keyboardHelp: "Enter 发送 · Shift+Enter 换行",
            send: "Send",
            stop: "Stop",
            composerMeta: { modelSourceResolving: "Resolving the model source…" },
            delegation: {
                button: "Delegate",
                reasonUnknown:
                    "Delegation capability cannot be confirmed right now, try again later",
            },
            input: {
                commandsTitle: "Commands",
                mentionsTitle: "Session members",
                filesTitle: "Files and folders",
                mentionAll: "Everyone",
                mentionAgent: "Agent",
                mentionHuman: "Human",
                mentionFile: "File",
                mentionDirectory: "Folder",
                commandClear: "Clear the draft (does not send)",
                commandHelp: "Show available commands",
                helpTitle: "Available commands",
                helpHint: "↑↓ to select, Enter to insert, Esc to close",
                toTargetsLabel: "To",
                toHint: "Notifies the selected participants only (like {'@'}, not muted by do-not-disturb, multi-select); with no selection, the message is saved without starting an agent reply",
                ccLabel: "Cc",
                ccEmptyHint:
                    "No one to cc yet: add a member in the right-hand members panel to enable CC",
            },
        },
        workspace: { participantUnknownName: "Unknown" },
        multimodal: { image: "Image", screenshot: "Screenshot", voice: "Voice" },
        common: { cancel: "Cancel" },
    },
};

// Multimodal children are irrelevant here and `ScreenshotCapture` reads `navigator.mediaDevices`
// at setup time — stub them instead of patching browser globals (same approach as
// `InputAreaSpeakAs.spec.ts`).
const stubs = {
    LoaderCircle: { template: "<span />" },
    ImageUpload: { template: "<div />" },
    FileUpload: { template: "<div />" },
    ScreenshotCapture: { template: "<div />" },
    VoiceInput: { template: "<div />" },
};

function mountInput() {
    const i18n = createI18n({ legacy: false, locale: "en", messages });
    return mount(InputArea, {
        props: { sessionId: "session-1" },
        global: { plugins: [i18n], stubs },
    });
}

async function typeText(textarea: DOMWrapper<HTMLTextAreaElement>, value: string): Promise<void> {
    const element = textarea.element;
    element.value = value;
    element.selectionStart = value.length;
    element.selectionEnd = value.length;
    await textarea.trigger("input");
    await flushPromises();
}

beforeEach(() => {
    setActivePinia(createPinia());
    storeState.participants = null;
    storeState.canSpeakAs = false;
    storeState.speakAsCandidates = [];
    storeState.ensureLoaded.mockReset();
});

describe("InputArea slash commands", () => {
    it("shows the command menu when / is typed", async () => {
        const wrapper = mountInput();
        await typeText(wrapper.find("textarea"), "/");

        expect(wrapper.find('[role="listbox"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("/clear");
        expect(wrapper.text()).toContain("/help");
    });

    it("no longer offers /search or /export (both were fake commands)", async () => {
        const wrapper = mountInput();
        await typeText(wrapper.find("textarea"), "/");

        expect(wrapper.text()).not.toContain("/search");
        expect(wrapper.text()).not.toContain("/export");
    });

    it("renders localized command hints instead of hardcoded English descriptions", async () => {
        const wrapper = mountInput();
        await typeText(wrapper.find("textarea"), "/");

        expect(wrapper.text()).toContain("Clear the draft (does not send)");
        expect(wrapper.text()).toContain("Show available commands");
    });

    it("hides the command menu once a space is typed", async () => {
        const wrapper = mountInput();
        const textarea = wrapper.find("textarea");
        await typeText(textarea, "/cl");
        expect(wrapper.find('[role="listbox"]').exists()).toBe(true);

        await typeText(textarea, "/cl some arg");
        expect(wrapper.find('[role="listbox"]').exists()).toBe(false);
    });

    it("filters commands as the user types", async () => {
        const wrapper = mountInput();
        await typeText(wrapper.find("textarea"), "/he");

        const labels = wrapper.findAll('[role="option"]').map((item) => item.text());
        expect(labels.some((label) => label.includes("/help"))).toBe(true);
        expect(labels.some((label) => label.includes("/clear"))).toBe(false);
    });

    it("closes the menu on Escape", async () => {
        const wrapper = mountInput();
        const textarea = wrapper.find("textarea");
        await typeText(textarea, "/");
        expect(wrapper.find('[role="listbox"]').exists()).toBe(true);

        await textarea.trigger("keydown", { key: "Escape" });
        await flushPromises();
        expect(wrapper.find('[role="listbox"]').exists()).toBe(false);
    });

    it("runs /help locally: renders the command list, sends nothing, clears the draft", async () => {
        const wrapper = mountInput();
        const textarea = wrapper.find("textarea");
        await typeText(textarea, "/help");

        await textarea.trigger("keydown", { key: "Enter" });
        await flushPromises();

        // The regression this test exists for: /help must never be emitted as a message.
        expect(wrapper.emitted("send")).toBeFalsy();
        expect(wrapper.emitted("queue")).toBeFalsy();
        expect(wrapper.find('[data-testid="chat-input-help"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="chat-input-help"]').text()).toContain("/clear");
        expect((wrapper.find("textarea").element as HTMLTextAreaElement).value).toBe("");
    });

    it("still runs /help locally when it is submitted as plain text", async () => {
        const wrapper = mountInput();
        const textarea = wrapper.find("textarea");
        // Trailing space closes the menu, so Enter reaches the send path — the guard must catch it.
        await typeText(textarea, "/help ");

        await textarea.trigger("keydown", { key: "Enter" });
        await flushPromises();

        expect(wrapper.emitted("send")).toBeFalsy();
        expect(wrapper.find('[data-testid="chat-input-help"]').exists()).toBe(true);
    });

    it("runs /clear locally: clears the draft and sends nothing", async () => {
        const wrapper = mountInput();
        const textarea = wrapper.find("textarea");
        await typeText(textarea, "/clear");

        await textarea.trigger("keydown", { key: "Enter" });
        await flushPromises();

        expect(wrapper.emitted("send")).toBeFalsy();
        expect((wrapper.find("textarea").element as HTMLTextAreaElement).value).toBe("");
        expect(wrapper.find('[role="listbox"]').exists()).toBe(false);
    });

    it("exposes listbox/option/aria-activedescendant for assistive tech", async () => {
        const wrapper = mountInput();
        const textarea = wrapper.find("textarea");
        await typeText(textarea, "/");

        const listbox = wrapper.find('[role="listbox"]');
        expect(listbox.attributes("aria-label")).toBe("Commands");

        // composer 工具行多了权限档位 chip（reka Select），它在 DOM 里带一份
        // 原生 <select> 兜底（每个 <option> 隐式 role=option）⇒ 全 wrapper 计数会被污染。
        // 这里要钉的是**斜杠菜单自己的**选项，所以限定在它的 listbox 内。
        const options = listbox.findAll('[role="option"]');
        expect(options.length).toBe(2);
        expect(options[0]!.attributes("aria-selected")).toBe("true");
        expect(options[1]!.attributes("aria-selected")).toBe("false");

        // textarea 不声明 aria-expanded（textbox 不支持该状态，axe aria-allowed-attr 红）；
        // 候选面打开由 aria-autocomplete + aria-activedescendant 指向选项表达。
        expect(textarea.attributes("aria-expanded")).toBeUndefined();
        expect(textarea.attributes("aria-autocomplete")).toBe("list");
        expect(textarea.attributes("aria-controls")).toBe("chat-input-trigger-menu");
        expect(textarea.attributes("aria-activedescendant")).toBe(options[0]!.attributes("id"));
    });

    it("keeps sending normal text (the trigger must not swallow Enter)", async () => {
        const wrapper = mountInput();
        const textarea = wrapper.find("textarea");
        await typeText(textarea, "hello team");

        await textarea.trigger("keydown", { key: "Enter" });
        await flushPromises();

        expect(wrapper.emitted("send")).toBeTruthy();
    });
});
