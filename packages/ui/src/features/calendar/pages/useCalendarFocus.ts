import type { Ref } from "vue";
import type { CalendarEventRow, CalendarViewKind } from "../components/calendarTypes";
import {
    startOfLocalDay,
    type CalendarDateWindow,
    type CalendarScheduleLayout,
} from "../components/calendarTime";

interface CalendarFocusOptions {
    compactViewport: boolean;
    focusedId: Ref<string | null>;
    events: Ref<CalendarEventRow[]>;
    anchorDate: Ref<Date>;
    actualSelectedDate: Ref<Date>;
    selectedGridEventId: Ref<string>;
    showPersonal: Ref<boolean>;
    activeView: Ref<CalendarViewKind>;
    scheduleLayout: Ref<CalendarScheduleLayout>;
    actualLayout: Ref<CalendarScheduleLayout>;
    requestEvents: (
        view: CalendarViewKind,
        window: CalendarDateWindow,
    ) => Promise<CalendarEventRow[]>;
}

export function useCalendarFocus(options: CalendarFocusOptions) {
    let applied = false;

    function probeWindow(): CalendarDateWindow {
        const from = new Date(options.anchorDate.value);
        from.setDate(from.getDate() - 180);
        const to = new Date(options.anchorDate.value);
        to.setDate(to.getDate() + 180);
        return { from: from.toISOString(), to: to.toISOString() };
    }

    function apply(focused: CalendarEventRow): void {
        if (applied) return;
        applied = true;
        const target = startOfLocalDay(new Date(focused.startsAt));
        options.anchorDate.value = target;
        options.actualSelectedDate.value = target;
        options.selectedGridEventId.value = focused.id;
        options.showPersonal.value = true;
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
        if (applied || !focusedId) return;
        const loaded = options.events.value.find((event) => event.id === focusedId);
        if (loaded) {
            apply(loaded);
            return;
        }

        const window = probeWindow();
        const [actualEvents, scheduleEvents] = await Promise.all([
            options.requestEvents("actual", window),
            options.requestEvents("schedule", window),
        ]);
        const focused = [...actualEvents, ...scheduleEvents].find(
            (event) => event.id === focusedId,
        );
        if (focused) apply(focused);
    }

    function applyLoaded(events: CalendarEventRow[]): void {
        const focusedId = options.focusedId.value;
        if (applied || !focusedId) return;
        const focused = events.find((event) => event.id === focusedId);
        if (focused) apply(focused);
    }

    return { resolve, applyLoaded };
}
