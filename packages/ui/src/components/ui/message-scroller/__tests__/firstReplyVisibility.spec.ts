import { defineComponent, h } from "vue";
import { mount } from "@vue/test-utils";
import { afterEach, describe, expect, it, vi } from "vitest";
import { useMessageScrollerController } from "@/composables/messageScroller";

function createRect(top: number, height: number): DOMRect {
    return {
        x: 0,
        y: top,
        top,
        right: 320,
        bottom: top + height,
        left: 0,
        width: 320,
        height,
        toJSON: () => ({}),
    };
}

function createScrollerDom() {
    const viewport = document.createElement("div"),
        content = document.createElement("div"),
        spacer = document.createElement("div");

    Object.defineProperties(viewport, {
        clientHeight: { configurable: true, value: 100 },
        scrollHeight: { configurable: true, value: 500 },
    });
    viewport.getBoundingClientRect = () => createRect(0, 100);
    viewport.scrollTo = ((options: ScrollToOptions | number) => {
        viewport.scrollTop =
            typeof options === "number" ? options : (options.top ?? viewport.scrollTop);
    }) as typeof viewport.scrollTo;

    spacer.dataset.messageScrollerSpacer = "";
    content.dataset.slot = "message-scroller-content";
    content.append(spacer);
    content.getBoundingClientRect = () => createRect(0, 500);

    document.body.append(viewport, content);

    function appendMessage(messageId: string, top: number, height: number, scrollAnchor = false) {
        const item = document.createElement("div");
        item.dataset.messageId = messageId;
        item.dataset.scrollAnchor = String(scrollAnchor);
        item.dataset.slot = "message-scroller-item";
        item.getBoundingClientRect = () => createRect(top - viewport.scrollTop, height);
        spacer.before(item);
        return item;
    }

    return {
        viewport,
        content,
        spacer,
        appendMessage,
        dispose() {
            viewport.remove();
            content.remove();
        },
    };
}

function intersectsViewport(item: HTMLElement, viewport: HTMLElement): boolean {
    const itemRect = item.getBoundingClientRect(),
        viewportRect = viewport.getBoundingClientRect();

    return itemRect.bottom > viewportRect.top && itemRect.top < viewportRect.bottom;
}

function mountController() {
    let context: ReturnType<typeof useMessageScrollerController>["context"] | null = null;
    const wrapper = mount(
        defineComponent({
            setup() {
                context = useMessageScrollerController({
                    autoScroll: true,
                    defaultScrollPosition: "last-anchor",
                }).context;

                return () => h("div");
            },
        }),
    );

    return {
        context: context!,
        unmount: () => wrapper.unmount(),
    };
}

describe("首答可视性（task-1983）", () => {
    afterEach(() => {
        vi.clearAllTimers();
    });

    it("保留新回合锚点后，将追加的 assistant 消息带入视口", () => {
        const dom = createScrollerDom(),
            controller = mountController();

        controller.context.setContentElement(dom.content);
        controller.context.setSpacerElement(dom.spacer);
        controller.context.setViewportElement(dom.viewport);

        try {
            dom.appendMessage("user-1", 120, 140, true);
            controller.context.handleContentChange();

            const firstReply = dom.appendMessage("assistant-1", 300, 80);
            controller.context.handleContentChange();

            expect(intersectsViewport(firstReply, dom.viewport)).toBe(true);
            const replyScrollTop = dom.viewport.scrollTop;

            controller.context.handleContentChange();

            expect(dom.viewport.scrollTop).toBe(replyScrollTop);
            expect(intersectsViewport(firstReply, dom.viewport)).toBe(true);
        } finally {
            controller.unmount();
            dom.dispose();
        }
    });

    it("用户离开新回合后，不因 assistant 消息追加而改变阅读位置", () => {
        const dom = createScrollerDom(),
            controller = mountController();

        controller.context.setContentElement(dom.content);
        controller.context.setSpacerElement(dom.spacer);
        controller.context.setViewportElement(dom.viewport);

        try {
            dom.appendMessage("user-1", 120, 140, true);
            controller.context.handleContentChange();

            dom.viewport.scrollTop = 10;
            controller.context.userScrollIntent();
            const readerPosition = dom.viewport.scrollTop;

            dom.appendMessage("assistant-1", 300, 80);
            controller.context.handleContentChange();

            expect(dom.viewport.scrollTop).toBe(readerPosition);
        } finally {
            controller.unmount();
            dom.dispose();
        }
    });
});
