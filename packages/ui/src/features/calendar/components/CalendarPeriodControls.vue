<script setup lang="ts">
import { ChevronLeft, ChevronRight } from "@lucide/vue";
import { useI18n } from "vue-i18n";
import { Button } from "../../../components/ui/button";

defineProps<{
    label: string;
    prefix?: string;
}>();
const emit = defineEmits<{
    previous: [];
    next: [];
    today: [];
}>();
const { t } = useI18n();
</script>

<template>
    <div class="flex min-w-0 items-center gap-1">
        <Button
            variant="ghost"
            size="icon-sm"
            type="button"
            :aria-label="t('workspaceNav.calendarPage.previousPeriod')"
            :data-testid="`${prefix ?? 'calendar'}-period-prev`"
            @click="emit('previous')"
        >
            <ChevronLeft aria-hidden="true" />
        </Button>
        <span
            class="min-w-0 truncate text-xs text-muted-foreground"
            :data-testid="`${prefix ?? 'calendar'}-period-label`"
        >
            {{ label }}
        </span>
        <Button
            variant="ghost"
            size="icon-sm"
            type="button"
            :aria-label="t('workspaceNav.calendarPage.nextPeriod')"
            :data-testid="`${prefix ?? 'calendar'}-period-next`"
            @click="emit('next')"
        >
            <ChevronRight aria-hidden="true" />
        </Button>
        <Button
            variant="outline"
            size="sm"
            type="button"
            :data-testid="`${prefix ?? 'calendar'}-period-today`"
            @click="emit('today')"
        >
            {{ t("workspaceNav.calendarPage.today") }}
        </Button>
    </div>
</template>
