<script setup lang="ts">
import { computed, ref } from "vue";
import { useT } from "@/i18n/useT";
import { Info } from "@lucide/vue";
import type { ConfigLayer } from "../../stores/config";
import { SETTINGS_LAYERS } from "../../lib/settingsIa";
import { reversedCopy } from "../../lib/arrayOrder";
import type { I18nKey } from "@/i18n/generated/I18nKey";

/**
 * 四层来源徽标 + 覆盖顺序说明。
 *
 * <p>层序（**高 → 低**，与左栏组顺序同源 = `SETTINGS_LAYERS`）：工作区 → 工作区默认 → 个人 → 实例；
 * env 覆盖与管理员钉在所有 DB 层之上。徽标在这里只做**解释**（不是过滤控件）：用户要能一眼看出
 * 「这条默认值现在会被谁覆盖」，而不是只知道自己在编辑第几层。`workspace` 虽已从全局设置 UI 退役
 * 但它仍是层序里的最高 DB 优先级，所以四层徽标必须画它，否则
 * 「工作区默认会被工作区覆盖」这件事就没有承载面。</p>
 *
 * <p>：**层顺序只许有一份真相** —— 中间三层从 `SETTINGS_LAYERS` 派生（高 → 低），
 * 禁止在这里再手写一份顺序数组；`workspace` 因为不在全局设置层枚举里，单独前置并注明理由。</p>
 */
const props = defineProps<{ layer: ConfigLayer }>();
const t = useT();
const helpOpen = ref(false);

const LAYER_LABEL_KEY: Record<"workspace-default" | "user" | "instance", I18nKey> = {
    "workspace-default": "settings.ia.fourLayerWorkspaceDefault",
    user: "settings.ia.fourLayerUser",
    instance: "settings.ia.fourLayerInstance",
};

const badges = computed(() =>
    [
        { id: "workspace", label: t("settings.ia.fourLayerWorkspace") },
        ...reversedCopy(SETTINGS_LAYERS).map((layer) => ({
            id: layer,
            label: t(LAYER_LABEL_KEY[layer]),
        })),
    ].map((badge) => Object.assign(badge, { active: badge.id === props.layer })),
);
</script>

<template>
    <div data-testid="layer-precedence" class="rounded-md border bg-muted/20 px-3 py-1.5">
        <!-- 390 下四个层名加箭头约 380px：窄屏把标题、徽标组拆行，徽标组自身可换行。 -->
        <div class="flex flex-wrap items-center gap-x-1.5 gap-y-1">
            <span class="mr-1 text-xs leading-none text-muted-foreground">
                {{ t("settings.ia.fourLayerOrderLabel") }}
            </span>
            <div class="flex min-w-0 flex-wrap items-center gap-x-1.5 gap-y-1">
                <template v-for="(badge, index) in badges" :key="badge.id">
                    <!--
                    层序箭头原为 `text-muted-foreground/60` —— 单层 color alpha .6 叠在
                    `bg-muted/20` 的合成底上，实测浅 2.36 / 深 3.314（need 4.5，**两侧都不达**）。
                    修法 = **撤掉那一层 alpha**（不是换 token）：实色 `text-muted-foreground` 实测
                    浅 5.031 / 深 6.736，且与左右徽标文字同色 —— 箭头本来只是分隔符，比徽标更淡没有信息含义。
                    可点态/禁用态：本元素无 button 祖先、无 aria-disabled（探针 disabled=false）；
                    即便按 `aria-hidden` 论成装饰（1.4.11 3:1 已过），也不拿装饰口径当 1.4.3 的逃生门
                    （contrast-probe 第 28-32 行明令），故按 4.5 判。
                -->
                    <span
                        v-if="index > 0"
                        class="text-xs leading-none text-muted-foreground"
                        aria-hidden="true"
                        >→</span
                    >
                    <span
                        :data-testid="'layer-badge-' + badge.id"
                        :data-active="badge.active ? 'true' : undefined"
                        class="rounded px-1.5 py-0.5 text-xs leading-none ring-1 ring-border ring-inset"
                        :class="
                            badge.active
                                ? 'bg-background font-medium text-foreground'
                                : 'text-muted-foreground'
                        "
                    >
                        {{ badge.label }}
                    </span>
                </template>
            </div>
            <!--
                「查看详情」是假展开（说明本来就常显）。改成 ⓘ：
                默认态只占一行徽标，悬停看 aria/title，点击才展开长说明（绝对定位，不撑高）。
            -->
            <span class="relative ml-auto inline-flex">
                <button
                    type="button"
                    :aria-label="t('settings.ia.fourLayerHelp')"
                    :aria-expanded="helpOpen"
                    :title="t('settings.ia.fourLayerHelp')"
                    class="rounded-full p-0.5 text-muted-foreground hover:bg-muted hover:text-foreground"
                    @click="helpOpen = !helpOpen"
                >
                    <Info class="size-3.5" aria-hidden="true" />
                </button>
                <p
                    v-if="helpOpen"
                    role="tooltip"
                    class="absolute right-0 top-full z-20 mt-1 w-64 rounded-md border bg-popover p-2 text-xs leading-relaxed text-popover-foreground shadow-md"
                >
                    {{ t("settings.ia.fourLayerDetail") }}
                </p>
            </span>
        </div>
    </div>
</template>
