import type { TypedTranslate } from "@/i18n/useT";

import { computed, nextTick, ref, type Ref } from "vue";
import { toast } from "vue-sonner";
import {
    canOpenPaneTab,
    isDockTabId,
    type ActiveDockTabs,
    type DockTabId,
    type WorkspaceLayoutState,
} from "../../../../composables/useWorkspaceLayout";
import type { ContainerId } from "../../lib/containers";
import {
    dockTabContainer,
    dockTabCountInContainer,
    firstDockTabInContainer,
    moveDockTabAcrossContainers,
    reorderDockTabs,
    retargetDockTabId,
    shouldCollapseDockAfterTabMove,
} from "../../lib/dockTabMoves";
import { capturePanelScroll, restorePanelScroll } from "../../lib/panelScroll";
import { endDockTabDrag, useDockTabDrag } from "../../composables/useDockTabDrag";
import type { BlankDockTab } from "./useWorkbenchLayoutState";
import { containerOfDockTab } from "./useWorkbenchTabModel";
import { currentWorkbenchTabDragScope } from "./workbenchTabDragScope";

interface WorkbenchTabDragOptions {
    workspaceId: () => string;
    scopeKey: () => string;
    isMobile: () => boolean;
    t: TypedTranslate;
    layout: Ref<WorkspaceLayoutState>;
    blankTabs: Ref<Record<ContainerId, BlankDockTab | null>>;
    activeBlankId: Ref<string | null>;
    revealRightColumn: () => void;
    flushLayout: () => void;
    commitDockTabs: (next: readonly DockTabId[]) => void;
    persistActiveDockTabs: (next: ActiveDockTabs) => void;
}

/* ------------------------------------------------------------------------- *
 * 容器页签重排 / 中栏 ↔ 右栏迁移
 *
 * 顺序与容器归属的唯一真源仍是 `layout.dockTabs`（单 writer）；本块只把 `tab-move` /
 * `tab-transfer` / `tab-drop` 翻译成数组变更并立刻 flush。迁移后源右栏为空沿用
 * `closeDockTab` 的收起语义；活动页签、旧镜像与分片落盘都复用既有入口。
 * ------------------------------------------------------------------------- */
export function useWorkbenchTabDrag(options: WorkbenchTabDragOptions) {
    const dragState = useDockTabDrag();
    const mainDropHover = ref(false);
    const isForeignMainDrag = computed(
        () =>
            dragState.value !== null &&
            dragState.value.container !== "main" &&
            currentWorkbenchTabDragScope() === options.scopeKey(),
    );

    function dragBelongsToCurrentScope(): boolean {
        const dragScope = currentWorkbenchTabDragScope();
        return dragScope.length === 0 || dragScope === options.scopeKey();
    }

    function panelScrollRoot(container: ContainerId): HTMLElement | null {
        const selector =
            container === "right"
                ? '[data-testid="dock-active-panel"]'
                : '[data-testid="workspace-main-active-panel"]';
        return document.querySelector<HTMLElement>(selector);
    }

    /** 键盘 Alt+←/→ 与右键「左移/右移」：只改同容器的相对顺序。 */
    function moveDockTabWithin(payload: { id: string; delta: number }): void {
        if (!isDockTabId(payload.id)) return;
        const id: DockTabId = payload.id;
        const tabs = options.layout.value.dockTabs;
        if (!tabs.includes(id)) return;
        const container = containerOfDockTab(id);
        const siblings = tabs.filter((tab) => containerOfDockTab(tab) === container);
        const index = siblings.indexOf(id);
        const targetIndex = index + payload.delta;
        if (index < 0 || targetIndex < 0 || targetIndex >= siblings.length) return;
        options.commitDockTabs(
            reorderDockTabs(tabs, {
                id,
                targetId: siblings[targetIndex],
                before: payload.delta < 0,
            }),
        );
        options.flushLayout();
    }

    /** 拖拽落下的统一入口：同容器 = 重排，跨容器 = 迁移（可重复 view 时去重并激活）。 */
    async function dropDockTab(payload: {
        id: string;
        targetContainer: ContainerId;
        targetId: string | null;
        before: boolean;
    }): Promise<void> {
        if (!dragBelongsToCurrentScope()) return;
        if (!isDockTabId(payload.id)) return;
        const id: DockTabId = payload.id;
        const tabs = options.layout.value.dockTabs;
        if (!tabs.includes(id)) return;
        const source = containerOfDockTab(id);
        if (source === payload.targetContainer) {
            options.commitDockTabs(
                reorderDockTabs(tabs, {
                    id,
                    targetId: payload.targetId,
                    before: payload.before,
                }),
            );
            options.flushLayout();
            return;
        }
        const projected = retargetDockTabId(id, payload.targetContainer);
        if (projected === null) return;
        const duplicate = tabs.includes(projected);
        if (
            !duplicate &&
            !canOpenPaneTab(
                payload.targetContainer,
                dockTabCountInContainer(tabs, payload.targetContainer),
            )
        ) {
            toast.warning(options.t("workspace.dockTabsFull"));
            return;
        }
        const current: ActiveDockTabs = options.layout.value.activeDockTabs ?? {
            main: null,
            right: null,
        };
        const movingActive = current[source] === id;
        const scrollSnapshot = movingActive ? capturePanelScroll(panelScrollRoot(source)) : [];
        const result = moveDockTabAcrossContainers(tabs, {
            id,
            targetContainer: payload.targetContainer,
            targetId: payload.targetId,
            before: payload.before,
        });
        if (!result) return;
        options.commitDockTabs(result.tabs);
        options.activeBlankId.value = null;
        const next: ActiveDockTabs = { ...current };
        if (current[source] === id) next[source] = firstDockTabInContainer(result.tabs, source);
        next[payload.targetContainer] = result.newId;
        options.persistActiveDockTabs(next);
        if (payload.targetContainer === "right") {
            options.layout.value.dockCollapsed = false;
            options.revealRightColumn();
        }
        if (
            shouldCollapseDockAfterTabMove(
                result.tabs,
                source,
                options.blankTabs.value.right !== null,
            )
        ) {
            options.layout.value.dockCollapsed = true;
            options.layout.value.dockFocus = false;
        }
        options.flushLayout();
        if (movingActive) {
            await nextTick();
            restorePanelScroll(panelScrollRoot(payload.targetContainer), scrollSnapshot);
        }
    }

    /** 键盘 Alt+Shift+←/→、右键菜单与容器体投放：送到「另一个」容器。 */
    function transferDockTab(payload: { id: string }): void {
        if (!isDockTabId(payload.id)) return;
        const target: ContainerId = dockTabContainer(payload.id) === "main" ? "right" : "main";
        void dropDockTab({
            id: payload.id,
            targetContainer: target,
            targetId: null,
            before: false,
        });
    }

    function onMainDragEnter(): void {
        if (isForeignMainDrag.value) mainDropHover.value = true;
    }

    function onMainDragOver(event: DragEvent): void {
        if (!isForeignMainDrag.value) return;
        event.preventDefault();
        if (event.dataTransfer) event.dataTransfer.dropEffect = "move";
    }

    function onMainDragLeave(event: DragEvent): void {
        const target = event.currentTarget as HTMLElement | null;
        if (target && event.relatedTarget instanceof Node && target.contains(event.relatedTarget)) {
            return;
        }
        mainDropHover.value = false;
    }

    function onMainDrop(event: DragEvent): void {
        if (!isForeignMainDrag.value) return;
        event.preventDefault();
        event.stopPropagation();
        const drag = dragState.value;
        mainDropHover.value = false;
        endDockTabDrag();
        if (drag)
            void dropDockTab({
                id: drag.id,
                targetContainer: "main",
                targetId: null,
                before: false,
            });
    }

    return {
        mainDropHover,
        moveDockTabWithin,
        dropDockTab,
        transferDockTab,
        onMainDragEnter,
        onMainDragOver,
        onMainDragLeave,
        onMainDrop,
    };
}
