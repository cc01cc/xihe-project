const HISTORY_PERF_KEY = "xh:history-perf";
const HISTORY_PERF_MAX_ENTRIES = 200;

export interface HistoryPerfEntry {
    at: number;
    rows: number;
    firstKey: string;
    paused: boolean;
    pauseMs: number;
    grownPx: number;
    longTasks: number;
    totalMs: number;
}

const historyPerfLog: HistoryPerfEntry[] = [];
const historyPerfLongTasks: number[] = [];

export function historyPerfEnabled(): boolean {
    if (typeof window === "undefined") return false;
    if ((window as unknown as { __xhHistoryPerfOn?: boolean }).__xhHistoryPerfOn === true)
        return true;
    try {
        return window.localStorage.getItem(HISTORY_PERF_KEY) === "1";
    } catch {
        return false;
    }
}

export function historyPerfInstall(): void {
    const host = window as unknown as {
        __xhHistoryPerfReport?: () => unknown;
        __xhHistoryPerfReset?: () => void;
    };
    if (host.__xhHistoryPerfReport) return;
    if (typeof PerformanceObserver !== "undefined") {
        try {
            new PerformanceObserver((list) => {
                for (const entry of list.getEntries()) historyPerfLongTasks.push(entry.duration);
            }).observe({ type: "longtask", buffered: true });
        } catch {
            // 浏览器不支持 longtask 时其余指标照采。
        }
    }
    host.__xhHistoryPerfReport = () => ({
        prepends: historyPerfLog.map((entry) => ({ ...entry })),
        longTasks: {
            count: historyPerfLongTasks.length,
            totalMs: Math.round(historyPerfLongTasks.reduce((sum, duration) => sum + duration, 0)),
        },
    });
    host.__xhHistoryPerfReset = () => {
        historyPerfLog.length = 0;
        historyPerfLongTasks.length = 0;
    };
}

export function historyPerfLongTaskCount(): number {
    return historyPerfLongTasks.length;
}

export function recordHistoryPerf(entry: HistoryPerfEntry): void {
    historyPerfLog.push(entry);
    if (historyPerfLog.length > HISTORY_PERF_MAX_ENTRIES) historyPerfLog.shift();
}
