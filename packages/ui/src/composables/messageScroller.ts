import { onUnmounted, watch } from "vue";
import {
    DEFAULT_SCROLL_EDGE_THRESHOLD,
    DEFAULT_SCROLL_MARGIN,
    DEFAULT_SCROLL_PREVIOUS_ITEM_PEEK,
    EMPTY_MESSAGE_SCROLLER_VISIBILITY_STATE,
    type MessageScrollerContextValue,
    type MessageScrollerProviderProps,
    type MessageScrollerRegisterMessage,
} from "@/lib/messageScrollerTypes";
import {
    getMessageScrollerItems,
    getNewScrollAnchor,
    getUnanchoredScrollAnchor,
    hasMultipleNewScrollAnchors,
} from "@/lib/messageScrollerGeometry";
import { useMessageScrollerRefs } from "./messageScrollerRefs";

import { disposeMessageScrollerFrames } from "./messageScrollerCleanup";
import { useMessageScrollerStateCommit } from "./messageScrollerStateCommit";
import { useMessageScrollerAnchors } from "./messageScrollerAnchors";

export {
    MessageScrollerContextKey,
    MessageScrollerItemContextKey,
    provideMessageScrollerContext,
    provideMessageScrollerItemContext,
    useMessageScroller,
    useMessageScrollerContext,
    useMessageScrollerItemContext,
    useMessageScrollerScrollable,
    useMessageScrollerVisibility,
} from "./messageScrollerVisibility";

/** 控制器选项 = Provider props + 投影声明；projectedItemCount 用 getter 读最新值。 */
export interface MessageScrollerControllerOptions extends MessageScrollerProviderProps {
    /** 投影声明：内容 DOM 所投影的底层完整条目数；undefined = 不是投影。 */
    projectedItemCount?: () => number | undefined;
}

export function useMessageScrollerController({
    autoScroll = false,
    defaultScrollPosition = "end",
    scrollEdgeThreshold = DEFAULT_SCROLL_EDGE_THRESHOLD,
    scrollPreviousItemPeek = DEFAULT_SCROLL_PREVIOUS_ITEM_PEEK,
    scrollMargin = DEFAULT_SCROLL_MARGIN,
    projectedItemCount,
}: MessageScrollerControllerOptions) {
    const refs = useMessageScrollerRefs({
        autoScroll,
        scrollEdgeThreshold,
        scrollMargin,
        scrollPreviousItemPeek,
    });

    const {
        streamingTurnRef,
        autoScrollRef,
        autoscrollingTimeoutRef,
        contentRef,
        defaultScrollPositionAppliedRef,
        firstItemRef,
        itemCountRef,
        messageElementsRef,
        modeRef,
        pendingScrollFrameRef,
        pendingScrollToMessageRef,
        preserveScrollOnPrependRef,
        pendingPrependRef,
        rootRef,
        scrollMarginRef,
        scrollPreviousItemPeekRef,
        spacerRef,
        stateFrameRef,
        stateStore,
        viewportRef,
        visibilityFrameRef,
        visibilityObserverRef,
        visibilityStore,
        visibleMessageIdsRef,
        handledScrollAnchorsRef,
    } = refs;

    const previousDefaultScrollPositionRef = { current: defaultScrollPosition };

    /** 上一次看到的"底层完整条目数"（见 `handleContentChange` 的投影判定）。 */
    const previousProjectedCountRef = { current: undefined as number | undefined };

    if (previousDefaultScrollPositionRef.current !== defaultScrollPosition) {
        previousDefaultScrollPositionRef.current = defaultScrollPosition;
        defaultScrollPositionAppliedRef.value = false;
    }

    const {
        commitScrollState,
        scheduleStateCommit,
        scheduleVisibilitySync,
        writeStateAttributes,
        commands,
    } = useMessageScrollerStateCommit({ refs });

    const {
        applyDefaultScrollPosition,
        capturePrependAnchor,
        restorePrependedAnchor,
        schedulePendingScrollToMessageFlush,
    } = useMessageScrollerAnchors({
        refs,
        commitScrollState,
        scheduleStateCommit,
        scheduleVisibilitySync,
        commands,
        defaultScrollPosition,
    });

    const {
        flushPendingScrollToMessage,
        reanchorToAnchoredMessage,
        scrollToElement,
        scrollToEnd,
        scrollToMessage,
        scrollToStart,
    } = commands;
    function handleContentChange() {
        const content = contentRef.value;

        if (!content) {
            return;
        }

        // 只统计真正的消息行：MessageList 顶部还有「加载更早」按钮、截断提示、窗口占位等
        // 兄弟节点；把它们算进 items 会让 prepend 检测失效（首个 child 永远是按钮 ⇒
        // previousFirstItemIndex 恒为 0 ⇒ didPrepend=false，provider 改用 getNewScrollAnchor
        // 把列表滚到某条消息，实测中间位置 prepend 会直接跳底 4k px）。
        const items = getMessageScrollerItems(content, spacerRef.value).filter(
                (item) => item.dataset.messageId,
            ),
            previousItemCount = itemCountRef.value,
            previousFirstItem = firstItemRef.value,
            /** 用数据层 sourceItemCount 区分窗口换页与真正的新消息。 */
            projectedCount = projectedItemCount?.(),
            previousProjectedCount = previousProjectedCountRef.current,
            projectionOnly =
                projectedCount !== undefined &&
                previousProjectedCount !== undefined &&
                projectedCount === previousProjectedCount;

        previousProjectedCountRef.current = projectedCount;
        itemCountRef.value = items.length;
        firstItemRef.value = items[0] ?? null;

        const reconcileScrollPosition = () => {
            if (flushPendingScrollToMessage()) {
                return;
            }

            // 换页不改滚动位置：不调 scrollToEnd，避免换页 ↔ 贴底闭环自激。
            if (projectionOnly) {
                commitScrollState();
                scheduleVisibilitySync();
                return;
            }

            if (previousItemCount === 0) {
                if (applyDefaultScrollPosition()) {
                    return;
                }

                if (items.length > 0 && autoScrollRef.value && scrollToEnd({ behavior: "auto" })) {
                    return;
                }

                commitScrollState();
                scheduleVisibilitySync();
                return;
            }

            const previousFirstItemIndex = previousFirstItem
                    ? items.indexOf(previousFirstItem)
                    : -1,
                didPrepend =
                    preserveScrollOnPrependRef.value &&
                    (previousFirstItemIndex > 0 || pendingPrependRef.value === true);
            if (didPrepend) {
                // **消费即清** —— 标志只对「下一帧内容变化」有效。
                // 不清的话，一次 prepend 之后每次 childList 变化都会被判成 prepend，
                // 走 restorePrependedAnchor() ⇒ 新消息到达时的贴底跟随被截断。
                pendingPrependRef.value = false;
                restorePrependedAnchor();
                return;
            }

            if (items.length > previousItemCount) {
                const anchor = getNewScrollAnchor(items, previousItemCount);

                if (anchor) {
                    if (
                        autoScrollRef.value &&
                        modeRef.value === "following-bottom" &&
                        hasMultipleNewScrollAnchors(items, previousItemCount)
                    ) {
                        scrollToEnd({ behavior: "auto" });
                        return;
                    }

                    scrollToElement(anchor, { align: "start" }, { keepPreviousPeek: true });
                    handledScrollAnchorsRef.value.add(anchor);
                    return;
                }

                const activeTurnAnchor = streamingTurnRef.value,
                    latestNewMessage = items[items.length - 1];

                if (
                    autoScrollRef.value &&
                    modeRef.value === "anchored-to-message" &&
                    activeTurnAnchor?.dataset.scrollAnchor === "true" &&
                    activeTurnAnchor.isConnected &&
                    latestNewMessage
                ) {
                    scrollToElement(
                        latestNewMessage,
                        { align: "start" },
                        { keepPreviousPeek: true },
                    );
                    return;
                }
            }

            if (items.length === previousItemCount) {
                const anchor = getUnanchoredScrollAnchor(items, handledScrollAnchorsRef.value);

                if (anchor) {
                    scrollToElement(anchor, { align: "start" }, { keepPreviousPeek: true });
                    handledScrollAnchorsRef.value.add(anchor);
                    return;
                }
            }

            if (modeRef.value === "following-bottom" && autoScrollRef.value) {
                scrollToEnd({ behavior: "auto" });
            } else {
                commitScrollState();
                scheduleVisibilitySync();
            }
        };

        reconcileScrollPosition();
        capturePrependAnchor();
    }

    function handleResize() {
        if (modeRef.value === "following-bottom" && autoScrollRef.value) {
            scrollToEnd({ behavior: "auto" });
            return;
        }

        if (reanchorToAnchoredMessage()) {
            return;
        }

        scheduleStateCommit();
        scheduleVisibilitySync();
    }

    function observeVisibility() {
        const viewport = viewportRef.value;

        if (!viewport || !visibilityStore.value.hasListeners()) {
            return;
        }

        if (typeof IntersectionObserver === "undefined") {
            scheduleVisibilitySync();
            return;
        }

        if (!visibilityObserverRef.value) {
            visibilityObserverRef.value = new IntersectionObserver(
                (entries) => {
                    for (const entry of entries) {
                        const messageId = (entry.target as HTMLElement).dataset.messageId;

                        if (!messageId) {
                            continue;
                        }

                        if (entry.isIntersecting) {
                            visibleMessageIdsRef.value.add(messageId);
                        } else {
                            visibleMessageIdsRef.value.delete(messageId);
                        }
                    }

                    scheduleVisibilitySync();
                },
                {
                    root: viewport,
                    rootMargin: `${-(
                        scrollMarginRef.value + scrollPreviousItemPeekRef.value
                    )}px 0px 0px 0px`,
                    threshold: [0, 0.01, 0.5, 1],
                },
            );
        }

        messageElementsRef.value.forEach((element) => {
            visibilityObserverRef.value?.observe(element);
        });
        scheduleVisibilitySync();
    }

    function unobserveVisibility() {
        if (visibilityFrameRef.value !== null) {
            window.cancelAnimationFrame(visibilityFrameRef.value);
            visibilityFrameRef.value = null;
        }

        visibilityObserverRef.value?.disconnect();
        visibilityObserverRef.value = null;
        visibleMessageIdsRef.value.clear();
        visibilityStore.value.setSnapshot(EMPTY_MESSAGE_SCROLLER_VISIBILITY_STATE);
    }

    const registerMessage: MessageScrollerRegisterMessage = (
        messageId,
        element,
        removedElement,
    ) => {
        if (element) {
            messageElementsRef.value.set(messageId, element);
            visibilityObserverRef.value?.observe(element);
            scheduleVisibilitySync();

            if (pendingScrollToMessageRef.value?.messageId === messageId) {
                schedulePendingScrollToMessageFlush();
            }

            return;
        }

        if (removedElement && messageElementsRef.value.get(messageId) === removedElement) {
            messageElementsRef.value.delete(messageId);
            visibleMessageIdsRef.value.delete(messageId);
            visibilityObserverRef.value?.unobserve(removedElement);
            scheduleVisibilitySync();
        }
    };

    function userScrollIntent() {
        if (
            modeRef.value === "following-bottom" ||
            modeRef.value === "anchored-to-message" ||
            modeRef.value === "settling-jump"
        ) {
            streamingTurnRef.value = null;
            modeRef.value = "free-scrolling";
        }
    }

    function mirrorStateAttributes() {
        writeStateAttributes(stateStore.value.getSnapshot());
    }

    function setRootElement(element: HTMLDivElement | null) {
        rootRef.value = element;

        if (element) {
            mirrorStateAttributes();
        }
    }

    function setViewportElement(element: HTMLDivElement | null) {
        viewportRef.value = element;

        if (element) {
            mirrorStateAttributes();
        }
    }

    function setContentElement(element: HTMLDivElement | null) {
        contentRef.value = element;
    }

    function setSpacerElement(element: HTMLDivElement | null) {
        spacerRef.value = element;
    }

    function syncAfterScroll() {
        commitScrollState();
        scheduleVisibilitySync();
        capturePrependAnchor();
    }

    const context: MessageScrollerContextValue = {
        handleContentChange,
        handleResize,
        observeVisibility,
        preserveScrollOnPrependRef: preserveScrollOnPrependRef as unknown as { current: boolean },
        setPendingPrepend: (value: boolean) => {
            pendingPrependRef.value = value;
        },
        /** 只读观测标志（测试与诊断用，不开放写）。 */
        getPendingPrepend: () => pendingPrependRef.value,
        scrollToEnd,
        scrollToMessage,
        scrollToStart,
        setContentElement,
        setRootElement,
        setSpacerElement,
        setViewportElement,
        stateStore: stateStore.value,
        syncAfterScroll,
        unobserveVisibility,
        userScrollIntent,
        viewportRef: viewportRef as unknown as { current: HTMLDivElement | null },
        visibilityStore: visibilityStore.value,
    };

    watch(
        [() => autoScroll, () => defaultScrollPosition],
        () => {
            applyDefaultScrollPosition();
        },
        { flush: "post" },
    );

    onUnmounted(() => {
        disposeMessageScrollerFrames({
            stateFrameRef,
            visibilityFrameRef,
            autoscrollingTimeoutRef,
            pendingScrollFrameRef,
            visibilityObserverRef,
        });
    });

    return {
        context,
        registerMessage,
    };
}
