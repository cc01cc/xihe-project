import type { RuntimeTranslate } from "@/i18n/useT";

import { computed } from "vue";
import type { ContainerId } from "../../lib/containers";
import { AUDIT_PANEL_VIEW, SESSION_CONFIG_VIEW, isPaneView, paneTabId } from "../../lib/panelTabs";
import {
    DOCK_TAB_IDS,
    isDockTabId,
    type DockTabId,
} from "../../../../composables/useWorkspaceLayout";
import { dockPanelDefinition, dockTabLabel } from "../workspaceDockTabs";

/** 面板选择器菜单所需的上下文（页签 id / 打开动作 / 会话身份）。 */
export interface PanelChoiceContext {
    t: RuntimeTranslate;
    sessionId: () => string | null;
    sessionConfigTabId: () => DockTabId | null;
    clearBlankTab: (container: ContainerId) => boolean;
    openDockTab: (id: DockTabId) => boolean;
}

export function panelChoicesFor(ctx: PanelChoiceContext) {
    return computed(() => {
        // 目录带 `view`（钉住偏好与快捷键都按 view 索引；这里 id 恒等于 view）。
        const entries: Array<{
            id: string;
            view: string;
            label: string;
            multiInstance: boolean;
        }> = DOCK_TAB_IDS.map((id) => ({
            id,
            view: id,
            label: dockTabLabel(id, ctx.t),
            multiInstance: dockPanelDefinition(id)?.multiInstance === true,
        }));
        if (ctx.sessionConfigTabId() !== null) {
            entries.push({
                id: SESSION_CONFIG_VIEW,
                view: SESSION_CONFIG_VIEW,
                label: ctx.t("workspace.panelSessionConfig"),
                multiInstance: false,
            });
        }
        return entries;
    });
}

export function panelTabIdFor(
    ctx: PanelChoiceContext,
    container: ContainerId,
    view: string,
): DockTabId | null {
    if (!isPaneView(view)) return null;
    if (container === "right" && !ctx.sessionId()) return null;
    if (view === SESSION_CONFIG_VIEW) {
        if (!ctx.sessionId()) return null;
        // 会话配置只有右栏一个内容入口；即使从主栏选择器触发，也落到右栏。
        const configId = paneTabId("right", SESSION_CONFIG_VIEW, ctx.sessionId());
        return isDockTabId(configId) ? configId : null;
    }
    if (view === AUDIT_PANEL_VIEW) {
        // 审计与会话绑定，固定在右栏；从任一选择器触发都生成
        // `pane:right:audit`，避免裸 `audit` 落到没有静态槽位的空壳。
        const auditId = paneTabId("right", AUDIT_PANEL_VIEW);
        return isDockTabId(auditId) ? auditId : null;
    }
    const id = container === "main" ? paneTabId("main", view) : view;
    return isDockTabId(id) ? id : null;
}

export function choosePanelFor(
    ctx: PanelChoiceContext,
    container: ContainerId,
    view: string,
): void {
    const id = panelTabIdFor(ctx, container, view);
    if (id === null) return;
    ctx.clearBlankTab(container);
    ctx.openDockTab(id);
}
