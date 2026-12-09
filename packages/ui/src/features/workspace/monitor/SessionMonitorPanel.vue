<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute } from "vue-router";
import { RefreshCw } from "@lucide/vue";
import { api } from "../../../composables/api";
import { formatTime } from "../../../lib/dateFormat";
import { logger } from "../../../lib/logger";
import { shortId } from "../../../lib/shortId";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import ProviderRequestFingerprintPanel from "./ProviderRequestFingerprintPanel.vue";
import RunBudgetSummary from "./RunBudgetSummary.vue";
import RunTraceTimeline from "./RunTraceTimeline.vue";
import type {
    ChatTransportAttempt,
    RunTraceCompleteness,
    RunTraceResponse,
    RunTraceSourceName,
    RunTraceSourceStatus,
    RunTransportAttemptsResponse,
    SessionMonitorResponse,
    ProviderFingerprintAgainstOption,
} from "../../../types";
import { onSessionSignals } from "../chat/sessionEvents";
import {
    TRANSPORT_STAGES,
    liveRunAttempts,
    type LiveTransportAttempt,
} from "../chat/transportLive";

/**
 * PLAN-0507: right-panel Session monitor (activity / history / readiness).
 * Read-only aggregate of `GET /api/v1/chat/sessions/{id}/monitor`; refresh is
 * initial load + debounced invalidation from the shared chat SSE signals +
 * manual retry. It never opens a second SSE connection.
 */
/**
 * task-83 第三腿：两个 fetch seam。生产恒用 `api.*`；dev-only UI 预览注入 mock fetcher，
 * 面板用 fixture 渲染、不发请求（与 `ProviderRequestFingerprintPanel` 的 seam 同一模式）。
 * 只加 seam，不改渲染路径 —— 量出来的行宽才是产品的行宽。
 */
const props = withDefaults(
    defineProps<{
        sessionId: string;
        monitorFetcher?: typeof api.getSessionMonitor;
        attemptsFetcher?: typeof api.getRunAttempts;
        traceFetcher?: typeof api.getRunTrace;
        /**
         * 直接透传给 provider 指纹块（它自己已有 seam）。放在这里是因为**面板会自动选中
         * diagnoseRunId 并取 trace/指纹** —— 预览只注入上面的 fetcher 挡不住这两条请求。
         */
        fingerprintFetcher?: typeof api.getRunProviderRequestFingerprint;
        /**
         * task-112：回合用量/预算块（`RunBudgetSummary`）自己读 `GET /chat/runs/{runId}`，
         * 与上面四条不是同一个端点 —— 预览只挡四条时这一条仍会打到真 CP，所以单列一个 seam。
         */
        runStatusFetcher?: typeof api.getChatRunStatus;
    }>(),
    {
        monitorFetcher: undefined,
        attemptsFetcher: undefined,
        traceFetcher: undefined,
        fingerprintFetcher: undefined,
        runStatusFetcher: undefined,
    },
);
const { t, te } = useI18n();

const DEBOUNCE_MS = 500;
type Connection = "snapshot" | "live" | "stale";

const data = ref<SessionMonitorResponse | null>(null);
const loading = ref(true);
const loadFailed = ref(false);
const connection = ref<Connection>("snapshot");
const attempts = ref<RunTransportAttemptsResponse | null>(null);
const attemptsRunId = ref<string | null>(null);
const attemptsLoadFailed = ref(false);
const selectedTraceRunId = ref<string | null>(null);
const trace = ref<RunTraceResponse | null>(null);
const traceLoading = ref(false);
// task-602：上下文类型以**路由**为准（与 AppLayout 的 ws-less 门同一口径）。
// 面板自己的生命周期看不见路由语义，交给它就会在下一个人改面板时再漏回来。
const route = useRoute();
// 单测（jsdom、无 router）里 `useRoute()` 返回 undefined ⇒ 必须可选访问，否则面板整体崩。
const traceLoadFailed = ref(false);
const traceLoadingMore = ref(false);
const traceMoreFailed = ref(false);
let traceRequestGeneration = 0;
let consumedTraceCursors = new Set<string>();
let debounceTimer: ReturnType<typeof setTimeout> | null = null;
let inFlight = false;
let attemptsInFlight = false;
let rerunQueued = false;
let unsubscribe: (() => void) | null = null;

async function fetchMonitor(): Promise<void> {
    // ws-less（独立会话）路由上不得再取上一个工作区的会话监控（会带上旧工作区头）。
    if (route?.name === "standalone-chat") return;
    if (inFlight) {
        rerunQueued = true;
        return;
    }
    inFlight = true;
    try {
        data.value = await (props.monitorFetcher ?? api.getSessionMonitor)(props.sessionId);
        loadFailed.value = false;
        void fetchAttempts(diagnoseRunId.value);
    } catch (fetchError) {
        // Keep the last snapshot visible; the banner offers a retry.
        logger.warn("session monitor fetch failed", fetchError);
        loadFailed.value = true;
    } finally {
        loading.value = false;
        inFlight = false;
        if (rerunQueued) {
            rerunQueued = false;
            scheduleRefresh();
        }
    }
}

function scheduleRefresh(): void {
    if (debounceTimer !== null) clearTimeout(debounceTimer);
    debounceTimer = setTimeout(() => {
        debounceTimer = null;
        void fetchMonitor();
    }, DEBOUNCE_MS);
}

function subscribe(sessionId: string): void {
    unsubscribe?.();
    unsubscribe = onSessionSignals(sessionId, {
        onData: () => scheduleRefresh(),
        onConnection: (status) => {
            if (status === "live") {
                connection.value = "live";
                scheduleRefresh();
            } else {
                // Connection state tracks the SSE channel itself: an offline
                // signal can arrive before the first fetch resolves (the
                // transport latches errors, so it must not be dropped).
                connection.value = "stale";
            }
        },
    });
}

onMounted(() => {
    subscribe(props.sessionId);
    void fetchMonitor();
});

onBeforeUnmount(() => {
    unsubscribe?.();
    if (debounceTimer !== null) clearTimeout(debounceTimer);
    traceRequestGeneration += 1;
});

watch(
    () => props.sessionId,
    (id) => {
        data.value = null;
        loading.value = true;
        loadFailed.value = false;
        connection.value = "snapshot";
        trace.value = null;
        selectedTraceRunId.value = null;
        subscribe(id);
        void fetchMonitor();
    },
);

function retry(): void {
    loading.value = data.value === null;
    void fetchMonitor();
}

/*
 * PLAN-0508: transport diagnostics for the most recent Run. Durable attempt
 * rows come from `GET /chat/runs/{runId}/attempts`; the live SSE mirror
 * (`transportLive`) overrides rows that are still running so the stage
 * timeline stays fresh between refetches. The durable `lastProgressStage`
 * sample is displayed statically after a refresh — never extrapolated.
 */
const diagnoseRunId = computed<string | null>(
    () => data.value?.activity[0]?.runId ?? data.value?.history.recent[0]?.runId ?? null,
);

interface TraceRunOption {
    runId: string;
    label: string;
    active: boolean;
}

const traceRunOptions = computed<TraceRunOption[]>(() => {
    const options = new Map<string, TraceRunOption>();
    for (const item of data.value?.activity ?? []) {
        options.set(item.runId, {
            runId: item.runId,
            label: statusLabel(item.status),
            active: true,
        });
    }
    for (const item of data.value?.history.recent ?? []) {
        if (!options.has(item.runId)) {
            options.set(item.runId, {
                runId: item.runId,
                label: item.terminalOutcome ?? t("monitor.trace.unknown"),
                active: false,
            });
        }
    }
    return [...options.values()];
});

watch(traceRunOptions, (options) => {
    if (options.length === 0) {
        selectedTraceRunId.value = null;
    } else if (!options.some((option) => option.runId === selectedTraceRunId.value)) {
        selectedTraceRunId.value = options[0]?.runId ?? null;
    }
});

const selectedTraceRunActive = computed(
    () =>
        traceRunOptions.value.find((option) => option.runId === selectedTraceRunId.value)?.active ??
        false,
);

/**
 * PLAN-0679 T3.1: same-session baseline candidates for the provider-fingerprint diff —
 * every known turn except the one currently selected for the trace.
 */
const fingerprintAgainstOptions = computed<ProviderFingerprintAgainstOption[]>(() =>
    traceRunOptions.value
        .filter((option) => option.runId !== selectedTraceRunId.value)
        .map((option) => ({ runId: option.runId, label: option.label })),
);

watch(
    [selectedTraceRunId, selectedTraceRunActive],
    ([runId, active], [previousRunId, wasActive]) => {
        if (runId !== null && runId === previousRunId && wasActive && !active) {
            void fetchTrace(runId);
        }
    },
);

function selectTraceRun(value: string): void {
    selectedTraceRunId.value = value || null;
}

function isCurrentTraceRequest(generation: number, runId: string): boolean {
    return generation === traceRequestGeneration && selectedTraceRunId.value === runId;
}

async function fetchTrace(runId: string | null): Promise<void> {
    const generation = ++traceRequestGeneration;
    consumedTraceCursors = new Set();
    trace.value = null;
    traceLoadingMore.value = false;
    traceMoreFailed.value = false;
    traceLoadFailed.value = false;
    if (runId === null) {
        traceLoading.value = false;
        return;
    }

    traceLoading.value = true;
    try {
        const response = await (props.traceFetcher ?? api.getRunTrace)(runId, { limit: 100 });
        if (!isCurrentTraceRequest(generation, runId)) return;
        if (response.runId !== runId) throw new Error("Run trace response did not match request");
        trace.value = response;
    } catch {
        if (!isCurrentTraceRequest(generation, runId)) return;
        logger.warn("run trace fetch failed");
        traceLoadFailed.value = true;
    } finally {
        if (isCurrentTraceRequest(generation, runId)) traceLoading.value = false;
    }
}

function retryTrace(): void {
    void fetchTrace(selectedTraceRunId.value);
}

watch(selectedTraceRunId, (runId) => {
    void fetchTrace(runId);
});

async function loadMoreTrace(): Promise<void> {
    const current = trace.value,
        runId = selectedTraceRunId.value,
        cursor = current?.nextCursor;
    if (
        !current ||
        runId === null ||
        cursor === null ||
        cursor === undefined ||
        traceLoadingMore.value
    )
        return;

    if (consumedTraceCursors.has(cursor)) {
        traceMoreFailed.value = true;
        return;
    }

    const generation = traceRequestGeneration,
        asOf = current.asOf;
    traceLoadingMore.value = true;
    traceMoreFailed.value = false;
    try {
        const page = await (props.traceFetcher ?? api.getRunTrace)(runId, { cursor, limit: 100 });
        if (!isCurrentTraceRequest(generation, runId)) return;
        if (page.runId !== runId || page.asOf !== asOf) {
            throw new Error("Run trace page did not match its snapshot");
        }

        consumedTraceCursors.add(cursor);
        const eventIds = new Set(current.events.map((event) => event.eventId));
        const appended = page.events.filter((event) => {
            if (eventIds.has(event.eventId)) return false;
            eventIds.add(event.eventId);
            return true;
        });
        const sourceStatuses = new Map<RunTraceSourceName, RunTraceSourceStatus>();
        for (const source of current.sources) sourceStatuses.set(source.source, source.status);
        let conflictingSource = false;
        for (const source of page.sources) {
            const existing = sourceStatuses.get(source.source);
            if (existing !== undefined && existing !== source.status) {
                sourceStatuses.set(
                    source.source,
                    existing === "unknown" || source.status === "unknown"
                        ? "unknown"
                        : "unavailable",
                );
                conflictingSource = true;
            } else if (existing === undefined) {
                sourceStatuses.set(source.source, source.status);
            }
        }
        const completeness: RunTraceCompleteness =
            current.completeness === "unknown" ||
            page.completeness === "unknown" ||
            [...sourceStatuses.values()].includes("unknown")
                ? "unknown"
                : conflictingSource ||
                    current.completeness === "partial" ||
                    page.completeness === "partial"
                  ? "partial"
                  : "complete";
        trace.value = {
            ...current,
            completeness,
            sources: [...sourceStatuses].map(([source, status]) => ({ source, status })),
            events: [...current.events, ...appended],
            nextCursor: page.nextCursor,
        };
    } catch {
        if (!isCurrentTraceRequest(generation, runId)) return;
        logger.warn("run trace page fetch failed");
        traceMoreFailed.value = true;
    } finally {
        if (isCurrentTraceRequest(generation, runId)) traceLoadingMore.value = false;
    }
}

const traceHasMore = computed(() => trace.value !== null && trace.value.nextCursor !== null);

const transportAggregate = computed(() => data.value?.transport);

async function fetchAttempts(runId: string | null): Promise<void> {
    if (attemptsInFlight) return;
    if (runId === null) {
        attempts.value = null;
        attemptsRunId.value = null;
        attemptsLoadFailed.value = false;
        return;
    }
    attemptsInFlight = true;
    try {
        attempts.value = await (props.attemptsFetcher ?? api.getRunAttempts)(runId);
        attemptsRunId.value = runId;
        attemptsLoadFailed.value = false;
    } catch (fetchError) {
        logger.warn("run transport attempts fetch failed", fetchError);
        attemptsLoadFailed.value = true;
    } finally {
        attemptsInFlight = false;
    }
}

interface TransportAttemptView {
    attemptId: string;
    seq: number;
    status: "running" | "terminal";
    outcome: string | null;
    errorCode: string | number | null;
    durationMs: number | null;
    firstChunkMs: number | null;
    chunkCount: number | null;
    uploadBytes: number | null;
    downloadBytes: number | null;
    startedAt: string;
    endedAt: string | null;
    stage: string | null;
    stageElapsedMs: number | null;
}

function durableView(row: ChatTransportAttempt): TransportAttemptView {
    return {
        attemptId: row.attemptId,
        seq: row.seq,
        status: row.status,
        outcome: row.outcome,
        errorCode: row.errorCode,
        durationMs: row.durationMs,
        firstChunkMs: row.firstChunkMs,
        chunkCount: row.chunkCount,
        uploadBytes: row.uploadBytes,
        downloadBytes: row.downloadBytes,
        startedAt: row.startedAt,
        endedAt: row.endedAt,
        stage: row.lastProgressStage,
        stageElapsedMs: row.lastProgressElapsedMs,
    };
}

function liveView(row: LiveTransportAttempt): TransportAttemptView {
    return {
        attemptId: row.attemptId,
        seq: row.seq,
        status: row.status,
        outcome: row.outcome,
        errorCode: row.errorCode,
        durationMs: row.durationMs,
        firstChunkMs: row.firstChunkMs,
        chunkCount: row.chunkCount,
        uploadBytes: row.uploadBytes,
        downloadBytes: row.downloadBytes,
        startedAt: row.startedAt,
        endedAt: row.endedAt,
        stage: row.stage,
        stageElapsedMs: row.stageElapsedMs,
    };
}

const mergedAttempts = computed<TransportAttemptView[]>(() => {
    const runId = attemptsRunId.value ?? diagnoseRunId.value;
    if (!runId) return [];
    const durableRows = attemptsRunId.value === runId ? (attempts.value?.attempts ?? []) : [];
    const liveById = new Map(
        liveRunAttempts(props.sessionId, runId).map((row) => [row.attemptId, row]),
    );
    const rows: TransportAttemptView[] = [];
    const seen = new Set<string>();
    for (const row of durableRows) {
        const live = liveById.get(row.attemptId);
        // A fetched running row lags the live mirror; a fetched terminal row is
        // the authoritative projection (exact metrics, CP partial reconcile).
        rows.push(live && row.status === "running" ? liveView(live) : durableView(row));
        seen.add(row.attemptId);
    }
    for (const live of liveById.values()) {
        if (!seen.has(live.attemptId)) rows.push(liveView(live));
    }
    rows.sort((left, right) => left.seq - right.seq);
    return rows;
});

const latestAttempt = computed<TransportAttemptView | null>(
    () => mergedAttempts.value[mergedAttempts.value.length - 1] ?? null,
);

const stageCells = computed(() => {
    const attempt = latestAttempt.value;
    return TRANSPORT_STAGES.map((stage) => {
        let value = "—";
        if (attempt) {
            if (stage === "attempt_started") value = formatTime(attempt.startedAt);
            else if (stage === "first_chunk")
                value =
                    attempt.firstChunkMs !== null
                        ? formatMs(attempt.firstChunkMs)
                        : attempt.stage === "first_chunk"
                          ? formatMs(attempt.stageElapsedMs)
                          : "—";
            else if (stage === "streaming")
                value = attempt.stage === "streaming" ? formatMs(attempt.stageElapsedMs) : "—";
            else if (stage === "attempt_finished")
                value = attempt.status === "terminal" ? formatMs(attempt.durationMs) : "—";
        }
        return {
            stage,
            value,
            active: attempt?.status === "running" && attempt.stage === stage,
        };
    });
});

const runIdentity = computed<string | null>(() => {
    const run = attempts.value;
    if (!run || attemptsRunId.value === null || attemptsRunId.value !== diagnoseRunId.value)
        return null;
    const first = run.attempts[0];
    if (!first) return null;
    const modelPart = [first.provider, first.model]
        .filter((part): part is string => Boolean(part))
        .join(" · ");
    const connectionPart = first.connectionId
        ? `${shortId(first.connectionId)}@${first.connectionRevision ?? "?"}`
        : "";
    return [modelPart, connectionPart].filter(Boolean).join(" · ") || null;
});

const counts = computed(() => Object.entries(data.value?.history.counts ?? {}));

const runIdShort = (runId: string): string => shortId(runId);

const formatMs = (value: number | null): string => (value === null ? "—" : `${value} ms`);

function bytesLabel(value: number | null): string {
    // v1 wire bytes are fixed null/unknown; never fabricate a size.
    return value === null ? t("monitor.transport.unknown") : `${value} B`;
}

/*
 * task-86（2026-11-17）：三个 chip 家族的字色按「字 + 自家 10% 同色 tint」的**最差组合**取值，
 * 而不是只按中性底面 —— tint 底面 = 该色 10% 叠 bearer 面（逐层 over() 合成）。
 * 判据 WCAG 2.2 SC 1.4.3 正文 4.5:1（DEV-011:196）。
 *
 * **本注释不复制读数**（`D-1767`）。原值与新值的对比见证据包
 * `internal/A03-xihe/evidence/2026-11-17-ui-contrast-probe/`，按其合成口径可复算。
 *
 * 一条必须留下的判断（不含数字，故不是读数）：emerald-700 对 tint 够用，但**同一个 chip
 * 也会落在 `--muted` 底上**（outcomeChipClass 与 statusChipClass 共用渲染位置）⇒ 取值要按
 * 「两种底面里更差的那个」定，不能只按自己那层 tint 定。这条是本文件选 -800 而非 -700 的理由。
 */
function statusChipClass(status: string): string {
    if (status === "awaiting_approval") return "bg-amber-500/10 text-amber-800 dark:text-amber-300";
    if (status === "cancelling") return "bg-orange-500/10 text-orange-700 dark:text-orange-300";
    return "bg-primary/10 text-primary";
}

function statusLabel(status: string): string {
    const key = `monitor.status.${status}`;
    return te(key) ? t(key) : status;
}

function outcomeChipClass(outcome: string | null): string {
    /* 取值按「对本家 10% tint」的最差组合定；读数见 task-86 对比度探针，本处不复制（D-1767）。 */
    if (outcome === "success") return "bg-emerald-500/10 text-emerald-800 dark:text-emerald-300";
    if (outcome === "error" || outcome === "failed" || outcome === "partial")
        return "bg-red-500/10 text-red-700 dark:text-red-300";
    return "bg-muted text-muted-foreground";
}

const connectionChipClass = computed(() => {
    /* 裸字无 tint ⇒ 底面是 background（不是 tint）：旧值对 background 只有 3.x，故下沉到 -800。
       取值依据见 task-86 对比度探针，本处不复制读数（D-1767）。 */
    if (connection.value === "live") return "text-emerald-800 dark:text-emerald-300";
    if (connection.value === "stale") return "text-amber-800 dark:text-amber-300";
    return "text-muted-foreground";
});

/**
 * task-2187：`READY`（连接可用性）与 `missing_credentials`（Agent 进程级 LLM 就绪）是两个维度。
 * 两者解码后语义不同 ⇒ 追加一行解释；相同时保持安静，避免制造新的噪音。
 */
const readinessMismatch = computed(() => {
    const readiness = data.value?.readiness;
    const connectionFact = readiness?.connection;
    if (!readiness || !connectionFact || typeof connectionFact.status !== "string") return null;
    const connectionReady = connectionFact.status.toUpperCase() === "READY";
    const agentReady = readiness.agent.llmReady === "ready";
    if (connectionReady && !agentReady) return "connectionReadyAgentNot";
    if (!connectionReady && agentReady) return "agentReadyConnectionNot";
    return null;
});
</script>

<template>
    <div class="flex min-h-0 flex-1 flex-col" data-testid="session-monitor-panel">
        <div class="flex shrink-0 items-center gap-2 border-b px-3 py-1.5 text-xs">
            <span
                class="inline-flex items-center gap-1"
                :class="connectionChipClass"
                data-testid="monitor-connection-chip"
            >
                <span class="size-1.5 rounded-full bg-current" aria-hidden="true" />
                {{ t(`monitor.connection.${connection}`) }}
            </span>
            <span class="flex-1" />
            <button
                type="button"
                class="rounded p-1 text-muted-foreground transition-colors hover:bg-accent hover:text-foreground"
                data-testid="monitor-refresh"
                :title="t('monitor.refresh')"
                :aria-label="t('monitor.refresh')"
                @click="retry"
            >
                <RefreshCw class="size-3.5" aria-hidden="true" />
            </button>
        </div>

        <div class="min-h-0 flex-1 space-y-3 overflow-auto p-3">
            <div
                v-if="connection === 'stale'"
                class="rounded border border-amber-500/40 bg-amber-500/10 px-2 py-1.5 text-xs text-amber-800 dark:text-amber-300"
                data-testid="monitor-stale-banner"
            >
                {{ t("monitor.staleNote") }}
            </div>
            <div
                v-if="loadFailed && data"
                class="flex items-center gap-2 rounded border border-red-500/40 bg-red-500/10 px-2 py-1.5 text-xs text-red-800 dark:text-red-300"
                data-testid="monitor-fetch-failed-banner"
            >
                <span class="flex-1">{{ t("monitor.loadFailed") }}</span>
                <button
                    type="button"
                    class="rounded border border-current px-1.5 py-0.5"
                    @click="retry"
                >
                    {{ t("monitor.retry") }}
                </button>
            </div>

            <p v-if="loading" class="text-xs text-muted-foreground" data-testid="monitor-loading">
                {{ t("monitor.loading") }}
            </p>

            <div
                v-else-if="!data"
                class="flex flex-col items-center gap-2 rounded border px-3 py-6 text-xs text-muted-foreground"
                data-testid="monitor-error"
            >
                <span>{{ t("monitor.loadFailed") }}</span>
                <button
                    type="button"
                    class="rounded border px-2 py-1 hover:bg-accent"
                    @click="retry"
                >
                    {{ t("monitor.retry") }}
                </button>
            </div>

            <template v-else>
                <!-- Activity -->
                <section class="rounded border">
                    <header
                        class="flex items-center justify-between border-b px-2 py-1 text-xs text-muted-foreground"
                    >
                        <span class="font-medium">{{ t("monitor.activityTitle") }}</span>
                        <span class="text-xs">{{ t("monitor.activityTag") }}</span>
                    </header>
                    <div class="divide-y">
                        <div
                            v-for="item in data.activity"
                            :key="item.runId"
                            class="px-2 py-1.5 text-xs"
                            data-testid="monitor-activity-item"
                        >
                            <div class="flex items-center gap-2">
                                <span
                                    class="rounded-full px-1.5 py-0.5 text-xs"
                                    :class="statusChipClass(item.status)"
                                >
                                    {{ statusLabel(item.status) }}
                                </span>
                                <span class="font-mono text-xs text-muted-foreground">
                                    {{ runIdShort(item.runId) }}
                                </span>
                                <span class="flex-1" />
                                <span class="text-xs text-muted-foreground">
                                    {{ formatTime(item.createdAt) }}
                                </span>
                            </div>
                            <div
                                v-if="item.leaseExpired"
                                class="mt-1 text-xs text-amber-600 dark:text-amber-400"
                                data-testid="monitor-lease-expired"
                            >
                                {{ t("monitor.leaseExpired") }}
                            </div>
                        </div>
                        <p
                            v-if="data.activity.length === 0"
                            class="px-2 py-3 text-center text-xs text-muted-foreground"
                            data-testid="monitor-activity-empty"
                        >
                            {{ t("monitor.activityEmpty") }}
                        </p>
                    </div>
                </section>

                <!-- Transport (PLAN-0508) -->
                <section class="rounded border" data-testid="monitor-transport">
                    <header
                        class="flex items-center justify-between border-b px-2 py-1 text-xs text-muted-foreground"
                    >
                        <span class="font-medium">{{ t("monitor.transport.title") }}</span>
                        <span
                            v-if="transportAggregate"
                            class="text-xs"
                            data-testid="monitor-transport-aggregate"
                        >
                            {{
                                t("monitor.transport.aggregate", {
                                    attempts: transportAggregate.attemptCount,
                                    failed: transportAggregate.failedCount,
                                    partial: transportAggregate.partialCount,
                                })
                            }}
                        </span>
                    </header>
                    <div class="space-y-2 px-2 py-1.5 text-xs">
                        <template v-if="diagnoseRunId">
                            <div class="flex items-center gap-2">
                                <span
                                    class="font-mono text-xs text-muted-foreground"
                                    data-testid="monitor-transport-run"
                                >
                                    {{ runIdShort(diagnoseRunId) }}
                                </span>
                                <span
                                    v-if="runIdentity"
                                    class="truncate text-xs text-muted-foreground"
                                >
                                    {{ runIdentity }}
                                </span>
                            </div>
                            <div
                                class="grid grid-cols-4 gap-1.5"
                                data-testid="monitor-transport-stages"
                            >
                                <div
                                    v-for="cell in stageCells"
                                    :key="cell.stage"
                                    class="min-w-0 rounded bg-muted px-1.5 py-1"
                                    :class="cell.active ? 'ring-1 ring-primary/50' : ''"
                                    data-testid="monitor-transport-stage"
                                >
                                    <span class="block truncate text-xs text-muted-foreground">
                                        {{ t(`monitor.transport.stage.${cell.stage}`) }}
                                    </span>
                                    <span class="mt-0.5 block truncate font-mono text-xs">
                                        {{ cell.value }}
                                    </span>
                                </div>
                            </div>
                            <div
                                class="flex flex-wrap gap-x-3 gap-y-1 text-xs text-muted-foreground"
                                data-testid="monitor-transport-metrics"
                            >
                                <span>
                                    {{ t("monitor.transport.metrics.duration") }}
                                    <b class="font-mono">{{
                                        formatMs(latestAttempt?.durationMs ?? null)
                                    }}</b>
                                </span>
                                <span>
                                    {{ t("monitor.transport.metrics.firstChunk") }}
                                    <b class="font-mono">{{
                                        formatMs(latestAttempt?.firstChunkMs ?? null)
                                    }}</b>
                                </span>
                                <span>
                                    {{ t("monitor.transport.metrics.chunks") }}
                                    <b class="font-mono">{{ latestAttempt?.chunkCount ?? "—" }}</b>
                                </span>
                                <span>
                                    {{ t("monitor.transport.metrics.upload") }}
                                    <b class="font-mono">{{
                                        bytesLabel(latestAttempt?.uploadBytes ?? null)
                                    }}</b>
                                </span>
                                <span>
                                    {{ t("monitor.transport.metrics.download") }}
                                    <b class="font-mono">{{
                                        bytesLabel(latestAttempt?.downloadBytes ?? null)
                                    }}</b>
                                </span>
                            </div>
                            <div class="divide-y rounded border">
                                <div
                                    v-for="row in mergedAttempts"
                                    :key="row.attemptId"
                                    class="flex items-center gap-2 px-2 py-1"
                                    data-testid="monitor-transport-attempt"
                                >
                                    <span class="font-mono text-xs text-muted-foreground">
                                        #{{ row.seq }}
                                    </span>
                                    <span
                                        class="rounded-full px-1.5 py-0.5 text-xs"
                                        :class="
                                            outcomeChipClass(
                                                row.status === 'running' ? null : row.outcome,
                                            )
                                        "
                                    >
                                        {{
                                            row.status === "running"
                                                ? t("monitor.transport.running")
                                                : (row.outcome ?? "—")
                                        }}
                                    </span>
                                    <span
                                        class="flex-1 truncate font-mono text-xs text-muted-foreground"
                                    >
                                        {{ row.errorCode ?? formatMs(row.durationMs) }}
                                    </span>
                                    <span class="text-xs text-muted-foreground">
                                        {{ formatTime(row.endedAt ?? row.startedAt) }}
                                    </span>
                                </div>
                                <p
                                    v-if="mergedAttempts.length === 0"
                                    class="px-2 py-2 text-center text-xs text-muted-foreground"
                                    data-testid="monitor-transport-empty"
                                >
                                    {{ t("monitor.transport.empty") }}
                                </p>
                            </div>
                            <p
                                v-if="attemptsLoadFailed"
                                class="text-xs text-muted-foreground"
                                data-testid="monitor-transport-history-unavailable"
                            >
                                {{ t("monitor.transport.historyUnavailable") }}
                            </p>
                        </template>
                        <p
                            v-else
                            class="py-1 text-center text-xs text-muted-foreground"
                            data-testid="monitor-transport-empty"
                        >
                            {{ t("monitor.transport.empty") }}
                        </p>
                    </div>
                </section>

                <!-- PLAN-0509: select a real Run from Monitor data and load its durable trace. -->
                <section class="space-y-2" data-testid="monitor-run-trace">
                    <label class="block space-y-1 text-xs" for="monitor-trace-run-select">
                        <span class="font-medium">{{ t("monitor.trace.runLabel") }}</span>
                        <Select
                            :model-value="selectedTraceRunId ?? ''"
                            :disabled="traceRunOptions.length === 0"
                            @update:model-value="(value) => selectTraceRun(String(value ?? ''))"
                        >
                            <SelectTrigger
                                id="monitor-trace-run-select"
                                class="w-full min-w-0 rounded border bg-background px-2 py-1.5 text-xs disabled:data-placeholder:text-foreground"
                                :aria-label="t('monitor.trace.runLabel')"
                                data-testid="monitor-trace-run-select"
                            >
                                <SelectValue :placeholder="t('monitor.trace.runPlaceholder')" />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem
                                    v-for="option in traceRunOptions"
                                    :key="option.runId"
                                    :value="option.runId"
                                >
                                    {{
                                        t("monitor.trace.runOption", {
                                            runId: runIdShort(option.runId),
                                            label: option.label,
                                        })
                                    }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                    </label>
                    <!-- task-112: 选中回合的用量/预算读数（run 级，与 trace 事件级 usage 不同轴）。 -->
                    <RunBudgetSummary :run-id="selectedTraceRunId" :fetcher="runStatusFetcher" />
                    <RunTraceTimeline
                        :trace="trace"
                        :loading="traceLoading"
                        :error="traceLoadFailed"
                        :retry="retryTrace"
                        :has-more="traceHasMore"
                        :loading-more="traceLoadingMore"
                        :more-error="traceMoreFailed"
                        :load-more="loadMoreTrace"
                    />
                </section>

                <!-- PLAN-0679 T3.1: provider-request fingerprint of the selected turn, with an
                     optional same-session baseline for the two-run layer diff (design D7). -->
                <section
                    v-if="selectedTraceRunId"
                    class="space-y-2"
                    data-testid="monitor-provider-fingerprint"
                >
                    <ProviderRequestFingerprintPanel
                        :run-id="selectedTraceRunId"
                        :against-options="fingerprintAgainstOptions"
                        :fetcher="fingerprintFetcher"
                    />
                </section>

                <!-- History -->
                <section class="rounded border">
                    <header
                        class="flex items-center justify-between border-b px-2 py-1 text-xs text-muted-foreground"
                    >
                        <span class="font-medium">{{ t("monitor.historyTitle") }}</span>
                        <span class="text-xs">
                            {{ t("monitor.historyWindowTag", { size: data.history.windowSize }) }}
                        </span>
                    </header>
                    <div class="px-2 py-1.5">
                        <div v-if="counts.length > 0" class="flex flex-wrap gap-1">
                            <span
                                v-for="[outcome, count] in counts"
                                :key="outcome"
                                class="rounded-full px-1.5 py-0.5 text-xs"
                                :class="outcomeChipClass(outcome === 'unknown' ? null : outcome)"
                                data-testid="monitor-history-count"
                            >
                                {{ outcome }} · {{ count }}
                            </span>
                        </div>
                    </div>
                    <div class="divide-y border-t">
                        <div
                            v-for="item in data.history.recent"
                            :key="item.runId"
                            class="flex items-center gap-2 px-2 py-1 text-xs"
                            data-testid="monitor-history-item"
                        >
                            <span
                                class="rounded-full px-1.5 py-0.5 text-xs"
                                :class="outcomeChipClass(item.terminalOutcome)"
                            >
                                {{ item.terminalOutcome ?? "—" }}
                            </span>
                            <span class="flex-1 truncate font-mono text-xs text-muted-foreground">
                                {{ item.errorCode ?? runIdShort(item.runId) }}
                            </span>
                            <span class="text-xs text-muted-foreground">
                                {{ formatTime(item.terminalAt) }}
                            </span>
                        </div>
                        <p
                            v-if="data.history.recent.length === 0"
                            class="px-2 py-3 text-center text-xs text-muted-foreground"
                            data-testid="monitor-history-empty"
                        >
                            {{ t("monitor.historyEmpty") }}
                        </p>
                    </div>
                </section>

                <!-- Readiness -->
                <section class="rounded border" data-testid="monitor-readiness-section">
                    <header class="border-b px-2 py-1 text-xs font-medium text-muted-foreground">
                        {{ t("monitor.readinessTitle") }}
                    </header>
                    <div class="divide-y text-xs">
                        <p
                            class="px-2 pt-1 text-[11px] font-semibold tracking-wide text-muted-foreground"
                            data-testid="monitor-readiness-connection-heading"
                        >
                            {{ t("monitor.readinessConnectionHeading") }}
                        </p>
                        <div
                            class="flex items-center gap-2 px-2 py-1.5"
                            data-testid="monitor-connection-readiness"
                        >
                            <span class="flex-1 text-muted-foreground">
                                {{ t("monitor.readinessConnection") }}
                            </span>
                            <template v-if="data.readiness.connection">
                                <span class="rounded-full bg-muted px-1.5 py-0.5 text-xs">
                                    {{ data.readiness.connection.status }}
                                </span>
                                <span class="text-xs text-muted-foreground">
                                    {{ formatTime(data.readiness.connection.lastVerifiedAt) }}
                                </span>
                            </template>
                            <span
                                v-else
                                class="text-xs text-muted-foreground"
                                data-testid="monitor-connection-missing"
                            >
                                {{ t("monitor.notProvided") }}
                            </span>
                        </div>
                        <p
                            class="px-2 pt-1 text-[11px] font-semibold tracking-wide text-muted-foreground"
                            data-testid="monitor-readiness-agent-heading"
                        >
                            {{ t("monitor.readinessAgentHeading") }}
                        </p>
                        <div class="px-2 py-1.5" data-testid="monitor-agent-readiness">
                            <div class="flex items-center gap-2">
                                <span class="flex-1 text-muted-foreground">
                                    {{ t("monitor.readinessAgent") }}
                                </span>
                                <span
                                    class="rounded-full border border-dashed px-1.5 py-0.5 text-xs text-muted-foreground"
                                    data-testid="monitor-agent-global-tag"
                                    :title="t('monitor.agentGlobalLine')"
                                >
                                    {{ t("monitor.agentGlobalTag") }}
                                </span>
                                <span
                                    class="rounded-full bg-muted px-1.5 py-0.5 text-xs"
                                    data-testid="monitor-agent-llm-readiness"
                                >
                                    {{ data.readiness.agent.llmReady }}
                                </span>
                                <span class="text-xs text-muted-foreground">
                                    {{ formatTime(data.readiness.agent.verifiedAt) }}
                                </span>
                            </div>
                            <p
                                class="mt-1 text-[11px] leading-4 text-muted-foreground"
                                data-testid="monitor-agent-global-line"
                            >
                                {{ t("monitor.agentGlobalLine") }}
                            </p>
                        </div>
                        <p
                            v-if="readinessMismatch"
                            class="px-2 py-1.5 text-[11px] leading-4 text-amber-800 dark:text-amber-300"
                            data-testid="monitor-readiness-mismatch"
                            :data-mismatch="readinessMismatch"
                        >
                            {{
                                readinessMismatch === "connectionReadyAgentNot"
                                    ? t("monitor.readinessMismatchConnectionReadyAgentNot")
                                    : t("monitor.readinessMismatchAgentReadyConnectionNot")
                            }}
                        </p>
                        <div class="flex items-center gap-2 px-2 py-1.5">
                            <span class="flex-1 text-muted-foreground">
                                {{ t("monitor.readinessLastRun") }}
                            </span>
                            <template v-if="data.readiness.lastObservedRun">
                                <span
                                    class="rounded-full px-1.5 py-0.5 text-xs"
                                    :class="
                                        outcomeChipClass(
                                            data.readiness.lastObservedRun.terminalOutcome,
                                        )
                                    "
                                >
                                    {{ data.readiness.lastObservedRun.terminalOutcome ?? "—" }}
                                </span>
                                <span class="text-xs text-muted-foreground">
                                    {{ formatTime(data.readiness.lastObservedRun.terminalAt) }}
                                </span>
                            </template>
                            <span v-else class="text-xs text-muted-foreground">
                                {{ t("monitor.notProvided") }}
                            </span>
                        </div>
                    </div>
                </section>

                <p class="text-right text-xs text-muted-foreground">
                    {{ t("monitor.generatedAt", { time: formatTime(data.generatedAt) }) }}
                </p>
            </template>
        </div>
    </div>
</template>
