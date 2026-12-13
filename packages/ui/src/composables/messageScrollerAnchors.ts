/**
 * Message scroller 的**锚点与初始滚动位**：prepend 锚点捕获/恢复、挂起滚动 flush、默认滚动位。
 *
 * 从 `messageScroller.ts` 的控制器体内整段外移：状态提交函数由 ctx 注入，
 * `refs` 由控制器持有，判定与顺序原样搬家。
 */
import type { useMessageScrollerRefs } from "./messageScrollerRefs";
import {
    getContentBottom,
    getElementTop,
    getElementViewportTop,
    getFirstVisibleMessageItem,
    getLastScrollAnchor,
    getMessageScrollerItems,
} from "@/lib/messageScrollerGeometry";
import type { useMessageScrollerCommands } from "./messageScrollerCommands";

interface AnchorsContext {
    refs: ReturnType<typeof useMessageScrollerRefs>;
    commitScrollState: () => void;
    scheduleStateCommit: () => void;
    scheduleVisibilitySync: () => void;
    commands: ReturnType<typeof useMessageScrollerCommands>;
    defaultScrollPosition: string;
}

export function useMessageScrollerAnchors(ctx: AnchorsContext) {
    const refs = ctx.refs;
    const { scheduleStateCommit, scheduleVisibilitySync, commands, defaultScrollPosition } = ctx;
    const { flushPendingScrollToMessage, scrollToElement, scrollToEnd, scrollToStart } = commands;
    const {
        contentRef,
        defaultScrollPositionAppliedRef,
        handledScrollAnchorsRef,
        itemCountRef,
        pendingPrependRef,
        pendingScrollFrameRef,
        prependRestoreRef,
        spacerRef,
        viewportRef,
    } = refs;

    function restorePrependedAnchor() {
        const anchor = prependRestoreRef.value,
            viewport = viewportRef.value;

        if (!anchor || !viewport || !anchor.element.isConnected) {
            // 无有效锚点 ⇒ 本次 prepend 声明已消费，清零避免污染后续 childList 变化。
            pendingPrependRef.value = false;
            return false;
        }

        const nextViewportTop = getElementViewportTop(anchor.element, viewport),
            delta = nextViewportTop - anchor.viewportTop;

        if (Math.abs(delta) <= 0.5) {
            return false;
        }

        viewport.scrollTop += delta;
        anchor.viewportTop = getElementViewportTop(anchor.element, viewport);
        scheduleStateCommit();
        scheduleVisibilitySync();

        return true;
    }

    function capturePrependAnchor() {
        const content = contentRef.value,
            viewport = viewportRef.value;

        if (!content || !viewport) {
            prependRestoreRef.value = null;
            return;
        }

        const anchor = getFirstVisibleMessageItem({
            content,
            spacer: spacerRef.value,
            viewport,
        });

        prependRestoreRef.value = anchor
            ? {
                  element: anchor,
                  viewportTop: getElementViewportTop(anchor, viewport),
              }
            : null;
    }

    function schedulePendingScrollToMessageFlush() {
        if (pendingScrollFrameRef.value !== null) {
            return;
        }

        pendingScrollFrameRef.value = window.requestAnimationFrame(() => {
            pendingScrollFrameRef.value = null;

            if (flushPendingScrollToMessage()) {
                capturePrependAnchor();
            }
        });
    }

    function applyDefaultScrollPosition() {
        if (
            !defaultScrollPosition ||
            defaultScrollPositionAppliedRef.value ||
            itemCountRef.value === 0
        ) {
            return false;
        }

        let handled = false,
            defaultAnchor: HTMLElement | null = null;

        if (defaultScrollPosition === "last-anchor") {
            const content = contentRef.value,
                viewport = viewportRef.value;

            defaultAnchor =
                content && viewport
                    ? getLastScrollAnchor(getMessageScrollerItems(content, spacerRef.value))
                    : null;

            if (!content || !viewport || !defaultAnchor) {
                handled = scrollToEnd({ behavior: "auto" });
            } else {
                const anchorTop = getElementTop(defaultAnchor, viewport),
                    contentBottom = getContentBottom({
                        content,
                        spacer: spacerRef.value,
                        viewport,
                    }),
                    lastTurnFits = contentBottom - anchorTop <= viewport.clientHeight;

                handled = lastTurnFits
                    ? scrollToEnd({ behavior: "auto" })
                    : scrollToElement(
                          defaultAnchor,
                          { align: "start" },
                          { keepPreviousPeek: true },
                      );
            }
        } else {
            handled =
                defaultScrollPosition === "end"
                    ? scrollToEnd({ behavior: "auto" })
                    : scrollToStart({ behavior: "auto" });
        }

        if (!handled) {
            return false;
        }

        if (defaultAnchor) {
            handledScrollAnchorsRef.value.add(defaultAnchor);
        }

        defaultScrollPositionAppliedRef.value = true;

        return true;
    }

    return {
        applyDefaultScrollPosition,
        capturePrependAnchor,
        restorePrependedAnchor,
        schedulePendingScrollToMessageFlush,
    };
}
