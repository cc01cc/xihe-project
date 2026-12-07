<script setup lang="ts">
import { computed, ref } from "vue";
import { CalendarPlus } from "@lucide/vue";
import { useI18n } from "vue-i18n";
import { Button } from "../../../components/ui/button";
import {
    Sheet,
    SheetContent,
    SheetDescription,
    SheetHeader,
    SheetTitle,
    SheetTrigger,
} from "../../../components/ui/sheet";
import CalendarMiniMonth from "./CalendarMiniMonth.vue";
import CalendarSubscriptionList from "./CalendarSubscriptionList.vue";
import type { CalendarBusyBlock } from "./calendarTypes";
import type { CalendarSubscription, CalendarMemberFilter } from "./calendarSubscriptions";

const { t } = useI18n();

const props = defineProps<{
    anchor: Date;
    busyBlocks: CalendarBusyBlock[];
    busyLoading: boolean;
    busyError: string;
    busyWindowLabel: string;
    subscriptions: CalendarSubscription[];
    members: CalendarMemberFilter;
    memberOptions: { principalId: string; label: string }[];
    selectedCalendarId: string;
    newEventLabel?: string;
}>();
const emit = defineEmits<{
    selectDate: [date: Date];
    newEvent: [];
    "update:selectedCalendarId": [calendarId: string];
    "toggle-subscription": [calendarId: string];
    "toggle-member": [principalId: string];
}>();

const sourcesOpen = ref(false);
const writableCalendars = computed(() => props.subscriptions.filter((row) => row.writeEvents));
</script>

<template>
    <aside class="flex min-w-0 flex-col gap-2 lg:gap-4" data-testid="calendar-sidebar">
        <div class="hidden lg:block">
            <CalendarMiniMonth
                :anchor="anchor"
                :busy-blocks="busyBlocks"
                @select="emit('selectDate', $event)"
            />
        </div>
        <label
            v-if="writableCalendars.length > 0"
            class="flex min-w-0 flex-col gap-1 text-[11px] text-muted-foreground"
        >
            <span>{{ t("workspaceNav.calendarPage.form.calendar") }}</span>
            <select
                class="h-8 min-w-0 rounded border border-border bg-background px-2 text-xs text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                data-testid="calendar-create-calendar"
                :value="selectedCalendarId"
                @change="
                    emit('update:selectedCalendarId', ($event.target as HTMLSelectElement).value)
                "
            >
                <option
                    v-for="calendar in writableCalendars"
                    :key="calendar.calendarId"
                    :value="calendar.calendarId"
                >
                    {{
                        calendar.defaultCalendar
                            ? t("workspaceNav.calendarPage.form.defaultCalendar", {
                                  name: calendar.name,
                              })
                            : calendar.name
                    }}
                </option>
            </select>
        </label>
        <Button
            class="w-full justify-start"
            size="sm"
            data-testid="calendar-sidebar-new"
            @click="emit('newEvent')"
        >
            <CalendarPlus class="size-4" aria-hidden="true" />
            {{ newEventLabel ?? t("workspaceNav.calendarSidebar.newEvent") }}
        </Button>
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
            <Sheet v-model:open="sourcesOpen">
                <SheetTrigger as-child>
                    <Button
                        class="flex-1 justify-center"
                        size="sm"
                        variant="outline"
                        data-testid="calendar-sidebar-sources-mobile"
                        :aria-expanded="sourcesOpen"
                    >
                        {{ t("workspaceNav.calendarSidebar.sourcesTrigger") }}
                    </Button>
                </SheetTrigger>
                <SheetContent side="right" width="confirm" data-testid="calendar-sources-sheet">
                    <SheetHeader>
                        <SheetTitle>{{
                            t("workspaceNav.calendarSidebar.sourcesTitle")
                        }}</SheetTitle>
                        <SheetDescription>
                            {{ t("workspaceNav.calendarSidebar.availabilityHint") }}
                        </SheetDescription>
                    </SheetHeader>
                    <div class="min-h-0 flex-1 overflow-y-auto px-4">
                        <CalendarSubscriptionList
                            :subscriptions="subscriptions"
                            @toggle-subscription="emit('toggle-subscription', $event)"
                        />
                        <section class="mt-3" data-testid="calendar-member-filter">
                            <h3 class="text-[11px] font-medium text-muted-foreground">
                                {{ t("workspaceNav.calendarSidebar.memberFilterTitle") }}
                            </h3>
                            <p
                                v-if="memberOptions.length === 0"
                                class="mt-1 text-[11px] text-muted-foreground"
                            >
                                {{ t("workspaceNav.calendarSidebar.memberFilterEmpty") }}
                            </p>
                            <div v-else class="mt-1 flex flex-wrap gap-1">
                                <button
                                    v-for="option in memberOptions"
                                    :key="option.principalId"
                                    type="button"
                                    class="rounded border px-1.5 py-0.5 text-[11px] transition-colors focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                                    :class="
                                        members.includes(option.principalId)
                                            ? 'border-selected-indicator bg-selected-bg text-selected-fg'
                                            : 'border-border text-muted-foreground hover:bg-muted'
                                    "
                                    :aria-pressed="members.includes(option.principalId)"
                                    :data-testid="`calendar-member-${option.principalId}`"
                                    @click="emit('toggle-member', option.principalId)"
                                >
                                    {{ option.label }}
                                </button>
                            </div>
                        </section>
                        <p v-if="busyLoading" class="mt-1 text-[11px] text-muted-foreground">
                            {{ t("workspaceNav.calendarSidebar.teamLoading") }}
                        </p>
                        <p v-else-if="busyError" class="mt-1 text-[11px] text-destructive">
                            {{ busyError }}
                        </p>
                        <p v-else class="mt-1 text-[11px] text-muted-foreground">
                            {{ busyWindowLabel }}
                        </p>
                    </div>
                </SheetContent>
            </Sheet>
        </div>

        <section
            class="hidden rounded-lg border border-border bg-card p-3 lg:block"
            aria-labelledby="calendar-sources-title"
        >
            <h2 id="calendar-sources-title" class="text-xs font-medium text-muted-foreground">
                {{ t("workspaceNav.calendarSidebar.sourcesTitle") }}
            </h2>
            <div class="mt-2">
                <CalendarSubscriptionList
                    :subscriptions="subscriptions"
                    @toggle-subscription="emit('toggle-subscription', $event)"
                />
            </div>
            <section class="mt-3" data-testid="calendar-member-filter-desktop">
                <h3 class="text-[11px] font-medium text-muted-foreground">
                    {{ t("workspaceNav.calendarSidebar.memberFilterTitle") }}
                </h3>
                <p v-if="memberOptions.length === 0" class="mt-1 text-[11px] text-muted-foreground">
                    {{ t("workspaceNav.calendarSidebar.memberFilterEmpty") }}
                </p>
                <div v-else class="mt-1 flex flex-wrap gap-1">
                    <button
                        v-for="option in memberOptions"
                        :key="option.principalId"
                        type="button"
                        class="rounded border px-1.5 py-0.5 text-[11px] transition-colors focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                        :class="
                            members.includes(option.principalId)
                                ? 'border-selected-indicator bg-selected-bg text-selected-fg'
                                : 'border-border text-muted-foreground hover:bg-muted'
                        "
                        :aria-pressed="members.includes(option.principalId)"
                        :data-testid="`calendar-member-desktop-${option.principalId}`"
                        @click="emit('toggle-member', option.principalId)"
                    >
                        {{ option.label }}
                    </button>
                </div>
            </section>
            <p class="mt-2 text-[11px] leading-snug text-muted-foreground">
                {{ t("workspaceNav.calendarSidebar.availabilityHint") }}
            </p>
            <p v-if="busyLoading" class="mt-1 text-[11px] text-muted-foreground">
                {{ t("workspaceNav.calendarSidebar.teamLoading") }}
            </p>
            <p v-else-if="busyError" class="mt-1 text-[11px] text-destructive">{{ busyError }}</p>
            <p v-else class="mt-1 text-[11px] text-muted-foreground">{{ busyWindowLabel }}</p>
        </section>
    </aside>
</template>
