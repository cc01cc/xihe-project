<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import type { SettingsLayer } from "../../lib/settingsIa";

/**
 * PLAN-0752 T1.1b：层标题 + 域标题，实例 / 用户两层归一。
 *
 * task-253：**工作区层不再是设置区的一层**（全局设置只有实例/用户，工作区设置在各工作区内、
 * 且不再复用本组件）—— 所以这里只认两层，第三分支随该口径一起删除，不留死代码。
 *
 * <p>视觉重量原按 design.md §5.2 / V20 的三阈值（层 24px > 域 18px > 条目 14px）。
 * task-29（L-3，Lead 2026-11-17 裁定）把同屏孤档 15/18/20px 归并到既有 12/14/24 token：
 * 域标题降为 14px（text-sm），与条目同字号、靠字重区分；层标题仍 <code>text-2xl
 * font-semibold</code>（24px/600）、sticky 固定。V20 的「域 18px」表述由 Lead 另行收口。</p>
 *
 * <p>task-1451：删除面包屑。用户走查指出「面包屑 / 页头标题 / 面板内标题」三处重复；
 * 层标题仍是唯一 h1，域标题以 14px 与之同行呈现（`settings-domain-title`）。页头不再
 * `sticky` —— 滚动所有权回到文档后，页头随整页滚出视口，左栏另走自己的 sticky。</p>
 */
const props = defineProps<{
    layer: SettingsLayer;
    /** 当前域显示名；空 = 层首页（只渲染层标题）。 */
    domain?: string;
    summary?: string;
}>();

const { t } = useI18n();

/**
 * PLAN-0766（task-160）：层标题/面包屑必须认第三层。用映射表而不是三元链 ——
 * 上一版写成 instance ? ... : user，新增层时会安安静静地显示成「用户配置」
 * （第一次截图实测就是这么错的：/settings/workspace-default/rag 顶着「用户配置」）。
 */
const LAYER_TITLE_KEYS: Record<SettingsLayer, string> = {
    instance: "settings.ia.layerInstance",
    "workspace-default": "settings.ia.layerWorkspaceDefault",
    user: "settings.ia.layerUser",
};
const layerTitle = computed(() => t(LAYER_TITLE_KEYS[props.layer]));
</script>

<template>
    <header
        data-testid="settings-layer-header"
        :aria-label="t('settings.ia.headerLabel')"
        class="relative z-10 border-b bg-background/95 backdrop-blur"
    >
        <div class="mx-auto w-full max-w-6xl px-6 pt-4 pb-3">
            <div class="flex flex-wrap items-baseline gap-x-3 gap-y-1">
                <h1
                    data-testid="settings-layer-title"
                    class="text-2xl leading-tight font-semibold tracking-tight"
                >
                    {{ layerTitle }}
                </h1>
                <p
                    v-if="domain"
                    data-testid="settings-domain-title"
                    class="text-sm font-medium text-foreground"
                >
                    {{ domain }}
                </p>
                <p v-if="summary" class="text-xs text-muted-foreground">{{ summary }}</p>
            </div>
            <slot />
        </div>
    </header>
</template>
