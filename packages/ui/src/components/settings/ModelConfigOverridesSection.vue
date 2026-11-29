<script setup lang="ts">
/**
 * task-1435：按模型覆盖是上下文策略的子表，默认折叠，避免 0 行时看起来像独立第四块。
 * 标题带行数；展开后才挂 `ContextModelOverrides`，未展开时不渲染空表与保存按钮。
 */
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import ContextModelOverrides from "./ContextModelOverrides.vue";
import { parseObjectValue } from "./contextPolicyForm";

const props = defineProps<{
    modelsRaw: string;
    readonly?: boolean;
    saving?: boolean;
}>();

const emit = defineEmits<{
    save: [payload: Record<string, string>];
    dirty: [dirty: boolean];
}>();

const { t } = useI18n();
const rows = computed(() => Object.keys(parseObjectValue(props.modelsRaw)).length);
</script>

<template>
    <details class="mt-2 rounded-md border" data-testid="ctx-models-section">
        <summary
            class="cursor-pointer select-none bg-muted/40 px-2.5 py-2 text-xs font-medium text-foreground/70 hover:bg-muted/60"
        >
            {{ t("settings.ia.modelSectionOverrides") }} ·
            {{ t("settings.ctxModelsRowCount", { count: rows }) }}
        </summary>
        <div class="border-t border-border/60 p-2">
            <ContextModelOverrides
                :models-raw="modelsRaw"
                :readonly="readonly"
                :saving="saving"
                @save="emit('save', $event)"
                @dirty="emit('dirty', $event)"
            />
        </div>
    </details>
</template>
