<script setup lang="ts">
/**
 * task-1580：会话模型段的只读状态视图（继承 / 覆盖、来源、连接、模板 pin、生效说明）。
 * 不持有 store 状态；状态与动作由 `SessionModelBindingSection.vue` 唯一编排。
 */
import { useI18n } from "vue-i18n";

defineProps<{
    override: boolean;
    provider: string;
    model: string;
    connectionLine: string;
    connectionInvisible: boolean;
    templateLabel: string | null;
    sourceText: string;
    sourceStatus: string;
}>();

const { t } = useI18n();
</script>

<template>
    <div class="min-w-0" data-testid="session-model-summary">
        <p
            data-testid="session-model-state"
            class="truncate text-xs"
            :data-override="override ? 'true' : 'false'"
        >
            <template v-if="override">
                {{ t("sessionSettings.modelOverride", { provider, model }) }}
            </template>
            <template v-else>{{ t("sessionSettings.modelInherited") }}</template>
        </p>
        <p
            v-if="override"
            data-testid="session-model-connection"
            class="mt-0.5 line-clamp-2 text-xs text-muted-foreground"
        >
            {{ connectionLine }}
        </p>
        <p
            data-testid="session-model-source"
            class="mt-0.5 line-clamp-2 text-xs text-muted-foreground"
            :data-source-status="sourceStatus"
        >
            {{ sourceText }}
        </p>
        <p
            v-if="override && connectionInvisible"
            data-testid="session-model-invisible-connection"
            class="mt-0.5 text-xs text-amber-700 dark:text-amber-300"
        >
            {{ t("sessionSettings.modelConnectionInvisible") }}
        </p>
        <p
            v-if="override && templateLabel"
            data-testid="session-model-template"
            class="mt-0.5 line-clamp-2 text-xs text-muted-foreground"
        >
            {{ t("sessionSettings.modelTemplate", { template: templateLabel }) }}
        </p>
        <p
            v-if="override"
            data-testid="session-model-effective-note"
            class="mt-0.5 text-xs text-muted-foreground"
        >
            {{ t("sessionSettings.modelEffectiveNote") }}
        </p>
    </div>
</template>
