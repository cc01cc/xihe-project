import { computed, ref, type ComputedRef } from "vue";
import { logger } from "../../../lib/logger";
import { panelShortcutOf } from "./usePanelShortcuts";

/**
 * task-1534：空白页签选择器的**磁贴集合**（钉住偏好）。
 *
 * <p>刻意**不复制面板目录**：目录（id / 名称 / 是否可多开 / 快捷键）来自现有注册表，
 * 本文件只保存「哪几个 view 进了磁贴网格」这一份偏好，以及偏好落盘的读写。</p>
 *
 * <p>为什么另开一把键而不是塞进 `xihe-layout-ws:<id>`：钉住的是**跨工作区复用**的使用习惯
 * （与 `xihe-layout-global` 的独立会话顺序同类），不是某个工作区的几何。按工作区各存一份
 * 只会让用户在第二个工作区里重新钉一遍。</p>
 */

export const PANEL_PIN_STORAGE_KEY = "xihe-panel-pins";

/** 「常用面板默认露出 4 个」的 4 = 从这里取，模板里不写字面量。 */
export const DEFAULT_PINNED_VIEWS: readonly string[] = ["files", "code", "changes", "monitor"];

export interface PanelPickerEntry {
    readonly id: string;
    readonly view: string;
    readonly label: string;
    readonly multiInstance: boolean;
    /** 注册表里没有登记的 view ⇒ `null`（不显示假键位）。 */
    readonly shortcut: string | null;
}

function storage(): Storage | null {
    try {
        return typeof localStorage === "undefined" ? null : localStorage;
    } catch {
        return null;
    }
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

export function readPinnedViews(): string[] {
    const store = storage();
    if (!store) return [];
    try {
        const raw = store.getItem(PANEL_PIN_STORAGE_KEY);
        if (!raw) return [];
        const parsed = JSON.parse(raw) as unknown;
        return sanitizePinnedViews(parsed);
    } catch (cause) {
        logger.warn("Failed to read the pinned panel set", cause);
        return [];
    }
}

export function writePinnedViews(views: readonly string[]): void {
    const store = storage();
    if (!store) return;
    try {
        store.setItem(PANEL_PIN_STORAGE_KEY, JSON.stringify(sanitizePinnedViews(views)));
    } catch (cause) {
        logger.warn("Failed to persist the pinned panel set", cause);
    }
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
    const stored = ref<string[]>(readPinnedViews());
    const customized = ref(stored.value.length > 0);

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
        stored.value = sanitizePinnedViews(next);
        customized.value = true;
        writePinnedViews(stored.value);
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
        stored.value = [...DEFAULT_PINNED_VIEWS];
        customized.value = false;
        const store = storage();
        if (store) {
            try {
                store.removeItem(PANEL_PIN_STORAGE_KEY);
            } catch (cause) {
                logger.warn("Failed to clear the pinned panel set", cause);
            }
        }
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
