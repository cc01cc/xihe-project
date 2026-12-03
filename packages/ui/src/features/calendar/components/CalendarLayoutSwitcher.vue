<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import type { CalendarScheduleLayout } from "./calendarTime";

const props = defineProps<{
    modelValue: CalendarScheduleLayout;
    label: string;
    testIdPrefix: string;
}>();
const emit = defineEmits<{
    "update:modelValue": [value: CalendarScheduleLayout];
}>();
const { t } = useI18n();

const options = computed((): Array<{ key: CalendarScheduleLayout; label: string }> => [
    { key: "list", label: t("workspaceNav.calendarPage.layoutList") },
    { key: "week", label: t("workspaceNav.calendarPage.layoutWeek") },
    { key: "month", label: t("workspaceNav.calendarPage.layoutMonth") },
]);

function handleKeydown(event: KeyboardEvent): void {
    if (!["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Home", "End"].includes(event.key)) {
        return;
    }
    const current = options.value.findIndex((option) => option.key === props.modelValue);
    let next = current;
    if (event.key === "Home") next = 0;
    else if (event.key === "End") next = options.value.length - 1;
    else if (event.key === "ArrowLeft" || event.key === "ArrowUp") {
        next = (current - 1 + options.value.length) % options.value.length;
    } else {
        next = (current + 1) % options.value.length;
    }
    const option = options.value[next];
    if (!option) return;
    event.preventDefault();
    emit("update:modelValue", option.key);
    const buttons = (event.currentTarget as HTMLElement).querySelectorAll<HTMLButtonElement>(
        `[data-testid^="${props.testIdPrefix}-"]`,
    );
    buttons[next]?.focus();
}
</script>

<template>
    <div
        class="flex flex-wrap items-center gap-1"
        role="group"
        :aria-label="label"
        :data-testid="`${testIdPrefix}-switcher`"
        @keydown="handleKeydown"
    >
        <button
            v-for="option in options"
            :key="option.key"
            type="button"
            class="rounded-md border px-2.5 py-1 text-xs transition-colors focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
            :class="
                modelValue === option.key
                    ? 'border-selected-indicator bg-selected-bg text-selected-fg'
                    : 'border-border text-muted-foreground hover:bg-muted'
            "
            :aria-pressed="modelValue === option.key"
            :tabindex="modelValue === option.key ? 0 : -1"
            :data-testid="`${testIdPrefix}-${option.key}`"
            @click="emit('update:modelValue', option.key)"
        >
            {{ option.label }}
        </button>
    </div>
</template>
