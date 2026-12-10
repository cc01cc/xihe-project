<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ChevronDown, ChevronRight } from "@lucide/vue";
import { useAuditStore } from "../../stores/audit";
import { formatDateTime } from "../../lib/dateFormat";
import type { AuditEntry } from "@/types";
import AuditTracePanel from "./AuditTracePanel.vue";
import ToolChainPanel from "./ToolChainPanel.vue";
import { onSessionSignals } from "../../features/workspace/chat/sessionEvents";
import { useChatStore } from "../../features/workspace/chat/stores/chat";
import { useSessionParticipantsStore } from "../../features/workspace/stores/sessionParticipants";
import { runStateLabelKey } from "../../features/workspace/chat/runStateView";
import { runShortCode } from "../../features/workspace/chat/runView";
import { buildAuditRunContexts } from "./auditRunContext";
import { clearRequestedAuditRun, requestedAuditRun } from "./auditNavigation";
import {
    SESSION_AUDIT_TYPES,
    auditEntryTitle,
    auditLoadState,
    auditTypeLabelKey,
    countByType,
    isAuditFailure,
    type AuditLoadState,
} from "./auditPresentation";

/**
 * task-2183 · 会话详情右栏「审计」面板。
 *
 * <p><b>默认 scope</b> = 当前 `sessionId`：请求只带 `sessionId` + `type`，既不叠加
 * workspace 也不叠加 principal，避免把「本会话」偷偷放大成「本工作区」。</p>
 *
 * <p>三类状态照 `auditLoadState` 分开渲染：空列表 ⇒「暂无记录」，403/授权码 ⇒「无权读取」，
 * 其他异常 ⇒「加载失败 + 重试」。绝不用空列表冒充无权限。</p>
 */
const props = defineProps<{ sessionId: string | null }>();

const { t } = useI18n();
const auditStore = useAuditStore();
const chatStore = useChatStore();
const participantsStore = useSessionParticipantsStore();

const selectedEntryId = ref<string | null>(null);
const traceOpen = ref(false);

const entries = computed(() => auditStore.entries);
const state = computed<AuditLoadState>(() =>
    auditLoadState({
        loading: auditStore.loading,
        error: auditStore.error,
        entryCount: entries.value.length,
    }),
);
const counts = computed(() => countByType(entries.value));
const runContexts = computed(() =>
    buildAuditRunContexts(
        props.sessionId ? chatStore.getMessages(props.sessionId) : [],
        participantsStore.participants ?? [],
    ),
);

function contextOf(entry: AuditEntry) {
    return entry.runId ? runContexts.value.get(entry.runId) : undefined;
}

function runLabel(runId?: string | null): string {
    const code = runShortCode(runId);
    return code ? `run-${code}` : "";
}

function statusLabel(entry: AuditEntry): string {
    if (entry.type === "chat_run") {
        const key = runStateLabelKey(entry.status);
        if (key) return t(key);
    }
    return entry.status;
}

function actionLabel(entry: AuditEntry): string {
    return t(auditTypeLabelKey(entry.type));
}

function joinNames(names: readonly string[]): string {
    return names.join(t("chat.delivery.listSeparator"));
}

function actorOf(entry: AuditEntry): string {
    return contextOf(entry)?.actorName ?? t("auditPanels.traceEmpty");
}

function toLabelOf(entry: AuditEntry): string {
    const context = contextOf(entry);
    return t("chat.delivery.to", {
        name: context?.to.length ? joinNames(context.to) : t("auditPanels.traceEmpty"),
    });
}

function ccLabelOf(entry: AuditEntry): string {
    const context = contextOf(entry);
    return t("chat.delivery.cc", { names: joinNames(context?.cc ?? []) });
}

/**
 * task-2183 follow-up: the panel used to fetch once on mount, so a run that finished
 * after the panel opened stayed invisible until the user switched sessions. Subscribe to
 * the session's existing SSE invalidation signal instead of opening a second stream, and
 * coalesce bursts with the same debounce shape the Monitor panel uses.
 */
const REFRESH_DEBOUNCE_MS = 400;
let refreshTimer: ReturnType<typeof setTimeout> | null = null;
let detachSignals: (() => void) | null = null;

function scheduleRefresh(): void {
    if (!props.sessionId) return;
    if (refreshTimer !== null) clearTimeout(refreshTimer);
    refreshTimer = setTimeout(() => {
        refreshTimer = null;
        load();
    }, REFRESH_DEBOUNCE_MS);
}

function attachSignals(): void {
    detachSignals?.();
    detachSignals = null;
    const sessionId = props.sessionId;
    if (!sessionId) return;
    detachSignals = onSessionSignals(sessionId, { onData: scheduleRefresh });
}

function load(): void {
    const sessionId = props.sessionId;
    if (!sessionId) return;
    selectedEntryId.value = null;
    traceOpen.value = false;
    auditStore.clearDetail();
    // 三类用同一 sessionId 分别取一页，再由 store 合成展示集；panel 不改变 scope。
    void auditStore.loadTypes({ sessionId }, SESSION_AUDIT_TYPES);
}

watch(
    () => props.sessionId,
    () => {
        attachSignals();
        load();
    },
    { immediate: true },
);

onBeforeUnmount(() => {
    detachSignals?.();
    detachSignals = null;
    if (refreshTimer !== null) clearTimeout(refreshTimer);
    refreshTimer = null;
});

function retry(): void {
    load();
}

function findRunElement(runId: string): HTMLElement | undefined {
    return Array.from(
        document.querySelectorAll<HTMLElement>("[data-run-block], [data-run-id]"),
    ).find((element) => element.dataset.runBlock === runId || element.dataset.runId === runId);
}

function jumpToRun(runId?: string | null): void {
    if (!runId) return;
    findRunElement(runId)?.scrollIntoView?.({ block: "center" });
}

function activateEntry(entry: AuditEntry): void {
    jumpToRun(entry.runId);
    void toggleTrace(entry);
}

async function toggleTrace(entry: AuditEntry): Promise<void> {
    if (traceOpen.value && selectedEntryId.value === entry.id) {
        traceOpen.value = false;
        selectedEntryId.value = null;
        auditStore.clearDetail();
        return;
    }
    selectedEntryId.value = entry.id;
    traceOpen.value = true;
    await auditStore.loadDetail(entry.type, entry.id);
}

async function retryTrace(entry: AuditEntry): Promise<void> {
    selectedEntryId.value = entry.id;
    traceOpen.value = true;
    await auditStore.loadDetail(entry.type, entry.id);
}

function time(value?: string | null): string {
    return formatDateTime(value, t("settings.auditNotAvailable"));
}

/**
 * run 头 → 审计：请求在面板挂载前也可能已经发出，所以来源是模块级 ref，而不是一次性 DOM 事件。
 * 只有对应会话、且列表已就绪时才消费；审计读面还没追上该 run 时保留请求，等下一次刷新。
 */
watch(
    () => [requestedAuditRun.value, state.value, entries.value] as const,
    async ([request]) => {
        if (!request) return;
        if (request.sessionId && request.sessionId !== props.sessionId) return;
        if (state.value !== "ready") return;
        const entry = entries.value.find(
            (candidate) => candidate.type === "chat_run" && candidate.runId === request.runId,
        );
        if (!entry) {
            // First page is the only read surface here; an older run that is not in it
            // must not leave a stale request that later auto-expands a different panel.
            clearRequestedAuditRun(request.runId);
            return;
        }
        clearRequestedAuditRun(request.runId);
        await nextTick();
        Array.from(document.querySelectorAll<HTMLElement>("[data-audit-run-id]"))
            .find((element) => element.dataset.auditRunId === request.runId)
            ?.scrollIntoView?.({ block: "center" });
        if (!(traceOpen.value && selectedEntryId.value === entry.id)) {
            await toggleTrace(entry);
        }
    },
    { immediate: true },
);
</script>

<template>
    <section
        data-testid="session-audit-panel"
        class="flex min-h-0 flex-1 flex-col overflow-y-auto p-4"
        :data-audit-state="state"
    >
        <header class="mb-3 space-y-1">
            <h2 class="text-base font-medium">{{ t("auditPanels.sessionTitle") }}</h2>
            <p class="text-xs leading-5 text-muted-foreground">
                {{ t("auditPanels.sessionSubtitle") }}
            </p>
            <p class="text-xs text-muted-foreground">{{ t("auditPanels.scopeSession") }}</p>
        </header>

        <p
            v-if="!sessionId"
            data-testid="session-audit-no-session"
            class="rounded-md border border-dashed px-3 py-2 text-sm text-muted-foreground"
        >
            {{ t("auditPanels.noSession") }}
        </p>
        <p
            v-else-if="state === 'loading'"
            data-testid="session-audit-loading"
            class="text-sm text-muted-foreground"
        >
            {{ t("common.loading") }}
        </p>
        <div
            v-else-if="state === 'denied'"
            data-testid="session-audit-denied"
            role="alert"
            class="rounded-md border border-destructive/30 px-3 py-2 text-sm"
        >
            <p class="font-medium">{{ t("auditPanels.deniedTitle") }}</p>
            <p class="mt-1 text-xs text-muted-foreground">{{ t("auditPanels.deniedBody") }}</p>
        </div>
        <div
            v-else-if="state === 'failed'"
            data-testid="session-audit-failed"
            role="alert"
            class="rounded-md border border-destructive/30 px-3 py-2 text-sm"
        >
            <p class="font-medium">{{ t("auditPanels.failedTitle") }}</p>
            <p class="mt-1 text-xs text-muted-foreground">{{ t("auditPanels.failedBody") }}</p>
            <button
                type="button"
                data-testid="session-audit-retry"
                class="mt-2 rounded border px-2 py-1 text-xs hover:bg-accent"
                @click="retry"
            >
                {{ t("auditPanels.retry") }}
            </button>
        </div>
        <div
            v-else-if="state === 'empty'"
            data-testid="session-audit-empty"
            class="rounded-md border border-dashed px-3 py-4 text-sm text-muted-foreground"
        >
            {{ t("auditPanels.emptySession") }}
        </div>
        <template v-else>
            <div
                data-testid="session-audit-counts"
                class="mb-3 flex flex-wrap gap-2 text-xs text-muted-foreground"
            >
                <span
                    v-for="type in SESSION_AUDIT_TYPES"
                    :key="type"
                    class="rounded-full border px-2 py-0.5"
                >
                    {{ t(auditTypeLabelKey(type)) }} · {{ counts[type] }}
                </span>
            </div>
            <ul class="divide-y divide-border rounded-md border">
                <li
                    v-for="entry in entries"
                    :key="`${entry.type}-${entry.id}`"
                    :data-audit-run-id="entry.runId ?? undefined"
                >
                    <div class="px-3 py-2 hover:bg-muted/50">
                        <button
                            type="button"
                            class="flex w-full items-start gap-3 text-left"
                            :aria-expanded="traceOpen && selectedEntryId === entry.id"
                            :data-testid="`session-audit-entry-${entry.type}-${entry.id}`"
                            @click="activateEntry(entry)"
                        >
                            <ChevronDown
                                v-if="traceOpen && selectedEntryId === entry.id"
                                class="mt-0.5 size-3.5 shrink-0 text-muted-foreground"
                                aria-hidden="true"
                            />
                            <ChevronRight
                                v-else
                                class="mt-0.5 size-3.5 shrink-0 text-muted-foreground"
                                aria-hidden="true"
                            />
                            <span class="min-w-0 flex-1">
                                <span class="flex min-w-0 items-baseline gap-2">
                                    <span
                                        v-if="entry.runId"
                                        class="shrink-0 font-mono text-xs text-muted-foreground"
                                        data-testid="session-audit-run-code"
                                    >
                                        {{ runLabel(entry.runId) }}
                                    </span>
                                    <span class="truncate text-sm font-medium">
                                        {{ auditEntryTitle(entry, actionLabel(entry)) }}
                                    </span>
                                </span>
                                <span
                                    class="mt-0.5 flex flex-wrap gap-x-3 gap-y-1 text-xs text-muted-foreground"
                                >
                                    <span data-testid="session-audit-actor">
                                        {{ t("common.entityPeek.participantsLabel") }}:
                                        {{ actorOf(entry) }}
                                    </span>
                                    <span data-testid="session-audit-to">
                                        {{ toLabelOf(entry) }}
                                    </span>
                                    <span
                                        v-if="contextOf(entry)?.cc.length"
                                        data-testid="session-audit-cc"
                                    >
                                        {{ ccLabelOf(entry) }}
                                    </span>
                                    <span>{{ actionLabel(entry) }}</span>
                                    <span
                                        :class="
                                            isAuditFailure(entry) ? 'text-destructive' : undefined
                                        "
                                        data-testid="session-audit-status"
                                    >
                                        {{ statusLabel(entry) }}
                                    </span>
                                    <span>{{ time(entry.createdAt) }}</span>
                                </span>
                            </span>
                        </button>
                        <div
                            v-if="isAuditFailure(entry)"
                            class="ml-6 mt-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-destructive"
                            data-testid="session-audit-failure"
                        >
                            <span>
                                {{ t("errors.errorCodeLabel") }}:
                                {{ entry.errorCode ?? t("settings.auditNotAvailable") }}
                            </span>
                            <span class="text-muted-foreground">
                                {{ entry.summary ?? t("settings.auditNotAvailable") }}
                            </span>
                            <button
                                type="button"
                                class="rounded border px-2 py-0.5 text-xs text-foreground hover:bg-accent"
                                data-testid="session-audit-trace-retry"
                                @click="retryTrace(entry)"
                            >
                                {{ t("auditPanels.retry") }}
                            </button>
                        </div>
                        <div
                            v-if="entry.runId || isAuditFailure(entry)"
                            class="ml-6 mt-1 flex flex-wrap items-center gap-2 text-xs"
                        >
                            <button
                                type="button"
                                class="rounded border px-2 py-0.5 hover:bg-accent"
                                data-testid="session-audit-toggle-trace"
                                @click="toggleTrace(entry)"
                            >
                                {{
                                    traceOpen && selectedEntryId === entry.id
                                        ? t("auditPanels.hideTrace")
                                        : t("auditPanels.openTrace")
                                }}
                            </button>
                            <button
                                v-if="entry.runId"
                                type="button"
                                class="rounded border px-2 py-0.5 hover:bg-accent"
                                data-testid="session-audit-jump-run"
                                @click="jumpToRun(entry.runId)"
                            >
                                {{ t("chat.backToChat") }}
                            </button>
                        </div>
                    </div>
                    <AuditTracePanel
                        v-if="traceOpen && selectedEntryId === entry.id"
                        class="border-t px-3 py-3"
                        :detail="
                            auditStore.selectedDetail?.entry.id === entry.id
                                ? auditStore.selectedDetail
                                : null
                        "
                        :loading="auditStore.detailLoading"
                    />
                </li>
            </ul>
            <div class="mt-4 border-t pt-4">
                <ToolChainPanel :entries="entries" :loading="auditStore.loading" />
            </div>
        </template>
    </section>
</template>
