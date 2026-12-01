import { ref } from "vue";

/**
 * 页签拖拽的作用域旁路。
 *
 * 现有 `useDockTabDrag` 只记页签与源容器，属于共享 composable，不在本卡写域内。主区/右栏的
 * 会话边界放在工作台层单独登记：`WorkspaceContainerTabs` 在 dragstart 写入当前 scope，
 * `useWorkbenchTabDrag` 在落点/键盘迁移前读取并拒绝不同 scope 的拖拽。
 */
const dragScopeKey = ref("");

export function beginWorkbenchTabDragScope(scopeKey: string): void {
    dragScopeKey.value = scopeKey;
}

export function currentWorkbenchTabDragScope(): string {
    return dragScopeKey.value;
}

export function useWorkbenchTabDragScope() {
    return dragScopeKey;
}

export function endWorkbenchTabDragScope(): void {
    dragScopeKey.value = "";
}
