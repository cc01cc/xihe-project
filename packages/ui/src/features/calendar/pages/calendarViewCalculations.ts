import {
    addCalendarDays,
    calendarRangeLabel,
    monthLoadWindow,
    monthLabel,
    startOfCalendarWeek,
    weekLoadWindow,
    type CalendarDateWindow,
    type CalendarScheduleLayout,
} from "../components/calendarTime";
import type { CalendarViewKind } from "../components/calendarTypes";

/** 窄屏（<1024px）时日程默认走列表布局，避免月视图在手机上挤成一列。 */
export function startsCompactViewport(): boolean {
    if (typeof window === "undefined") return false;
    if (typeof window.matchMedia === "function") {
        return window.matchMedia("(max-width: 1023px)").matches;
    }
    return window.innerWidth < 1024;
}

/** 首屏锚点：`?anchor=YYYY-MM-DD` 优先，非法值回落今天。 */
export function initialAnchorDate(anchorQuery: unknown): Date {
    const requested = String(anchorQuery ?? "").trim();
    const parsed = requested ? new Date(`${requested}T00:00:00`) : null;
    return parsed && !Number.isNaN(parsed.getTime()) ? parsed : new Date();
}

/** 取数窗口由「视图 + 当前布局」共同决定；纯函数，不读组件 ref。 */
export function loadWindow(window: {
    view: CalendarViewKind;
    scheduleLayout: CalendarScheduleLayout;
    actualLayout: CalendarScheduleLayout;
    anchor: Date;
}): CalendarDateWindow {
    const { view, scheduleLayout, actualLayout, anchor } = window;
    if (view === "actual") {
        if (actualLayout === "month") return monthLoadWindow(anchor);
        if (actualLayout === "week") return weekLoadWindow(anchor);
        const from = new Date(anchor);
        from.setDate(from.getDate() - 30);
        const to = new Date(anchor);
        to.setDate(to.getDate() + 1);
        return {
            from: from.toISOString(),
            to: to.toISOString(),
        };
    }
    if (scheduleLayout === "week") return weekLoadWindow(anchor);
    if (scheduleLayout === "month") return monthLoadWindow(anchor);
    const from = new Date(anchor);
    from.setDate(from.getDate() - 1);
    const to = new Date(anchor);
    to.setDate(to.getDate() + 30);
    return {
        from: from.toISOString(),
        to: to.toISOString(),
    };
}

/** 布局标题（周区间 / 月名），locale 显式传入，便于单测。 */
export function layoutLabelFor(window: {
    view: CalendarViewKind;
    scheduleLayout: CalendarScheduleLayout;
    actualLayout: CalendarScheduleLayout;
    anchor: Date;
    locale: string;
}): string {
    const { view, scheduleLayout, actualLayout, anchor, locale } = window;
    if (view === "actual") {
        if (actualLayout === "month") return monthLabel(anchor, locale);
        if (actualLayout === "week") {
            const start = startOfCalendarWeek(anchor);
            return calendarRangeLabel(start, addCalendarDays(start, 6), locale);
        }
        return "";
    }
    if (scheduleLayout === "week") {
        const start = startOfCalendarWeek(anchor);
        return calendarRangeLabel(start, addCalendarDays(start, 6), locale);
    }
    if (scheduleLayout === "month") return monthLabel(anchor, locale);
    return "";
}
