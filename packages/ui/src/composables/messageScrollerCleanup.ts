import type { Ref } from "vue";

/** 取消消息滚动器的所有帧/定时器并断开可见性观察器。 */
export function disposeMessageScrollerFrames(refs: {
    stateFrameRef: Ref<number | null>;
    visibilityFrameRef: Ref<number | null>;
    autoscrollingTimeoutRef: Ref<number | null>;
    pendingScrollFrameRef: Ref<number | null>;
    visibilityObserverRef: Ref<IntersectionObserver | null>;
}): void {
    if (refs.stateFrameRef.value !== null) {
        window.cancelAnimationFrame(refs.stateFrameRef.value);
        refs.stateFrameRef.value = null;
    }
    if (refs.visibilityFrameRef.value !== null) {
        window.cancelAnimationFrame(refs.visibilityFrameRef.value);
        refs.visibilityFrameRef.value = null;
    }
    if (refs.autoscrollingTimeoutRef.value !== null) {
        window.clearTimeout(refs.autoscrollingTimeoutRef.value);
        refs.autoscrollingTimeoutRef.value = null;
    }
    if (refs.pendingScrollFrameRef.value !== null) {
        window.cancelAnimationFrame(refs.pendingScrollFrameRef.value);
        refs.pendingScrollFrameRef.value = null;
    }
    refs.visibilityObserverRef.value?.disconnect();
    refs.visibilityObserverRef.value = null;
}
