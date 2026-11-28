<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Plus } from "@lucide/vue";

/**
 * 容器页签行「+」= **新建空白页签**，不再弹出面板下拉。
 * 面板选择在空白页签内部完成（`DockPanelPicker`），调用方只负责写入布局。
 */
const props = withDefaults(
    defineProps<{
        containerId: "main" | "right";
        disabled?: boolean;
    }>(),
    { disabled: false },
);

const emit = defineEmits<{
    create: [];
}>();

const { t } = useI18n();
</script>

<template>
    <button
        type="button"
        :data-testid="`workspace-container-plus-${props.containerId}`"
        class="inline-flex min-h-7 min-w-7 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:pointer-events-none disabled:opacity-50"
        :aria-label="t('workspace.containerPlusNew')"
        :title="t('workspace.containerPlusNew')"
        :disabled="props.disabled"
        @click="emit('create')"
    >
        <Plus class="size-3.5" aria-hidden="true" />
    </button>
</template>
