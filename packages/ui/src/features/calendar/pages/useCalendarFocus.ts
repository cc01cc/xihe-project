import type { Ref } from "vue";
import type { CalendarEventRow, CalendarViewKind } from "../components/calendarTypes";
import {
    startOfLocalDay,
    type CalendarDateWindow,
    type CalendarScheduleLayout,
} from "../components/calendarTime";
import type { CalendarSubscription } from "../components/calendarIdentity";
import { calendarIdentityOf } from "../components/calendarIdentity";

interface CalendarFocusOptions {
    compactViewport: boolean;
    focusedId: Ref<string | null>;
    events: Ref<CalendarEventRow[]>;
    anchorDate: Ref<Date>;
    actualSelectedDate: Ref<Date>;
    selectedGridEventId: Ref<string>;
    subscriptions: Ref<CalendarSubscription[]>;
    activeView: Ref<CalendarViewKind>;
    scheduleLayout: Ref<CalendarScheduleLayout>;
    actualLayout: Ref<CalendarScheduleLayout>;
    requestEvents: (
        view: CalendarViewKind,
        window: CalendarDateWindow,
    ) => Promise<CalendarEventRow[]>;
}

export function useCalendarFocus(options: CalendarFocusOptions) {
    let appliedFocusId: string | null = null;
    let resolvingFocusId: string | null = null;

    function probeWindow(): CalendarDateWindow {
        const from = new Date(options.anchorDate.value);
        from.setDate(from.getDate() - 180);
        const to = new Date(options.anchorDate.value);
        to.setDate(to.getDate() + 180);
        return { from: from.toISOString(), to: to.toISOString() };
    }

    function apply(focused: CalendarEventRow, focusId: string): void {
        appliedFocusId = focusId;
        const target = startOfLocalDay(new Date(focused.startsAt));
        options.anchorDate.value = target;
        options.actualSelectedDate.value = target;
        options.selectedGridEventId.value = focused.id;
        const identityKey = calendarIdentityOf(focused).key;
        const subscription = options.subscriptions.value.find(
            (item) => item.identity.key === identityKey,
        );
        if (subscription) subscription.visible = true;
        options.activeView.value = focused.view;
        if (options.compactViewport) {
            options.scheduleLayout.value = "list";
            options.actualLayout.value = "list";
        } else if (focused.view === "actual") {
            options.actualLayout.value = "week";
        } else {
            options.scheduleLayout.value = "week";
        }
    }

    async function resolve(): Promise<void> {
        const focusedId = options.focusedId.value;
        if (!focusedId) {
            appliedFocusId = null;
            return;
        }
        if (appliedFocusId === focusedId) return;
        // The previous application belongs to another focus value. Even if the new
        // target is missing, returning to the old value later must reapply it.
        appliedFocusId = null;
        const loaded = options.events.value.find((event) => event.id === focusedId);
        if (loaded) {
            apply(loaded, focusedId);
            return;
        }

        // A newer focus value wins even if an older probe is still in flight.
        if (resolvingFocusId === focusedId) return;
        resolvingFocusId = focusedId;
        const window = probeWindow();
        try {
            const [actualEvents, scheduleEvents] = await Promise.all([
                options.requestEvents("actual", window),
                options.requestEvents("schedule", window),
            ]);
            if (options.focusedId.value !== focusedId) return;
            const focused = [...actualEvents, ...scheduleEvents].find(
                (event) => event.id === focusedId,
            );
            if (focused) apply(focused, focusedId);
        } finally {
            if (resolvingFocusId === focusedId) resolvingFocusId = null;
        }
    }

    function applyLoaded(events: CalendarEventRow[]): void {
        const focusedId = options.focusedId.value;
        if (appliedFocusId === focusedId || !focusedId) return;
        const focused = events.find((event) => event.id === focusedId);
        if (focused) apply(focused, focusedId);
    }

    /** Drop the keyed application marker when the route leaves the focus contract. */
    function reset(): void {
        appliedFocusId = null;
    }

    return { resolve, applyLoaded, reset };
}
