import { ref } from "vue";
import type { ContainerId } from "../lib/containers";

/**
 * task-1527：中栏 ↔ 右栏**两个页签行之间**的 HTML5 拖拽桥。
 *
 * <p>两个 `WorkspaceContainerTabs` 是同一文档里的兄弟实例，`dataTransfer` 在 `dragover`
 * 阶段只能读到类型、读不到载荷 ⇒ 「源容器是谁」用这份模块级响应式状态共享。拖拽结束/落下
 * 都清空它，避免页面里残留一次 drag 的幽灵高亮。</p>
 */
export interface DockTabDragState {
    readonly id: string;
    readonly container: ContainerId;
    readonly label: string;
}

const dragState = ref<DockTabDragState | null>(null);

/** 跨容器拖拽建议携带的自定义 MIME（同容器重排也用它占位，保证 `types` 可判）。 */
export const DOCK_TAB_DRAG_MIME = "application/x-xh-dock-tab";

export function beginDockTabDrag(state: DockTabDragState): void {
    dragState.value = state;
}

export function endDockTabDrag(): void {
    dragState.value = null;
}

export function currentDockTabDrag(): DockTabDragState | null {
    return dragState.value;
}

export function useDockTabDrag() {
    return dragState;
}
