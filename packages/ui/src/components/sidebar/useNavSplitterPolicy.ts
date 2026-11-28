import type { Ref } from "vue";
import { NAV_WIDTH_MIN } from "../../composables/useWorkspaceLayout";

export interface NavSplitterPolicyOptions {
    navOpen: Ref<boolean>;
    isMobile: Ref<boolean>;
}

/**
 * task-1469：release 宽度回写成产品唯一两态。reka 的 px 组已按 collapsed/min 中点吸附；
 * 这里兜住真值，保证持久化宽度永不落在 (rail, min) 之间。拖拽中的 collapse 事件不写
 * `navOpen` —— 那会在 pointerup 之前卸载抓手，让 release 永远收不到。
 */
export function useNavSplitterPolicy(options: NavSplitterPolicyOptions) {
    function commit(width: number, setWidth: (value: number) => void): void {
        if (options.isMobile.value) {
            setWidth(width);
            return;
        }
        if (width < NAV_WIDTH_MIN) {
            options.navOpen.value = false;
            return;
        }
        setWidth(width);
    }

    return { commit };
}
