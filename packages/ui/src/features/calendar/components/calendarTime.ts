import type { CalendarBusyBlock, CalendarEventRow } from "./calendarTypes";

export type CalendarScheduleLayout = "list" | "week" | "month";

export interface CalendarDayCell {
    date: Date;
    key: string;
    inMonth: boolean;
    isToday: boolean;
}

export interface CalendarDayLayout {
    date: Date;
    key: string;
    segments: CalendarWeekSegment[];
}

export interface CalendarWeekSegment {
    event: CalendarEventRow;
    dayKey: string;
    startMinute: number;
    endMinute: number;
    lane: number;
    laneCount: number;
    continuesBefore: boolean;
    continuesAfter: boolean;
}

export interface CalendarDateWindow {
    from: string;
    to: string;
}

export interface CalendarBusySegment extends CalendarBusyBlock {
    dayKey: string;
    startMinute: number;
    endMinute: number;
}

export interface CalendarWeekScrollTarget {
    minute: number;
    reason: "now" | "event" | "workday";
    eventId?: string;
}

const MINUTE_MS = 60_000;
const MONTH_CELL_COUNT = 42;
const DAY_MS = 24 * 60 * 60 * 1000;
const WEEK_START = new Date(2024, 0, 1);
const WORKDAY_START_MINUTE = 8 * 60;
const NOW_SCROLL_WINDOW = { start: 7 * 60, end: 21 * 60 };
const SCROLL_PADDING_MINUTES = 30;
const SCROLL_BLOCK_MINUTES = 60;

function intlLocale(locale: string): string {
    return locale.startsWith("zh") ? "zh-Hans" : "en";
}

function pad(value: number): string {
    return String(value).padStart(2, "0");
}

export function startOfLocalDay(date: Date): Date {
    return new Date(date.getFullYear(), date.getMonth(), date.getDate());
}

export function addCalendarDays(date: Date, amount: number): Date {
    const next = new Date(date);
    next.setDate(next.getDate() + amount);
    return next;
}

export function calendarDayKey(date: Date): string {
    return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`;
}

export function sameCalendarDay(left: Date, right: Date): boolean {
    return calendarDayKey(left) === calendarDayKey(right);
}

export function startOfCalendarWeek(date: Date): Date {
    const day = startOfLocalDay(date);
    const mondayOffset = (day.getDay() + 6) % 7;
    return addCalendarDays(day, -mondayOffset);
}

export function calendarWeekDays(date: Date): Date[] {
    const start = startOfCalendarWeek(date);
    return Array.from({ length: 7 }, (_, index) => addCalendarDays(start, index));
}

export function calendarMonthCells(anchor: Date): CalendarDayCell[] {
    const first = new Date(anchor.getFullYear(), anchor.getMonth(), 1);
    const gridStart = startOfCalendarWeek(first);
    const today = startOfLocalDay(new Date());
    return Array.from({ length: MONTH_CELL_COUNT }, (_, index) => {
        const date = addCalendarDays(gridStart, index);
        return {
            date,
            key: calendarDayKey(date),
            inMonth:
                date.getMonth() === first.getMonth() && date.getFullYear() === first.getFullYear(),
            isToday: sameCalendarDay(date, today),
        };
    });
}

export function weekLoadWindow(anchor: Date): CalendarDateWindow {
    const start = startOfCalendarWeek(anchor);
    return {
        from: addCalendarDays(start, -1).toISOString(),
        to: addCalendarDays(start, 8).toISOString(),
    };
}

export function monthLoadWindow(anchor: Date): CalendarDateWindow {
    const cells = calendarMonthCells(anchor);
    const start = cells[0]?.date ?? startOfLocalDay(anchor);
    const end = addCalendarDays(cells[cells.length - 1]?.date ?? start, 1);
    return {
        from: addCalendarDays(start, -1).toISOString(),
        to: addCalendarDays(end, 1).toISOString(),
    };
}

export function monthLabel(date: Date, locale: string): string {
    return new Intl.DateTimeFormat(intlLocale(locale), {
        year: "numeric",
        month: "long",
    }).format(date);
}

export function weekdayLabels(locale: string, width: "short" | "narrow" = "short"): string[] {
    const formatter = new Intl.DateTimeFormat(intlLocale(locale), { weekday: width });
    return Array.from({ length: 7 }, (_, index) =>
        formatter.format(addCalendarDays(WEEK_START, index)),
    );
}

export function weekdayLabel(
    date: Date,
    locale: string,
    width: "short" | "narrow" = "short",
): string {
    return new Intl.DateTimeFormat(intlLocale(locale), { weekday: width }).format(date);
}

export function calendarRangeLabel(start: Date, end: Date, locale: string): string {
    const formatter = new Intl.DateTimeFormat(intlLocale(locale), {
        month: "short",
        day: "numeric",
        year: "numeric",
    });
    return `${formatter.format(start)} – ${formatter.format(end)}`;
}

export function clockLabel(minuteOfDay: number): string {
    const normalized = Math.max(0, Math.min(24 * 60, Math.round(minuteOfDay)));
    return `${pad(Math.floor(normalized / 60))}:${pad(normalized % 60)}`;
}

export function minuteIntoDay(dayStart: Date, instant: Date): number {
    return Math.max(0, Math.floor((instant.getTime() - dayStart.getTime()) / MINUTE_MS));
}

export function eventClockLabel(event: CalendarEventRow): string {
    const start = new Date(event.startsAt);
    const end = new Date(event.endsAt);
    if (Number.isNaN(start.getTime()) || Number.isNaN(end.getTime())) return "";
    const startDay = startOfLocalDay(start);
    const startMinute = minuteIntoDay(startDay, start);
    const endMinute =
        end.getTime() === addCalendarDays(startDay, 1).getTime()
            ? 24 * 60
            : minuteIntoDay(startOfLocalDay(end), end);
    return `${clockLabel(startMinute)}–${clockLabel(endMinute)}`;
}

export function buildCalendarDayLayouts(
    events: CalendarEventRow[],
    days: Date[],
): CalendarDayLayout[] {
    return days.map((date) => {
        const dayStart = startOfLocalDay(date);
        const dayEnd = addCalendarDays(dayStart, 1);
        const dayStartMs = dayStart.getTime();
        const dayMinutes = Math.max(1, (dayEnd.getTime() - dayStartMs) / MINUTE_MS);
        const segments = events
            .map((event) => {
                const start = new Date(event.startsAt);
                const end = new Date(event.endsAt);
                if (Number.isNaN(start.getTime()) || Number.isNaN(end.getTime())) return null;
                if (end.getTime() <= dayStartMs || start.getTime() >= dayEnd.getTime()) {
                    return null;
                }
                const clampedStart = Math.max(start.getTime(), dayStartMs);
                const clampedEnd = Math.min(end.getTime(), dayEnd.getTime());
                const startMinute = Math.max(0, minuteIntoDay(dayStart, new Date(clampedStart)));
                const endMinute = Math.min(
                    Math.round(dayMinutes),
                    minuteIntoDay(dayStart, new Date(clampedEnd)),
                );
                if (endMinute <= startMinute) return null;
                return {
                    event,
                    dayKey: calendarDayKey(dayStart),
                    startMinute,
                    endMinute,
                    lane: 0,
                    laneCount: 1,
                    continuesBefore: start.getTime() < dayStartMs,
                    continuesAfter: end.getTime() > dayEnd.getTime(),
                } satisfies CalendarWeekSegment;
            })
            .filter((segment): segment is CalendarWeekSegment => segment !== null)
            .sort(
                (left, right) =>
                    left.startMinute - right.startMinute ||
                    left.endMinute - right.endMinute ||
                    left.event.id.localeCompare(right.event.id),
            );
        const laneEnds: number[] = [];
        for (const segment of segments) {
            const lane = laneEnds.findIndex((endMinute) => endMinute <= segment.startMinute);
            if (lane < 0) {
                segment.lane = laneEnds.length;
                laneEnds.push(segment.endMinute);
            } else {
                segment.lane = lane;
                laneEnds[lane] = segment.endMinute;
            }
        }
        const laneCount = Math.max(1, laneEnds.length);
        for (const segment of segments) segment.laneCount = laneCount;
        return {
            date: dayStart,
            key: calendarDayKey(dayStart),
            segments,
        };
    });
}

export function buildCalendarDayLayout(events: CalendarEventRow[], date: Date): CalendarDayLayout {
    return (
        buildCalendarDayLayouts(events, [date])[0] ?? {
            date: startOfLocalDay(date),
            key: calendarDayKey(startOfLocalDay(date)),
            segments: [],
        }
    );
}

export function calendarDayDurationMs(date: Date): number {
    const start = startOfLocalDay(date);
    const end = addCalendarDays(start, 1);
    return Math.max(DAY_MS, end.getTime() - start.getTime());
}

export function buildCalendarBusySegments(
    blocks: CalendarBusyBlock[],
    days: Date[],
): CalendarBusySegment[] {
    const segments: CalendarBusySegment[] = [];
    for (const day of days) {
        const dayStart = startOfLocalDay(day);
        const dayEnd = addCalendarDays(dayStart, 1);
        const dayStartMs = dayStart.getTime();
        const dayMinutes = Math.max(1, (dayEnd.getTime() - dayStartMs) / MINUTE_MS);
        for (const block of blocks) {
            const start = new Date(block.startsAt);
            const end = new Date(block.endsAt);
            if (Number.isNaN(start.getTime()) || Number.isNaN(end.getTime())) continue;
            if (end.getTime() <= dayStartMs || start.getTime() >= dayEnd.getTime()) continue;
            const clampedStartMs = Math.max(start.getTime(), dayStartMs);
            const startMinute = Math.max(0, minuteIntoDay(dayStart, new Date(clampedStartMs)));
            const clampedEndMs = Math.min(end.getTime(), dayEnd.getTime());
            const endMinute = Math.min(
                Math.round(dayMinutes),
                minuteIntoDay(dayStart, new Date(clampedEndMs)),
            );
            if (endMinute <= startMinute) continue;
            segments.push({
                ...block,
                dayKey: calendarDayKey(dayStart),
                startMinute,
                endMinute,
            });
        }
    }
    return segments;
}

function clampScrollMinute(minute: number): number {
    return Math.max(0, Math.min(24 * 60 - 60, Math.round(minute)));
}

/**
 * Month and week must share one scroll grid: round down to the hour so the
 * initial viewport never opens on a half-hour row (`01:00` offset symptom).
 */
export function floorScrollMinute(minute: number): number {
    const clamped = clampScrollMinute(minute);
    return Math.floor(clamped / SCROLL_BLOCK_MINUTES) * SCROLL_BLOCK_MINUTES;
}

/**
 * Month first-screen contract: the selected row starts a full week and
 * contains today when today is in the anchored month.
 */
export function monthFirstVisibleRow(anchor: Date, today: Date = new Date()): number {
    const cells = calendarMonthCells(anchor);
    const todayIndex = cells.findIndex((cell) => cell.inMonth && sameCalendarDay(cell.date, today));
    if (todayIndex >= 0) return Math.floor(todayIndex / 7);
    return 0;
}

export function resolveWeekInitialScrollTarget(
    events: CalendarEventRow[],
    weekDays: Date[],
    now: Date = new Date(),
): CalendarWeekScrollTarget {
    const layouts = buildCalendarDayLayouts(events, weekDays);
    const segments = layouts.flatMap((layout, dayIndex) =>
        layout.segments.map((segment) => ({ ...segment, dayIndex })),
    );
    const earliest = [...segments].sort(
        (left, right) =>
            left.dayIndex - right.dayIndex ||
            left.startMinute - right.startMinute ||
            left.event.id.localeCompare(right.event.id),
    )[0];
    const todayIndex = weekDays.findIndex((day) => sameCalendarDay(day, now));
    const nowMinute = minuteIntoDay(startOfLocalDay(now), now);
    const clampedNow = clampScrollMinute(nowMinute - SCROLL_PADDING_MINUTES);

    if (todayIndex >= 0) {
        const todaySegments = segments
            .filter((segment) => segment.dayIndex === todayIndex)
            .sort((left, right) => left.startMinute - right.startMinute);
        const upcoming = todaySegments.find((segment) => segment.endMinute >= nowMinute);
        if (upcoming) {
            const minute = Math.min(clampedNow, clampScrollMinute(upcoming.startMinute));
            return {
                minute: floorScrollMinute(minute),
                reason: minute <= upcoming.startMinute ? "now" : "event",
                eventId: upcoming.event.id,
            };
        }
        const lastToday = todaySegments[todaySegments.length - 1];
        if (lastToday) {
            return {
                minute: floorScrollMinute(lastToday.startMinute - SCROLL_PADDING_MINUTES),
                reason: "event",
                eventId: lastToday.event.id,
            };
        }
        if (
            earliest &&
            (nowMinute < NOW_SCROLL_WINDOW.start || nowMinute > NOW_SCROLL_WINDOW.end)
        ) {
            return {
                minute: floorScrollMinute(earliest.startMinute - SCROLL_PADDING_MINUTES),
                reason: "event",
                eventId: earliest.event.id,
            };
        }
        if (nowMinute < NOW_SCROLL_WINDOW.start || nowMinute > NOW_SCROLL_WINDOW.end) {
            return { minute: WORKDAY_START_MINUTE, reason: "workday" };
        }
        return { minute: floorScrollMinute(clampedNow), reason: "now" };
    }

    if (earliest) {
        return {
            minute: floorScrollMinute(earliest.startMinute - SCROLL_PADDING_MINUTES),
            reason: "event",
            eventId: earliest.event.id,
        };
    }
    return { minute: WORKDAY_START_MINUTE, reason: "workday" };
}
