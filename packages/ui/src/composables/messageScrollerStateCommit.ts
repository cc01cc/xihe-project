/**
 * Message scroller 的**滚动状态提交**：写 DOM 状态属性、跟随模式、提交与帧调度。
 *
 * 从 `messageScroller.ts` 的控制器体内整段外移：`refs` 仍由控制器创建，
 * 这里通过 ctx 注入，判定与顺序原样搬家。
 */
import type { useMessageScrollerRefs } from "./messageScrollerRefs";
import type { MessageScrollerScrollable } from "@/lib/messageScrollerTypes";
import {
    getMessageScrollerScrollable,
    getMessageScrollerVisibilityState,
} from "@/lib/messageScrollerGeometry";
import { useMessageScrollerCommands } from "./messageScrollerCommands";

interface StateCommitContext {
    refs: ReturnType<typeof useMessageScrollerRefs>;
}

export function useMessageScrollerStateCommit(ctx: StateCommitContext) {
    const refs = ctx.refs;
    const {
        autoScrollRef,
        autoscrollingRef,
        contentRef,
        modeRef,
        rootRef,
        scrollEdgeThresholdRef,
        scrollMarginRef,
        scrollPreviousItemPeekRef,
        spacerRef,
        stateFrameRef,
        stateStore,
        viewportRef,
        visibilityFrameRef,
        visibilityStore,
        visibleMessageIdsRef,
    } = refs;

    function writeStateAttributes(state: MessageScrollerScrollable) {
        const root = rootRef.value,
            viewport = viewportRef.value,
            scrollable = [state.start && "start", state.end && "end"].filter(Boolean).join(" "),
            autoScrolling = autoscrollingRef.value;

        for (const element of [root, viewport]) {
            if (!element) {
                continue;
            }

            if (scrollable) {
                element.setAttribute("data-scrollable", scrollable);
            } else {
                element.removeAttribute("data-scrollable");
            }

            element.toggleAttribute("data-autoscrolling", autoScrolling);
        }
    }

    function reconcileFollowMode(scrollable: MessageScrollerScrollable) {
        if (autoScrollRef.value && !scrollable.end && modeRef.value !== "settling-jump") {
            modeRef.value = "following-bottom";
        } else if (
            modeRef.value === "following-bottom" &&
            scrollable.end &&
            !autoscrollingRef.value
        ) {
            modeRef.value = "free-scrolling";
        }
    }

    function commitScrollState() {
        const nextState = getMessageScrollerScrollable({
            content: contentRef.value,
            scrollEdgeThreshold: scrollEdgeThresholdRef.value,
            spacer: spacerRef.value,
            viewport: viewportRef.value,
        });

        reconcileFollowMode(nextState);
        writeStateAttributes(nextState);
        stateStore.value.setSnapshot(nextState);
    }

    function scheduleStateCommit() {
        if (stateFrameRef.value !== null) {
            return;
        }

        stateFrameRef.value = window.requestAnimationFrame(() => {
            stateFrameRef.value = null;
            commitScrollState();
        });
    }

    function scheduleVisibilitySync() {
        if (!visibilityStore.value.hasListeners()) {
            return;
        }

        if (visibilityFrameRef.value !== null) {
            return;
        }

        visibilityFrameRef.value = window.requestAnimationFrame(() => {
            visibilityFrameRef.value = null;

            if (!visibilityStore.value.hasListeners()) {
                return;
            }

            visibilityStore.value.setSnapshot(
                getMessageScrollerVisibilityState({
                    content: contentRef.value,
                    scrollMargin: scrollMarginRef.value,
                    scrollPreviousItemPeek: scrollPreviousItemPeekRef.value,
                    spacer: spacerRef.value,
                    viewport: viewportRef.value,
                    visibleMessageIds: visibleMessageIdsRef.value,
                }),
            );
        });
    }

    const commands = useMessageScrollerCommands({
        refs,
        commitScrollState,
        scheduleStateCommit,
        scheduleVisibilitySync,
    });

    return {
        commands,
        commitScrollState,
        reconcileFollowMode,
        scheduleStateCommit,
        scheduleVisibilitySync,
        writeStateAttributes,
    };
}
