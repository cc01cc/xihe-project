<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ChevronDown, ChevronRight } from "@lucide/vue";
import { useAuditStore } from "../../stores/audit";
import { formatDateTime } from "../../lib/dateFormat";
import type { AuditEntry } from "@/types";
import AuditTracePanel from "./AuditTracePanel.vue";
import ToolChainPanel from "./ToolChainPanel.vue";
import { onSessionSignals } from "../../features/workspace/chat/sessionEvents";
import {
    SESSION_AUDIT_TYPES,
    auditEntryTitle,
    auditLoadState,
    auditTypeLabelKey,
    countByType,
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

function time(value?: string | null): string {
    return formatDateTime(value, t("settings.auditNotAvailable"));
}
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
                <li v-for="entry in entries" :key="`${entry.type}-${entry.id}`">
                    <button
                        type="button"
                        class="flex w-full items-start gap-3 px-3 py-2 text-left hover:bg-muted/50"
                        :aria-expanded="traceOpen && selectedEntryId === entry.id"
                        :data-testid="`session-audit-entry-${entry.type}-${entry.id}`"
                        @click="toggleTrace(entry)"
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
                            <span class="block truncate text-sm font-medium">
                                {{ auditEntryTitle(entry, t(auditTypeLabelKey(entry.type))) }}
                            </span>
                            <span
                                class="mt-0.5 flex flex-wrap gap-x-3 gap-y-1 text-xs text-muted-foreground"
                            >
                                <span>{{ t(auditTypeLabelKey(entry.type)) }}</span>
                                <span>{{ entry.status }}</span>
                                <span>{{ time(entry.createdAt) }}</span>
                            </span>
                        </span>
                    </button>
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
