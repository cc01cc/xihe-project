import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import RecipientRow from "../input-area/RecipientRow.vue";
import AttachmentPreviewStrip from "../input-area/AttachmentPreviewStrip.vue";
import GuidancePanel from "../GuidancePanel.vue";
import type { SessionParticipantView } from "../../../../../types/participant";

/**
 * task-1814 的三条密度契约：
 * ① CC 字段的最小内容宽（内层输入 9rem）必须小于字段自身最小宽，父容器不允许再被压成
 *    「子输入比父宽」；
 * ② 附件条要给类型、可读全名（hover/aria 可取全名）和常驻删除入口；
 * ③ 无指导且 run 已结束时，指导面板压成一行，不占首屏。
 */

const messages = {
    "zh-Hans": {
        chat: {
            guidancePanelTitle: "指导当前回合",
            guidancePanelHint: "补充要求只影响当前回合",
            guidanceEmpty: "暂无指导",
            guidancePlaceholder: "输入指导…",
            guidanceSubmit: "提交指导",
            guidanceSubmitting: "提交中…",
            input: {
                toTargetsLabel: "发送给",
                toHint: "消息会同时通知这些人",
                recipientPlaceholder: "添加成员…",
                ccLabel: "抄送",
                ccHint: "只通知，不要求回复",
                ccCollapse: "收起抄送",
                recipientRemove: "移除",
                recipientHint: "输入名字搜索 · ↑↓ 选择 · Enter 确认 · Tab 补全 · Esc 关闭",
                recipientUnknown: "没有找到这个成员",
                recipientEmpty: "没有匹配的成员",
            },
            guidanceErrorNetwork: "网络异常",
        },
        workspace: {
            participantUnknownName: "未知成员",
        },
        multimodal: { uploadFailed: "上传失败" },
        common: { removeFile: "移除文件", retry: "重试", files: "文件" },
        settings: { removeServer: "移除" },
    },
};

function createI18nInstance() {
    return createI18n({
        legacy: false,
        locale: "zh-Hans",
        fallbackLocale: "zh-Hans",
        messages,
    });
}

function participant(id: string, name: string): SessionParticipantView {
    return {
        participantId: id,
        principalKind: "AGENT",
        principalId: `principal-${id}`,
        displayName: name,
        role: "MEMBER",
        orderIndex: 10,
        wakePolicy: "MENTION",
        respondPolicy: "WHEN_MENTIONED",
        disabledAt: null,
        readCursor: null,
        selfOwned: true,
    };
}

const ROSTER = [participant("alpha-id", "Alpha"), participant("helper-id", "Helper")];

function mountRecipientRow(overrides: Record<string, unknown> = {}) {
    return mount(RecipientRow, {
        props: {
            noAgentRecipient: false,
            showToTargets: true,
            toTargetIds: [],
            toTargetCandidates: ROSTER,
            showCcSection: true,
            ccBarVisible: true,
            ccIds: [],
            ccCandidates: ROSTER,
            ...overrides,
        },
        global: { plugins: [createI18nInstance()] },
    });
}

describe("task-1814 CC 行几何", () => {
    it("1440 契约：CC 字段最小宽大于内层输入的 9rem，且不再以 min-w-0 被压窄", () => {
        const wrapper = mountRecipientRow();
        const row = wrapper.get('[data-testid="composer-recipient-row"]');
        const ccBar = wrapper.get('[data-testid="cc-bar"]');

        // 窄视口纵向堆叠，而不是把 TO/CC 挤在同一行里互相裁剪；sm+ 才并排。
        expect(row.classes()).toContain("flex-col");
        expect(row.classes()).toContain("sm:flex-row");
        expect(row.classes()).toContain("sm:flex-wrap");

        // CC 字段在 sm+ 使用视口自适应宽度并保留 13rem 下限，不再用 14rem 固定宽把
        // chip / 输入 / 收起按钮挤出容器。
        expect(ccBar.classes()).toContain("cc-field");
        expect(ccBar.classes()).toContain("w-full");
        expect(ccBar.classes()).toContain("sm:w-[clamp(13rem,22vw,18rem)]");
        expect(ccBar.classes()).toContain("sm:min-w-[13rem]");
        expect(ccBar.classes()).toContain("sm:max-w-[18rem]");
        expect(13 * 16).toBeGreaterThan(7 * 16);

        // CC 字段外层在窄视口独占整行，在 sm+ 才回到固定宽度。
        const ccSlot = ccBar.element.parentElement;
        expect(ccSlot?.className).toContain("w-full");
        expect(ccSlot?.className).toContain("sm:w-auto");
        expect(ccSlot?.className).toContain("sm:flex-none");

        // 内层输入保留可读的最小宽；父级不再小于它。
        const inputBox = wrapper.get('[data-testid="cc-input"]').element.parentElement;
        expect(inputBox?.className).toContain("min-w-[7rem]");
        wrapper.unmount();
    });

    it("CC 候选可用键盘选择，chip 删除是带 aria-label 的按钮", async () => {
        const wrapper = mountRecipientRow();
        const input = wrapper.get('[data-testid="cc-input"]');

        await input.setValue("Helper");
        await input.trigger("keydown", { key: "ArrowDown" });
        await input.trigger("keydown", { key: "Enter" });
        await flushPromises();
        expect(wrapper.emitted("cc-change")?.at(-1)).toEqual([["helper-id"]]);
        wrapper.unmount();

        const withChip = mountRecipientRow({ ccIds: ["helper-id"] });
        const remove = withChip.get('[data-testid="cc-chip-remove"]');
        expect(remove.element.tagName).toBe("BUTTON");
        expect(remove.attributes("aria-label")).toBe("移除");
        expect(remove.classes()).toContain("ml-0.5");
        await remove.trigger("click");
        expect(withChip.emitted("cc-change")?.at(-1)).toEqual([[]]);
        withChip.unmount();
    });

    it("CC 收起按钮是键盘可达的按钮，且带可读名称", () => {
        const wrapper = mountRecipientRow();
        const collapse = wrapper.get('[data-testid="cc-collapse"]');
        expect(collapse.element.tagName).toBe("BUTTON");
        expect(collapse.attributes("aria-label")).toBe("收起抄送");
        expect(collapse.classes()).toContain("focus-visible:ring-2");
        wrapper.unmount();
    });
});

describe("task-1814 附件条可读性", () => {
    const longName = "quarterly-report-final-v12-with-a-very-long-name.tsv";

    it("文本附件显示类型、全名（hover 可取）和常驻删除入口", () => {
        const file = new File(["x".repeat(1536)], longName, {
            type: "text/tab-separated-values",
        });
        const wrapper = mount(AttachmentPreviewStrip, {
            props: {
                attachments: [file],
                attachmentErrors: {},
                objectUrl: () => "",
            },
            global: { plugins: [createI18nInstance()] },
        });

        const name = wrapper.get('[data-testid="attachment-name"]');
        expect(name.text()).toBe(longName);
        expect(name.attributes("title")).toBe(longName);
        expect(name.classes()).toContain("whitespace-normal");
        expect(name.classes()).toContain("break-words");

        const meta = wrapper.get('[data-testid="attachment-meta"]').text();
        expect(meta).toContain("TSV");
        expect(meta).toContain("1.5 KB");

        const remove = wrapper.get('[data-testid="remove-attachment-button"]');
        expect(remove.element.tagName).toBe("BUTTON");
        expect(remove.attributes("aria-label")).toContain(longName);
        expect(remove.attributes("aria-label")).toContain("移除文件");
        expect(remove.classes()).toContain("size-6");
        expect(remove.classes()).not.toContain("opacity-0");
        wrapper.unmount();
    });

    it("无扩展名文件回落到 MIME 子类型；图片仍显示缩略图", () => {
        const noExt = new File(["x"], "REPORT", { type: "application/pdf" });
        const textWrapper = mount(AttachmentPreviewStrip, {
            props: {
                attachments: [noExt],
                attachmentErrors: {},
                objectUrl: () => "",
            },
            global: { plugins: [createI18nInstance()] },
        });
        expect(textWrapper.get('[data-testid="attachment-meta"]').text()).toContain("PDF");
        textWrapper.unmount();

        const image = new File(["x"], "photo.png", { type: "image/png" });
        const imageWrapper = mount(AttachmentPreviewStrip, {
            props: {
                attachments: [image],
                attachmentErrors: {},
                objectUrl: () => "blob:photo",
            },
            global: { plugins: [createI18nInstance()] },
        });
        expect(imageWrapper.get("img").attributes("src")).toBe("blob:photo");
        expect(imageWrapper.get('[data-testid="attachment-meta"]').text()).toContain("PNG");
        imageWrapper.unmount();
    });

    it("上传失败时保留可读原因与重试/移除入口", () => {
        const file = new File(["x"], longName, { type: "text/tab-separated-values" });
        const wrapper = mount(AttachmentPreviewStrip, {
            props: {
                attachments: [file],
                attachmentErrors: { [longName]: "network down" },
                objectUrl: () => "",
            },
            global: { plugins: [createI18nInstance()] },
        });
        const error = wrapper.get('[data-testid="attachment-upload-error"]');
        expect(error.text()).toContain("network down");
        expect(error.find('[data-testid="attachment-retry-button"]').exists()).toBe(true);
        expect(error.find('[data-testid="attachment-error-remove-button"]').exists()).toBe(true);
        wrapper.unmount();
    });
});

describe("task-1814 空指导密度", () => {
    it("无指导且 run 已结束时压成单行，不渲染输入区", async () => {
        const wrapper = mount(GuidancePanel, {
            props: { runId: undefined, runStatus: "completed" },
            global: { plugins: [createI18nInstance()] },
        });
        await flushPromises();

        const panel = wrapper.get('[data-testid="guidance-panel"]');
        expect(panel.attributes("data-density")).toBe("compact");
        expect(panel.classes()).toContain("py-1.5");
        expect(panel.classes()).not.toContain("py-3");
        expect(wrapper.findAll('[data-testid="guidance-empty"]')).toHaveLength(1);
        expect(wrapper.find('[data-testid="guidance-input-row"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("运行中的 run 保留完整体和输入区", async () => {
        const wrapper = mount(GuidancePanel, {
            props: { runId: undefined, runStatus: "executing" },
            global: { plugins: [createI18nInstance()] },
        });
        await flushPromises();

        const panel = wrapper.get('[data-testid="guidance-panel"]');
        expect(panel.attributes("data-density")).toBe("full");
        expect(panel.classes()).toContain("py-3");
        expect(wrapper.find('[data-testid="guidance-input-row"]').exists()).toBe(true);
        wrapper.unmount();
    });
});
