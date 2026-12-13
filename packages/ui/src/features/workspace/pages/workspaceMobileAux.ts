import type { Ref } from "vue";

export type MobileAuxTab = "monitor" | "changes" | "members" | "notes";

/**
 * 移动端右侧附加面板（monitor / changes / members / notes）的开合纪律。
 *
 * <p>四条入口共享同一条切换语义：桌面视口一律忽略；同一 tab 再点一次收起；
 * 点别的 tab 时改选中而不是先收起再展开 —— 只有一份状态，避免模板里各写一遍 if。</p>
 */
export function createMobileAuxToggles(deps: {
    isMobileViewport: Ref<boolean>;
    showMobileChanges: Ref<boolean>;
    mobileAuxTab: Ref<MobileAuxTab>;
}) {
    const { isMobileViewport, showMobileChanges, mobileAuxTab } = deps;

    function toggle(tab: MobileAuxTab): void {
        if (!isMobileViewport.value) return;
        if (showMobileChanges.value && mobileAuxTab.value === tab) {
            showMobileChanges.value = false;
            return;
        }
        mobileAuxTab.value = tab;
        showMobileChanges.value = true;
    }

    return {
        toggleChanges: () => toggle("changes"),
        toggleNotes: () => toggle("notes"),
        toggleMonitor: () => toggle("monitor"),
        toggleMembers: () => toggle("members"),
    };
}
