/**
 * task-1527：跨容器迁移时面板实例会重建（左右栏是两条渲染分支），这里在迁移前后搬运
 * 面板内的滚动位置，保证「标签、副标题、滚动位置要保留」的最后一条可判。
 *
 * <p>策略：按 DOM 顺序记录面板内**可滚动后代**的 `scrollTop/scrollLeft`，目标面板重建后
 * 按同一顺序回填。面板结构不因换栏而变（同一 `WorkspaceDockPanelContent`），顺序一致。</p>
 */
export interface PanelScrollOffset {
    readonly top: number;
    readonly left: number;
}

function scrollableNodes(root: HTMLElement): HTMLElement[] {
    const out: HTMLElement[] = [];
    const consider = (element: HTMLElement): void => {
        if (
            element.scrollHeight > element.clientHeight + 1 ||
            element.scrollWidth > element.clientWidth + 1
        ) {
            out.push(element);
        }
    };
    consider(root);
    for (const element of root.querySelectorAll<HTMLElement>("*")) consider(element);
    return out;
}

export function capturePanelScroll(root: HTMLElement | null): PanelScrollOffset[] {
    if (!root) return [];
    const offsets: PanelScrollOffset[] = [];
    for (const element of scrollableNodes(root)) {
        if (element.scrollTop === 0 && element.scrollLeft === 0) continue;
        offsets.push({ top: element.scrollTop, left: element.scrollLeft });
    }
    return offsets;
}

export function restorePanelScroll(
    root: HTMLElement | null,
    offsets: readonly PanelScrollOffset[],
): void {
    if (!root || offsets.length === 0) return;
    const nodes = scrollableNodes(root);
    offsets.forEach((offset, index) => {
        const element = nodes[index];
        if (!element) return;
        element.scrollTop = offset.top;
        element.scrollLeft = offset.left;
    });
}
