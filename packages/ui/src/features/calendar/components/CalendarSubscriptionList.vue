<script setup lang="ts">
import { computed } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { Check } from "@lucide/vue";
import {
    CALENDAR_SUBSCRIPTION_GROUPS,
    timeVisibilityLabelKey,
    type CalendarSubscription,
    type CalendarSubscriptionGroup,
} from "./calendarSubscriptions";

const t = useT();
const runtimeT = useRuntimeT();

const props = defineProps<{
    subscriptions: CalendarSubscription[];
}>();
const emit = defineEmits<{
    "toggle-subscription": [calendarId: string];
}>();

const GROUPS: readonly CalendarSubscriptionGroup[] = CALENDAR_SUBSCRIPTION_GROUPS;
const groupedSubscriptions = computed(() =>
    GROUPS.map((group) => ({
        group,
        label: t(`workspaceNav.calendarSidebar.group.${group}`),
        rows: props.subscriptions.filter((subscription) => subscription.group === group),
    })),
);

function toggle(subscription: CalendarSubscription): void {
    emit("toggle-subscription", subscription.calendarId);
}
</script>

<template>
    <div class="space-y-3" data-testid="calendar-subscription-list">
        <section
            v-for="item in groupedSubscriptions"
            :key="item.group"
            :data-testid="`calendar-subscription-group-${item.group}`"
        >
            <h3 class="text-[11px] font-medium text-muted-foreground">{{ item.label }}</h3>
            <p v-if="item.rows.length === 0" class="mt-1 text-[11px] text-muted-foreground">
                {{ t("workspaceNav.calendarSidebar.group.empty") }}
            </p>
            <div v-else class="mt-1 space-y-0.5">
                <button
                    v-for="subscription in item.rows"
                    :key="subscription.calendarId"
                    type="button"
                    class="flex w-full items-center gap-2 rounded px-1.5 py-1 text-left text-sm transition-colors hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                    :aria-pressed="subscription.visible"
                    :aria-label="
                        t('workspaceNav.calendarSidebar.subscriptionToggleLabel', {
                            name: subscription.name,
                            visibility: runtimeT(
                                timeVisibilityLabelKey(subscription.timeVisibility),
                            ),
                        })
                    "
                    :data-testid="`calendar-source-${subscription.calendarId}`"
                    :data-calendar-id="subscription.calendarId"
                    :data-time-visibility="subscription.timeVisibility"
                    @click="toggle(subscription)"
                >
                    <span
                        class="flex size-4 items-center justify-center rounded border border-border"
                        :class="
                            subscription.visible
                                ? 'bg-primary text-primary-foreground'
                                : 'bg-background'
                        "
                    >
                        <Check v-if="subscription.visible" class="size-3" aria-hidden="true" />
                    </span>
                    <span class="min-w-0 flex-1 whitespace-normal break-words">{{
                        subscription.name
                    }}</span>
                    <span
                        class="shrink-0 rounded border border-border px-1 py-0.5 text-[10px] text-muted-foreground"
                        :data-testid="`calendar-source-visibility-${subscription.calendarId}`"
                    >
                        {{ runtimeT(timeVisibilityLabelKey(subscription.timeVisibility)) }}
                    </span>
                </button>
            </div>
        </section>
    </div>
</template>
