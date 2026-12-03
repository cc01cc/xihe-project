<script setup lang="ts">
import { CalendarPlus, Check } from "@lucide/vue";
import { useI18n } from "vue-i18n";
import { Button } from "../../../components/ui/button";
import CalendarMiniMonth from "./CalendarMiniMonth.vue";
import type { CalendarBusyBlock } from "./calendarTypes";

const { t } = useI18n();

defineProps<{
    anchor: Date;
    busyBlocks: CalendarBusyBlock[];
    busyLoading: boolean;
    busyError: string;
    busyWindowLabel: string;
    showPersonal: boolean;
    showTeam: boolean;
}>();
const emit = defineEmits<{
    selectDate: [date: Date];
    newEvent: [];
    "update:showPersonal": [value: boolean];
    "update:showTeam": [value: boolean];
}>();
</script>

<template>
    <aside class="flex min-w-0 flex-col gap-2 lg:gap-4" data-testid="calendar-sidebar">
        <div class="flex min-w-0 items-center gap-1.5 lg:hidden">
            <Button
                class="flex-1 justify-center"
                size="sm"
                variant="outline"
                data-testid="calendar-sidebar-today-mobile"
                @click="emit('selectDate', new Date())"
            >
                {{ t("workspaceNav.calendarSidebar.today") }}
            </Button>
            <Button
                class="flex-1 justify-center"
                size="sm"
                data-testid="calendar-sidebar-new-mobile"
                @click="emit('newEvent')"
            >
                <CalendarPlus class="size-4" aria-hidden="true" />
                {{ t("workspaceNav.calendarSidebar.newEvent") }}
            </Button>
        </div>
        <Button
            class="hidden w-full justify-start lg:inline-flex"
            size="sm"
            data-testid="calendar-sidebar-new"
            @click="emit('newEvent')"
        >
            <CalendarPlus class="size-4" aria-hidden="true" />
            {{ t("workspaceNav.calendarSidebar.newEvent") }}
        </Button>

        <div class="hidden lg:block">
            <CalendarMiniMonth
                :anchor="anchor"
                :busy-blocks="showTeam ? busyBlocks : []"
                @select="emit('selectDate', $event)"
            />
        </div>

        <section
            class="hidden rounded-lg border border-border bg-card p-3 lg:block"
            aria-labelledby="calendar-sources-title"
        >
            <h2 id="calendar-sources-title" class="text-xs font-medium text-muted-foreground">
                {{ t("workspaceNav.calendarSidebar.sourcesTitle") }}
            </h2>
            <div class="mt-2 space-y-1">
                <button
                    type="button"
                    class="flex w-full items-center gap-2 rounded px-1.5 py-1 text-left text-sm transition-colors hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                    :aria-pressed="showPersonal"
                    data-testid="calendar-source-personal"
                    @click="emit('update:showPersonal', !showPersonal)"
                >
                    <span
                        class="flex size-4 items-center justify-center rounded border border-border"
                        :class="
                            showPersonal ? 'bg-primary text-primary-foreground' : 'bg-background'
                        "
                    >
                        <Check v-if="showPersonal" class="size-3" aria-hidden="true" />
                    </span>
                    <span class="min-w-0 flex-1 truncate">
                        {{ t("workspaceNav.calendarSidebar.personal") }}
                    </span>
                </button>
                <button
                    type="button"
                    class="flex w-full items-center gap-2 rounded px-1.5 py-1 text-left text-sm transition-colors hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                    :aria-pressed="showTeam"
                    data-testid="calendar-source-team"
                    @click="emit('update:showTeam', !showTeam)"
                >
                    <span
                        class="flex size-4 items-center justify-center rounded border border-border"
                        :class="showTeam ? 'bg-primary text-primary-foreground' : 'bg-background'"
                    >
                        <Check v-if="showTeam" class="size-3" aria-hidden="true" />
                    </span>
                    <span class="min-w-0 flex-1 truncate">
                        {{ t("workspaceNav.calendarSidebar.team") }}
                    </span>
                </button>
            </div>
            <p class="mt-2 text-[11px] leading-snug text-muted-foreground">
                {{ t("workspaceNav.calendarSidebar.teamHint") }}
            </p>
            <p v-if="busyLoading" class="mt-1 text-[11px] text-muted-foreground">
                {{ t("workspaceNav.calendarSidebar.teamLoading") }}
            </p>
            <p v-else-if="busyError" class="mt-1 text-[11px] text-destructive">{{ busyError }}</p>
            <p v-else class="mt-1 text-[11px] text-muted-foreground">{{ busyWindowLabel }}</p>
        </section>
    </aside>
</template>
