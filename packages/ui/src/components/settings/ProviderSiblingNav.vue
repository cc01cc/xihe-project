<script setup lang="ts">
/**
 * task-1401（P3 导航补全）：单域页缺「回得去 / 跳得到兄弟域」的通道。
 *
 * <p>实测根因（卡面 §P3）：两套导航对「成组」各说各话 —— 设置左栏走 `navItemsForLayer`
 * 折叠成组页 `/settings/<层>/model-config`，而全局 rail 的 `settingsItems()` 逐域展开成
 * `/settings/<层>/llm-provider`。用户从 rail 进来落在**单域页**，该页既没有回指组页的链接、
 * 也没有到兄弟域的锚点 ⇒「API 模板配置区」这条路根本到不了。</p>
 *
 * <p><b>本卡只补「回得去」，不做并域 / IA 重构</b>（P3 终态选 C，由 `task-1411` 承接）。
 * 链接全部是原生 `<a href>`：组页里的段锚点是 `#settings-domain-<域>`（见
 * `SettingsGroupView.vue` 的 `-nav-<domain>` + `#settings-domain-<域>`），用锚点直达即可，
 * 不引 `RouterLink`、不新增组件依赖。href 一律走 `settingsIa` 既有派生函数，
 * 不另造第二套路径字符串（避免 C 落地时这里变成第二真相）。</p>
 *
 * <p>词条全部复用既有键（组标签 `groupModelConfig` / 「跳到」`groupModelConfigJump` /
 * 域标签 `DOMAIN_LABEL_KEY`），**不新增叶子键**。</p>
 */
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import {
    DOMAIN_LABEL_KEY,
    MODEL_CONFIG_GROUP_ID,
    groupDomainsForLayer,
    settingsGroupPath,
    type SettingsLayer,
} from "../../lib/settingsIa";

const props = defineProps<{
    /** 当前单域页所属层（ProviderHub 只允许 instance / user）。 */
    layer: SettingsLayer;
}>();

const { t } = useI18n();

const GROUP_LABEL_KEY = "settings.groupModelConfig";
const JUMP_LABEL_KEY = "settings.groupModelConfigJump";

const groupPath = computed(() => settingsGroupPath(props.layer, MODEL_CONFIG_GROUP_ID));

/** 组内除本页（llm-provider）以外的兄弟域，锚点 = 组页里的 `#settings-domain-<域>`。 */
const siblings = computed(() =>
    groupDomainsForLayer(MODEL_CONFIG_GROUP_ID, props.layer)
        .filter((domain) => domain !== "llm-provider")
        .map((domain) => ({
            domain,
            href: `${groupPath.value}#settings-domain-${domain}`,
            labelKey: DOMAIN_LABEL_KEY[domain],
        })),
);
</script>

<template>
    <nav
        v-if="siblings.length > 0"
        class="mt-2 flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground"
        :aria-label="t(GROUP_LABEL_KEY)"
        data-testid="provider-sibling-nav"
    >
        <a
            class="text-primary underline-offset-2 hover:underline"
            data-testid="provider-sibling-group"
            :href="groupPath"
            >{{ t(GROUP_LABEL_KEY) }}</a
        >
        <span aria-hidden="true">·</span>
        <span>{{ t(JUMP_LABEL_KEY) }}</span>
        <a
            v-for="item in siblings"
            :key="item.domain"
            class="text-primary underline-offset-2 hover:underline"
            :data-testid="`provider-sibling-${item.domain}`"
            :href="item.href"
            >{{ t(item.labelKey) }}</a
        >
    </nav>
</template>
