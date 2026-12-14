import type { RuntimeTranslate } from "@/i18n/useT";

import type { Ref } from "vue";
import type { ContainerId } from "../../lib/containers";
import { paneTabContainer } from "../../lib/panelTabs";
import type { BlankDockTab } from "./useWorkbenchLayoutState";
import type { DockTabId, WorkspaceLayoutState } from "../../../../composables/useWorkspaceLayout";
import type { WorkTabId } from "../../lib/workTabs";
import type { workspaceTabBarState } from "../workspaceTabBarContext";

export interface WorkbenchTabOptions {
    workspaceId: () => string;
    sessionId: () => string | null;
    isMobile: () => boolean;
    activeFileName: () => string | null;
    t: RuntimeTranslate;
    layout: Ref<WorkspaceLayoutState>;
    blankTabs: Ref<Record<ContainerId, BlankDockTab | null>>;
    activeBlankId: Ref<string | null>;
    dockOpen: Ref<boolean>;
    activeDockTab: Ref<string | null>;
    containerMode: Ref<"desktop" | "single">;
    mainVisible: Ref<boolean>;
    rightVisible: Ref<boolean>;
    revealRightColumn: () => void;
    collapseDock: () => void;
    clearBlankTab: (container: ContainerId) => boolean;
    flushLayout: () => void;
}

/**
 * 页签的容器归属：pane id 自带容器，裸 8 值恒右栏 —— 与 `lib/containers.ts#containerOf`
 * 同一口径（只在「按哪一栏的额度记账 / 写哪一栏的激活态」两处需要它）。
 */
export function containerOfDockTab(id: DockTabId): ContainerId {
    return paneTabContainer(id) ?? "right";
}

/** 会话栏里同时容纳路由页签（`session:*`）与 dock 页签。 */
export type ScopedMainTabId = WorkTabId | DockTabId;
export type SessionRouteTabId = Extract<WorkTabId, `session:${string}`>;

/** 会话作用域与布局投影的读写面（由 `useWorkbenchTabModel` 的会话段提供）。 */
export interface WorkbenchTabScope {
    tabBarContext: ReturnType<typeof workspaceTabBarState>;
    scopedMainTabs: Ref<ScopedMainTabId[]>;
    scopedActiveMainTab: Ref<DockTabId | null>;
    scopedRightTabs: Ref<DockTabId[]>;
    scopedActiveRightTab: Ref<DockTabId | null>;
    routeTabsFrom: (tabs: readonly ScopedMainTabId[]) => SessionRouteTabId[];
    mainDockTabIds: () => DockTabId[];
    commitDockTabs: (nextDockTabs: readonly DockTabId[]) => void;
}
