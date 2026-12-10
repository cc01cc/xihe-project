<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ChevronDown, ChevronRight } from "@lucide/vue";
import { useAuditStore } from "../../stores/audit";
import { formatDateTime } from "../../lib/dateFormat";
import type { AuditEntry } from "@/types";
import AuditTracePanel from "./AuditTracePanel.vue";
import { useChatStore } from "../../features/workspace/chat/stores/chat";
import { useSessionParticipantsStore } from "../../features/workspace/stores/sessionParticipants";
import { runStateLabelKey } from "../../features/workspace/chat/runStateView";
import { runShortCode } from "../../features/workspace/chat/runView";
import { buildAuditRunContexts, type AuditRunContext } from "./auditRunContext";
import {
    auditEntryTitle,
    auditLoadState,
    auditTypeLabelKey,
    isAuditFailure,
    type AuditLoadState,
} from "./auditPresentation";

/**
 * task-2183 · Workspace task-page audit block.
 *
 * <p>The block is collapsed by default and only reads after the first expand. Its
 * default scope is exactly the current `workspaceId`; it does not add a type filter,
 * so the existing audit store remains the only read path.</p>
 */
const props = defineProps<{ workspaceId: string }>();

const { t } = useI18n();
const auditStore = useAuditStore();
const chatStore = useChatStore();
const participantsStore = useSessionParticipantsStore();
const details = ref<HTMLDetailsElement | null>(null);
const rows = ref<AuditEntry[]>([]);
const failure = ref<unknown>(null);
const loading = ref(false);
const loaded = ref(false);
const selectedEntryId = ref<string | null>(null);
const traceOpen = ref(false);

const state = computed<AuditLoadState>(() =>
    auditLoadState({
        loading: loading.value,
        error: failure.value,
        entryCount: rows.value.length,
    }),
);

const runContexts = computed(() => {
    const contexts = new Map<string, AuditRunContext>();
    for (const entry of rows.value) {
        if (!entry.runId || !entry.sessionId) continue;
        for (const [runId, context] of buildAuditRunContexts(
            chatStore.getMessages(entry.sessionId),
            participantsStore.participants ?? [],
        )) {
            if (runId === entry.runId) contexts.set(runId, context);
        }
    }
    return contexts;
});

function contextOf(entry: AuditEntry): AuditRunContext | undefined {
    return entry.runId ? runContexts.value.get(entry.runId) : undefined;
}

function runLabel(runId?: string | null): string {
    const code = runShortCode(runId);
    return code ? `run-${code}` : "";
}

function actionLabel(entry: AuditEntry): string {
    return t(auditTypeLabelKey(entry.type));
}

function statusLabel(entry: AuditEntry): string {
    if (entry.type === "chat_run") {
        const key = runStateLabelKey(entry.status);
        if (key) return t(key);
    }
    return entry.status;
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

function jumpToRun(runId?: string | null): void {
    if (!runId) return;
    Array.from(document.querySelectorAll<HTMLElement>("[data-run-block], [data-run-id]"))
        .find((element) => element.dataset.runBlock === runId || element.dataset.runId === runId)
        ?.scrollIntoView?.({ block: "center" });
}

function activateEntry(entry: AuditEntry): void {
    jumpToRun(entry.runId);
    void toggleTrace(entry);
}

async function load(): Promise<void> {
    if (!props.workspaceId || loading.value) return;
    loading.value = true;
    failure.value = null;
    selectedEntryId.value = null;
    traceOpen.value = false;
    auditStore.clearDetail();
    try {
        await auditStore.load({
            workspaceId: props.workspaceId,
            page: 0,
            size: 20,
        });
        failure.value = auditStore.error;
        rows.value = failure.value ? [] : [...auditStore.entries];
    } catch (cause) {
        failure.value = cause;
        rows.value = [];
    } finally {
        loading.value = false;
        loaded.value = true;
    }
}

function handleToggle(event: Event): void {
    const element = event.currentTarget as HTMLDetailsElement;
    if (element.open && !loaded.value) void load();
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

watch(
    () => props.workspaceId,
    () => {
        if (details.value) details.value.open = false;
        rows.value = [];
        failure.value = null;
        loading.value = false;
        loaded.value = false;
        selectedEntryId.value = null;
        traceOpen.value = false;
        auditStore.clearDetail();
    },
);
</script>

<template>
    <details
        ref="details"
        data-testid="workspace-audit-panel"
        class="rounded-lg border bg-background"
        @toggle="handleToggle"
    >
        <summary
            class="flex cursor-pointer list-none items-center justify-between gap-3 px-4 py-3 text-sm"
        >
            <span class="font-medium">{{ t("auditPanels.mcpTitle") }}</span>
            <span class="text-xs text-muted-foreground">
                <template v-if="loaded && !loading">
                    {{ t("auditPanels.count", { count: auditStore.totalElements }) }}
                </template>
            </span>
        </summary>

        <div class="space-y-3 border-t px-4 py-3">
            <p
                v-if="state === 'loading'"
                data-testid="workspace-audit-loading"
                class="text-sm text-muted-foreground"
            >
                {{ t("common.loading") }}
            </p>
            <div
                v-else-if="state === 'denied'"
                data-testid="workspace-audit-denied"
                role="alert"
                class="rounded-md border border-destructive/30 px-3 py-2 text-sm"
            >
                <p class="font-medium">{{ t("auditPanels.deniedTitle") }}</p>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ t("auditPanels.deniedBody") }}
                </p>
            </div>
            <div
                v-else-if="state === 'failed'"
                data-testid="workspace-audit-failed"
                role="alert"
                class="rounded-md border border-destructive/30 px-3 py-2 text-sm"
            >
                <p class="font-medium">{{ t("auditPanels.failedTitle") }}</p>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ t("auditPanels.failedBody") }}
                </p>
                <button
                    type="button"
                    data-testid="workspace-audit-retry"
                    class="mt-2 rounded border px-2 py-1 text-xs hover:bg-accent"
                    @click="load"
                >
                    {{ t("auditPanels.retry") }}
                </button>
            </div>
            <p
                v-else-if="state === 'empty'"
                data-testid="workspace-audit-empty"
                class="text-sm text-muted-foreground"
            >
                {{ t("auditPanels.empty") }}
            </p>
            <ul v-else class="divide-y divide-border rounded-md border">
                <li
                    v-for="entry in rows"
                    :key="`${entry.type}-${entry.id}`"
                    :data-audit-run-id="entry.runId ?? undefined"
                >
                    <div class="px-3 py-2 hover:bg-muted/50">
                        <button
                            type="button"
                            class="flex w-full items-start gap-3 text-left"
                            :aria-expanded="traceOpen && selectedEntryId === entry.id"
                            :data-testid="`workspace-audit-entry-${entry.type}-${entry.id}`"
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
                                        data-testid="workspace-audit-run-code"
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
                                    <span data-testid="workspace-audit-actor">
                                        {{ t("common.entityPeek.participantsLabel") }}:
                                        {{ actorOf(entry) }}
                                    </span>
                                    <span data-testid="workspace-audit-to">
                                        {{ toLabelOf(entry) }}
                                    </span>
                                    <span
                                        v-if="contextOf(entry)?.cc.length"
                                        data-testid="workspace-audit-cc"
                                    >
                                        {{ ccLabelOf(entry) }}
                                    </span>
                                    <span>{{ actionLabel(entry) }}</span>
                                    <span
                                        :class="
                                            isAuditFailure(entry) ? 'text-destructive' : undefined
                                        "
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
                            data-testid="workspace-audit-failure"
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
                                data-testid="workspace-audit-trace-retry"
                                @click="toggleTrace(entry)"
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
                                data-testid="workspace-audit-toggle-trace"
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
                                data-testid="workspace-audit-jump-run"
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
        </div>
    </details>
</template>
