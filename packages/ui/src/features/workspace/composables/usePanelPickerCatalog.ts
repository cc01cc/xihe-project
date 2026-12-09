import { computed, type ComputedRef } from "vue";
import { panelShortcutOf } from "./usePanelShortcuts";
import { useUserLayoutState } from "../../../composables/useUserLayout";

/**
 * task-1534：空白页签选择器的**磁贴集合**（钉住偏好）。
 *
 * <p>刻意**不复制面板目录**：目录（id / 名称 / 是否可多开 / 快捷键）来自现有注册表，
 * 本文件只保存「哪几个 view 进了磁贴网格」这一份偏好。</p>
 *
 * <p>钉住的是**跨工作区复用**的使用习惯，所以落 CP 的 global
 * `user_layout_preferences.pinnedPanelViews`，不按工作区各存一份。</p>
 */

/**
 * 「常用面板默认露出」的集合 = 从这里取，模板里不写字面量。
 *
 * <p>task-2165 / WUI-010：审计是会话级只读面板，默认不可发现会让「会话审计」首屏等于
 * 不存在。追加在末尾而不是插到前面：磁贴顺序是使用习惯，老用户已有的
 * `pinnedPanelViews`（非空即自定义）不会被这次默认变更改写。</p>
 */
export const DEFAULT_PINNED_VIEWS: readonly string[] = [
    "files",
    "code",
    "changes",
    "monitor",
    "audit",
];

export interface PanelPickerEntry {
    readonly id: string;
    readonly view: string;
    readonly label: string;
    readonly multiInstance: boolean;
    /** 注册表里没有登记的 view ⇒ `null`（不显示假键位）。 */
    readonly shortcut: string | null;
}

/** 落盘净化：只留非空字符串并去重（脏载荷 ⇒ `[]`，交给调用方回落默认）。 */
export function sanitizePinnedViews(value: unknown): string[] {
    if (!Array.isArray(value)) return [];
    const seen = new Set<string>();
    const out: string[] = [];
    for (const item of value) {
        if (typeof item !== "string" || item.length === 0 || seen.has(item)) continue;
        seen.add(item);
        out.push(item);
    }
    return out;
}

export interface PanelPickerCatalog {
    readonly entries: ComputedRef<readonly PanelPickerEntry[]>;
    readonly pinnedViews: ComputedRef<readonly string[]>;
    readonly tiles: ComputedRef<readonly PanelPickerEntry[]>;
    readonly rest: ComputedRef<readonly PanelPickerEntry[]>;
    isPinned: (view: string) => boolean;
    togglePinned: (view: string) => void;
    movePinned: (view: string, delta: number) => void;
    resetToDefaults: () => void;
}

/**
 * @param choices 现有注册表投影出来的目录（工作台给的，不在这里另建清单）
 */
export function usePanelPickerCatalog(
    choices: () => readonly Omit<PanelPickerEntry, "shortcut">[],
): PanelPickerCatalog {
    const entries = computed<readonly PanelPickerEntry[]>(() =>
        // 逐字段构造（不 `map` + spread）：目录条目是窄对象，展开反而让新增字段静默混进磁贴。
        choices().map((choice) => {
            const shortcut = panelShortcutOf(choice.view)?.label ?? null;
            return {
                id: choice.id,
                view: choice.view,
                label: choice.label,
                multiInstance: choice.multiInstance,
                shortcut,
            };
        }),
    );
    const globalLayout = useUserLayoutState({ scope: () => ({ kind: "global" }) });
    const stored = computed(() => globalLayout.values.value?.pinnedPanelViews ?? []);
    const customized = computed(() => stored.value.length > 0);

    const knownViews = computed(() => new Set(entries.value.map((entry) => entry.view)));
    const pinnedViews = computed(() => {
        const wanted = customized.value ? stored.value : DEFAULT_PINNED_VIEWS;
        return wanted.filter((view) => knownViews.value.has(view));
    });

    const tiles = computed(() =>
        pinnedViews.value
            .map((view) => entries.value.find((entry) => entry.view === view))
            .filter((entry): entry is PanelPickerEntry => entry !== undefined),
    );
    const rest = computed(() =>
        entries.value.filter((entry) => !pinnedViews.value.includes(entry.view)),
    );

    function persist(next: readonly string[]): void {
        void globalLayout.commit({
            expectedRevision: globalLayout.revision.value,
            pinnedPanelViews: sanitizePinnedViews(next),
        });
    }

    function isPinned(view: string): boolean {
        return pinnedViews.value.includes(view);
    }

    function togglePinned(view: string): void {
        const current = [...pinnedViews.value];
        const index = current.indexOf(view);
        if (index >= 0) current.splice(index, 1);
        else current.push(view);
        persist(current);
    }

    /** 自定义模式下的磁贴排序：把 view 在钉住序列里挪一格（越界即 no-op）。 */
    function movePinned(view: string, delta: number): void {
        const current = [...pinnedViews.value];
        const index = current.indexOf(view);
        const target = index + delta;
        if (index < 0 || target < 0 || target >= current.length) return;
        current.splice(target, 0, ...current.splice(index, 1));
        persist(current);
    }

    /** 重置 = 回到默认磁贴集合（并清掉本地偏好，让默认值重新成为唯一真源）。 */
    function resetToDefaults(): void {
        void globalLayout.commit({
            expectedRevision: globalLayout.revision.value,
            pinnedPanelViews: [],
        });
    }

    return {
        entries,
        pinnedViews,
        tiles,
        rest,
        isPinned,
        togglePinned,
        movePinned,
        resetToDefaults,
    };
}
