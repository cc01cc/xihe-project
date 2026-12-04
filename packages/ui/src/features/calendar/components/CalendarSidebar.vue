<script setup lang="ts">
import { ref } from "vue";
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
import type { CalendarSubscription } from "./calendarIdentity";

const { t } = useI18n();

const props = defineProps<{
    anchor: Date;
    busyBlocks: CalendarBusyBlock[];
    busyLoading: boolean;
    busyError: string;
    busyWindowLabel: string;
    subscriptions: CalendarSubscription[];
    newEventLabel?: string;
}>();
const emit = defineEmits<{
    selectDate: [date: Date];
    newEvent: [];
    "toggle-subscription": [key: string];
}>();

const sourcesOpen = ref(false);
</script>

<template>
    <aside class="flex min-w-0 flex-col gap-2 lg:gap-4" data-testid="calendar-sidebar">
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

        <div class="hidden lg:block">
            <CalendarMiniMonth
                :anchor="anchor"
                :busy-blocks="busyBlocks"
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
            <div class="mt-2">
                <CalendarSubscriptionList
                    :subscriptions="subscriptions"
                    @toggle-subscription="emit('toggle-subscription', $event)"
                />
            </div>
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
