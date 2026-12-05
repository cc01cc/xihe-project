import { computed, onBeforeUnmount, watch, type ComputedRef } from "vue";
import { useI18n } from "vue-i18n";

/**
 * 工作区页面共用的浏览器标题投影。
 *
 * <p>根页与会话页各自有页面身份（工作区 / 会话），但开头都固定带工作区名；
 * 品牌名只在这里取一次，避免两个页面各写一套 locale 回退。</p>
 *
 * <p>标题按真实路由/workbench 状态变化，而不是只按挂载帧：根页没有会话，
 * 会话页则从 store 补齐创建后的短暂空窗。卸载时恢复进入前的标题。</p>
 */
export function useWorkspaceDocumentTitle(options: {
    workspaceName: ComputedRef<string>;
    sessionTitle?: ComputedRef<string>;
}): void {
    const { t, te, locale } = useI18n();
    const brandTitle = computed(() => {
        if (te("chat.brandName")) return t("chat.brandName");
        return locale.value.toLowerCase().startsWith("en") ? "XIHE" : "羲和";
    });
    const pageTitle = computed(() =>
        [options.sessionTitle?.value ?? "", options.workspaceName.value, brandTitle.value]
            .filter(Boolean)
            .join(" · "),
    );
    const previousDocumentTitle = typeof document === "undefined" ? "" : document.title;
    watch(
        pageTitle,
        (title) => {
            if (typeof document !== "undefined" && title) document.title = title;
        },
        { immediate: true, flush: "post" },
    );
    onBeforeUnmount(() => {
        if (typeof document !== "undefined") document.title = previousDocumentTitle;
    });
}
