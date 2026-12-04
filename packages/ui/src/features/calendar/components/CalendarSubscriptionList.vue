<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { Check } from "@lucide/vue";
import type { CalendarSubscription, CalendarSubscriptionGroup } from "./calendarIdentity";
import { identityDotClass } from "./calendarIdentity";

const { t } = useI18n();

const props = defineProps<{
    subscriptions: CalendarSubscription[];
}>();
const emit = defineEmits<{
    "toggle-subscription": [key: string];
}>();

const GROUPS: readonly CalendarSubscriptionGroup[] = ["personal", "agent", "member"];
const groupedSubscriptions = computed(() =>
    GROUPS.map((group) => ({
        group,
        label: t(`workspaceNav.calendarSidebar.group.${group}`),
        rows: props.subscriptions.filter((subscription) => subscription.group === group),
    })),
);

function toggle(subscription: CalendarSubscription): void {
    emit("toggle-subscription", subscription.identity.key);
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
                    :key="subscription.identity.key"
                    type="button"
                    class="flex w-full items-center gap-2 rounded px-1.5 py-1 text-left text-sm transition-colors hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                    :aria-pressed="subscription.visible"
                    :data-testid="`calendar-source-${subscription.identity.key}`"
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
                    <span
                        class="size-2 shrink-0 rounded-full"
                        :class="identityDotClass(subscription.identity)"
                        aria-hidden="true"
                    />
                    <span class="min-w-0 flex-1 truncate">
                        {{
                            subscription.identity.label ??
                            t("workspaceNav.calendarSidebar.identityFallback", {
                                id: subscription.identity.id.slice(0, 8),
                            })
                        }}
                    </span>
                </button>
            </div>
        </section>
    </div>
</template>
