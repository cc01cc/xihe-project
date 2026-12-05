/**
 * task-1527：容器页签拖拽 / 键盘移位的**纯函数层**。
 *
 * <p>`dockTabs` 是一份持久化数组，容器归属由 id 派生（`pane:<container>:…` 自带容器，
 * 裸静态 id 恒右栏）。**同容器排序 = 重排数组里属于该容器的槽位**（其它容器的条目原位不动），
 * 跨容器迁移 = 重写 id 里的容器段并在目标容器槽位插入 —— 仍是同一份数组、同一个 writer。</p>
 *
 * <p>纯函数的好处：可判形式与「面板实例重建」无关，读数只落在数组上。重排/迁移的结果由
 * `WorkspaceWorkbench` 写回内存中的 `layout.dockTabs`；task-1868 owns durable tab storage.</p>
 */
import type { DockTabId } from "../../../composables/useWorkspaceLayout";
import { paneTabId, parsePaneTab, type PaneView } from "./panelTabs";
import type { ContainerId } from "./containers";

/** 页签 id → 容器：pane id 自带容器，裸静态 id 恒右栏（与 `containerOfDockTab` 同口径）。 */
export function dockTabContainer(id: string): ContainerId {
    return parsePaneTab(id)?.container ?? "right";
}

/**
 * 把页签 id 改投到目标容器。
 *
 * <p>裸静态 id（`files` / `code` / …）恒右栏：投回右栏保持裸 id（不无谓改写持久键），
 * 投到主栏必须升级为 `pane:main:<view>`。pane id 保留原 view 与会话后缀。</p>
 */
export function retargetDockTabId(id: DockTabId, container: ContainerId): DockTabId | null {
    const pane = parsePaneTab(id);
    if (pane) return paneTabId(container, pane.view, pane.sessionId) as DockTabId | null;
    if (container === "right") return id;
    return paneTabId("main", id as PaneView) as DockTabId | null;
}

/** 同容器重排：把 `id` 移到 `targetId` 前/后；目标不在同容器时落到容器末尾。 */
export interface ReorderDockTabInput {
    readonly id: DockTabId;
    readonly targetId: string | null;
    readonly before: boolean;
}

export function reorderDockTabs(
    tabs: readonly DockTabId[],
    input: ReorderDockTabInput,
): DockTabId[] {
    const { id, targetId, before } = input;
    const container = dockTabContainer(id);
    const containerTabs = tabs.filter((tab) => dockTabContainer(tab) === container);
    if (!containerTabs.includes(id)) return [...tabs];
    const rest = containerTabs.filter((tab) => tab !== id);
    let index = targetId === null ? rest.length : rest.indexOf(targetId as DockTabId);
    if (index < 0) index = rest.length;
    else if (!before) index += 1;
    rest.splice(index, 0, id);
    let cursor = 0;
    return tabs.map((tab) =>
        dockTabContainer(tab) === container ? (rest[cursor++] as DockTabId) : tab,
    );
}

export interface CrossContainerResult {
    readonly tabs: DockTabId[];
    /** 迁移后的新 id；重复（目标容器已开同一 view）时它是既有那条。 */
    readonly newId: DockTabId;
    /** `true` = 目标容器本来就开着同一 view，本次只做了去重 + 激活。 */
    readonly duplicate: boolean;
}

/**
 * 跨容器迁移：移除源条目，按目标容器槽位插入新 id。
 *
 * <p>若目标容器已存在同一 view（`pane:right:code` 已在、又从主栏把 `pane:main:code`
 * 拖过来），则不再造第二条同名页签，只移除源条目并让既有条目成为激活项 —— 去重而不是报错。</p>
 */
export interface MoveDockTabInput {
    readonly id: DockTabId;
    readonly targetContainer: ContainerId;
    readonly targetId: string | null;
    readonly before: boolean;
}

export function moveDockTabAcrossContainers(
    tabs: readonly DockTabId[],
    input: MoveDockTabInput,
): CrossContainerResult | null {
    const { id, targetContainer, targetId, before } = input;
    const newId = retargetDockTabId(id, targetContainer);
    if (newId === null) return null;
    const withoutSource = tabs.filter((tab) => tab !== id);
    if (withoutSource.includes(newId)) {
        return { tabs: withoutSource, newId, duplicate: true };
    }
    let index = -1;
    if (targetId !== null) {
        const targetIndex = withoutSource.indexOf(targetId as DockTabId);
        if (targetIndex >= 0) index = before ? targetIndex : targetIndex + 1;
    }
    if (index < 0) {
        let last = -1;
        withoutSource.forEach((tab, position) => {
            if (dockTabContainer(tab) === targetContainer) last = position;
        });
        index = last >= 0 ? last + 1 : withoutSource.length;
    }
    const next = [...withoutSource];
    next.splice(index, 0, newId);
    return { tabs: next, newId, duplicate: false };
}

/** 容器内页签数（迁移额度判定用）。 */
export function dockTabCountInContainer(
    tabs: readonly DockTabId[],
    container: ContainerId,
): number {
    return tabs.filter((tab) => dockTabContainer(tab) === container).length;
}

/** 容器内第一个页签（源容器迁空后回落用；没有则 `null`）。 */
export function firstDockTabInContainer(
    tabs: readonly DockTabId[],
    container: ContainerId,
): DockTabId | null {
    return tabs.find((tab) => dockTabContainer(tab) === container) ?? null;
}

/**
 * 迁移后右栏是否按现状收起：源容器是右栏、右栏已无页签、且没有空白页签占位。
 * 与 `closeDockTab` 的「关掉最后一个页签即收起」同一判据，抽出来让读数可复算。
 */
export function shouldCollapseDockAfterTabMove(
    remaining: readonly DockTabId[],
    source: ContainerId,
    hasRightBlankTab: boolean,
): boolean {
    return (
        source === "right" && !hasRightBlankTab && dockTabCountInContainer(remaining, "right") === 0
    );
}
