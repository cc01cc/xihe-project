import { useStorage } from "@vueuse/core";
import { computed, type Ref, type WritableComputedRef } from "vue";

/**
 * task-1513：全局 rail 状态（`{ open, width }`）的**模块级单例**。
 *
 * <p>GlobalRail 渲染双态，工作台几何决定「rail 折叠后左面板一并收起」；两边各自
 * `useStorage` 会在同一个 document 里各持一份 ref（storage 事件不回传同页写入）⇒
 * 折叠一个、另一个不更新。宽度仍按 PLAN-0582 的纪律存在同一个对象里：收起不改
 * `width`，展开回原宽；旧键 `xihe-global-rail-open` 的迁移仍由 GlobalRail 负责。</p>
 */
export const GLOBAL_RAIL_STORAGE_KEY = "xihe-global-rail";
export const GLOBAL_RAIL_OPEN_WIDTH_DEFAULT = 192;
export const GLOBAL_RAIL_OPEN_WIDTH_MIN = 160;
export const GLOBAL_RAIL_OPEN_WIDTH_MAX = 280;

export interface GlobalRailState {
    open: boolean;
    width: number;
}

let globalRailState: Ref<GlobalRailState> | null = null;

export function useGlobalRailState(): Ref<GlobalRailState> {
    if (!globalRailState) {
        globalRailState = useStorage<GlobalRailState>(
            GLOBAL_RAIL_STORAGE_KEY,
            { open: false, width: GLOBAL_RAIL_OPEN_WIDTH_DEFAULT },
            undefined,
            { mergeDefaults: true },
        );
    }
    return globalRailState;
}

/**
 * 有效的工作台导航展开态 = 存储偏好 ∧ 全局条未折叠。折叠只影响渲染，不写回
 * `storedNavOpen`；展开全局条时按存储的 `navWidth` 回到原宽。
 */
export function useRailAwareNavOpen(storedNavOpen: Ref<boolean>): WritableComputedRef<boolean> {
    const railState = useGlobalRailState();
    const railCollapsed = computed(() => !railState.value.open);
    return computed<boolean>({
        get: () => storedNavOpen.value && !railCollapsed.value,
        set: (value) => {
            storedNavOpen.value = value;
        },
    });
}
