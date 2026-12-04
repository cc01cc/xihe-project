import { onBeforeUnmount, ref, watch, type Ref } from "vue";
import { useUserLayoutState } from "../../../composables/useUserLayout";

/**
 * task-1511：成员页左树的宽度状态（拖拽 / 键盘 / 双击复位 / 本地记忆）。
 *
 * 持久面：task-1867 起走 CP `user_layout_preferences.orgTreeWidth`；旧浏览器键
 * 只在登出时清除，不再读回。
 *
 * 边界：像素区间 [240, 520]，且不超过容器宽 40%。两条同时生效，
 * 取更紧的一条；`<1024` 走上下堆叠，不渲染分隔条，也不应用该宽度。
 */
export const ORG_TREE_MIN_WIDTH = 240;
export const ORG_TREE_MAX_WIDTH = 520;
export const ORG_TREE_DEFAULT_WIDTH = 300;
export const ORG_TREE_MAX_RATIO = 0.4;
export const ORG_TREE_KEYBOARD_STEP = 16;

/** 按像素区间与容器比例双重夹取；容器未测量（0）时只按像素区间。 */
export function clampOrgTreeWidth(width: number, containerWidth: number): number {
    const rounded = Number.isFinite(width) ? Math.round(width) : ORG_TREE_DEFAULT_WIDTH;
    const ratioCap =
        Number.isFinite(containerWidth) && containerWidth > 0
            ? Math.floor(containerWidth * ORG_TREE_MAX_RATIO)
            : ORG_TREE_MAX_WIDTH;
    return Math.max(ORG_TREE_MIN_WIDTH, Math.min(ORG_TREE_MAX_WIDTH, ratioCap, rounded));
}

export interface OrgTreeWidthOptions {
    /** 分隔条所在行（aside + gap + main），用于比例上限与鼠标位置换算。 */
    containerRef: Ref<HTMLElement | null>;
}

export function useOrgTreeWidth(options: OrgTreeWidthOptions) {
    const width = ref(ORG_TREE_DEFAULT_WIDTH);
    const containerWidth = ref(0);
    const dragging = ref(false);
    const layout = useUserLayoutState({ scope: () => ({ kind: "global" }) });
    watch(
        () => layout.values.value?.orgTreeWidth,
        (stored) => {
            if (typeof stored === "number") apply(stored);
        },
        { immediate: true },
    );

    const ratioMax = () =>
        containerWidth.value > 0
            ? Math.min(ORG_TREE_MAX_WIDTH, Math.floor(containerWidth.value * ORG_TREE_MAX_RATIO))
            : ORG_TREE_MAX_WIDTH;

    const maxWidth = ref(ORG_TREE_MAX_WIDTH);
    function refreshBounds(): void {
        containerWidth.value = options.containerRef.value?.clientWidth ?? 0;
        maxWidth.value = ratioMax();
        width.value = clampOrgTreeWidth(width.value, containerWidth.value);
    }

    function apply(next: number): void {
        width.value = clampOrgTreeWidth(next, containerWidth.value);
    }

    function persist(): void {
        void layout.commit({ expectedRevision: layout.revision.value, orgTreeWidth: width.value });
    }

    let resizeObserver: ResizeObserver | null = null;
    function attach(): void {
        refreshBounds();
        if (typeof ResizeObserver === "undefined") return;
        resizeObserver = new ResizeObserver(() => refreshBounds());
        if (options.containerRef.value) resizeObserver.observe(options.containerRef.value);
    }

    onBeforeUnmount(() => {
        resizeObserver?.disconnect();
        resizeObserver = null;
    });

    let startX = 0;
    let startWidth = ORG_TREE_DEFAULT_WIDTH;
    let activePointer: number | null = null;

    function onPointerDown(event: PointerEvent): void {
        if (event.button !== 0) return;
        const target = event.currentTarget as HTMLElement | null;
        if (!target) return;
        dragging.value = true;
        startX = event.clientX;
        startWidth = width.value;
        activePointer = event.pointerId;
        target.setPointerCapture?.(event.pointerId);
        event.preventDefault();
    }

    function onPointerMove(event: PointerEvent): void {
        if (!dragging.value) return;
        apply(startWidth + (event.clientX - startX));
    }

    function onPointerUp(event: PointerEvent): void {
        if (!dragging.value) return;
        dragging.value = false;
        const target = event.currentTarget as HTMLElement | null;
        if (activePointer !== null) target?.releasePointerCapture?.(activePointer);
        activePointer = null;
        persist();
    }

    /** ←/→ 步进 16px；Home 到下限；End 到上限（像素与 40% 取更紧者）。 */
    function onKeydown(event: KeyboardEvent): void {
        if (event.key === "ArrowLeft") apply(width.value - ORG_TREE_KEYBOARD_STEP);
        else if (event.key === "ArrowRight") apply(width.value + ORG_TREE_KEYBOARD_STEP);
        else if (event.key === "Home") apply(ORG_TREE_MIN_WIDTH);
        else if (event.key === "End") apply(maxWidth.value);
        else return;
        event.preventDefault();
        persist();
    }

    function onDoubleClick(): void {
        apply(ORG_TREE_DEFAULT_WIDTH);
        persist();
    }

    return {
        width,
        maxWidth,
        dragging,
        refreshBounds,
        attach,
        onPointerDown,
        onPointerMove,
        onPointerUp,
        onKeydown,
        onDoubleClick,
    };
}
