import type { Ref } from "vue";
import { NAV_WIDTH_MIN } from "../../composables/useWorkspaceLayout";

export interface NavSplitterPolicyOptions {
    navOpen: Ref<boolean>;
    isMobile: Ref<boolean>;
}

/**
 * task-1469：导航宽度持久化保持在产品最小宽以上。桥接先用 `clampNavWidth` 夹取
 * release 真值，因此下方小于最小宽的分支是防御兜底，不是正常拖拽出口。
 */
export function useNavSplitterPolicy(options: NavSplitterPolicyOptions) {
    function commit(width: number, setWidth: (value: number) => void): void {
        if (options.isMobile.value) {
            setWidth(width);
            return;
        }
        if (width < NAV_WIDTH_MIN) {
            setWidth(NAV_WIDTH_MIN);
            return;
        }
        setWidth(width);
    }

    return { commit };
}
