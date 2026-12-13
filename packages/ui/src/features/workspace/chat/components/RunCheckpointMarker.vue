<script setup lang="ts">
import { computed, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { ArchiveRestore, CircleAlert, Clock, RotateCcw } from "@lucide/vue";
import { useAuthStore } from "../../../../stores/auth";
import { formatDateTime, isValidDate } from "../../../../lib/dateFormat";
import { useCheckpointStore } from "../../../../stores/checkpoint";
import { checkpointReasonKey, checkpointReasonTitle } from "../../checkpoint-reason";
import type { WorkspaceCheckpointRevertCounts } from "../../../../types";

/**
 * Workspace slice marker rendered beside a message. The marker is a compact
 * conversation entry; the full history lives in the workspace changes panel.
 */
const props = defineProps<{
    runId: string;
    sessionId?: string;
    /** Terminal status of the owning run; used only to keep successful turns uncluttered. */
    runStatus?: string | null;
}>();

const emit = defineEmits<{
    revert: [sliceRef: string];
}>();

const t = useT();
const runtimeT = useRuntimeT();
const authStore = useAuthStore(),
    checkpointStore = useCheckpointStore();

const record = computed(() => {
    const workspaceId = authStore.currentWorkspaceId;
    const current = workspaceId ? checkpointStore.getForRun(workspaceId, props.runId) : undefined;
    return current ?? checkpointStore.getEvent(props.runId);
});
const waitingForDurableRecord = computed(
    () => !record.value?.sliceRef && checkpointStore.getEvent(props.runId)?.state === "captured",
);

type MarkerKind = "captured" | "abnormal-captured" | "degraded" | "expired" | "none";

const kind = computed<MarkerKind>(() => {
    const current = record.value;
    if (!current) return "none";
    return current.state;
});

/**
 * A zero-difference capture still gets a sliceRef. Offering "restore available" for it is a
 * false affordance: the restore is a no-op, but the user believes a change can be undone.
 * Keep the snapshot visible as an audit fact, without the restore entry.
 */
const zeroChange = computed(() => {
    const current = record.value;
    if (!current) return false;
    if (current.revert && current.revert.state !== "none") return false;
    if (!("changedCount" in current)) return false;
    return (current.changedCount ?? 0) === 0;
});

/**
 * A successful turn with no usable snapshot is the normal case, not an incident. Keeping the
 * marker on screen for every such run turned the transcript into a wall of "snapshot invalid"
 * lines; failures and restores still surface because they carry user-relevant information.
 */
const hiddenOnSuccess = computed(
    () =>
        (props.runStatus === "succeeded" || props.runStatus === "completed") &&
        (kind.value === "none" || kind.value === "degraded" || kind.value === "expired"),
);

/** Short, human snapshot id; the raw store ref stays in the tooltip / technical fold. */
const sliceShortId = computed(() => {
    const ref = record.value?.sliceRef ?? "";
    const tail = ref.split("/").filter(Boolean).pop() ?? "";
    return tail.slice(0, 8);
});

/**
 * The visible line is now the same user phrase for every degraded capture, so the specific
 * reason moves into the tooltip: localized for known codes, the raw code only for unknown ones.
 */
const unrollableTitle = computed(() => {
    const reason = record.value?.unrollableReason;
    return (
        checkpointReasonTitle(reason) ??
        (reason ? runtimeT(checkpointReasonKey(reason)) : undefined)
    );
});

/** 缺值是**哨兵**（模板 `v-if="revertedAt"` 决定是否渲染这段），故返回 `""`。 */
const revertedAt = computed(() => {
    const at = record.value?.revert?.at;
    return isValidDate(at) ? formatDateTime(at) : "";
});

const revertSummary = computed(() => {
    const counts = record.value?.revert?.counts;
    if (!counts) return [] as string[];
    const labels: Array<{ key: keyof WorkspaceCheckpointRevertCounts; labelKey: string }> = [
        { key: "restored", labelKey: "chat.checkpointCountRestored" },
        { key: "deleted", labelKey: "chat.checkpointCountDeleted" },
        { key: "failed", labelKey: "chat.checkpointCountFailed" },
    ];
    const parts: string[] = [];
    for (const { key, labelKey } of labels) {
        const value = counts[key];
        if (value !== undefined) parts.push(`${runtimeT(labelKey)} ${value}`);
    }
    return parts;
});

const isPartialRevert = computed(() => {
    const revert = record.value?.revert;
    if (!revert) return false;
    return (
        revert.state === "partial" || revert.state === "failed" || (revert.counts?.failed ?? 0) > 0
    );
});

const changedFilesTitle = computed(() => {
    const files =
        record.value && "changedFiles" in record.value
            ? (record.value as { changedFiles: Array<{ status: string; path: string }> })
                  .changedFiles
            : [];
    return files.map((file) => `${file.status} ${file.path}`.trim()).join("\n");
});

function loadCheckpoint() {
    const workspaceId = authStore.currentWorkspaceId;
    if (workspaceId) void checkpointStore.fetchWorkspaceCheckpoints(workspaceId, { force: true });
}

watch(
    [
        () => props.runId,
        () => authStore.currentWorkspaceId,
        () => checkpointStore.getEvent(props.runId)?.state,
    ],
    loadCheckpoint,
    { immediate: true },
);
</script>

<template>
    <div
        v-if="record && !hiddenOnSuccess"
        data-testid="run-checkpoint-marker"
        :data-checkpoint-kind="kind"
        :data-checkpoint-level="
            kind === 'degraded' || kind === 'expired'
                ? 'secondary'
                : isPartialRevert
                  ? 'warning'
                  : undefined
        "
        class="mt-1.5 flex flex-wrap items-center gap-2 text-xs"
    >
        <template
            v-if="
                (kind === 'captured' || kind === 'abnormal-captured') &&
                record.sliceRef &&
                (!record.revert || record.revert.state === 'none')
            "
        >
            <span
                data-testid="run-checkpoint-summary"
                class="inline-flex items-center gap-1.5 rounded-md border bg-muted/40 px-2 py-1 text-muted-foreground"
                :title="changedFilesTitle || undefined"
            >
                <RotateCcw class="size-3.5 shrink-0" aria-hidden="true" />
                {{ t("chat.checkpointMarkerChangedPrefix") }} {{ record.changedCount }}
                {{ t("chat.checkpointMarkerChangedUnit") }}
            </span>
            <span
                data-testid="run-checkpoint-slice-ref"
                class="max-w-48 truncate text-xs text-muted-foreground"
                :title="record.sliceRef"
                >{{ t("chat.checkpointMarkerSnapshotId", { id: sliceShortId }) }}</span
            >
            <time
                v-if="record.capturedAt"
                data-testid="run-checkpoint-captured-at"
                class="text-xs text-muted-foreground"
                :datetime="record.capturedAt"
                >{{ formatDateTime(record.capturedAt) }}</time
            >
            <button
                v-if="!zeroChange"
                type="button"
                data-testid="run-checkpoint-revert-entry"
                class="inline-flex min-h-7 items-center rounded-md border px-2 py-1 font-medium transition hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-60"
                @click="emit('revert', record.sliceRef)"
            >
                {{ t("chat.checkpointMarkerRevertEntry") }}
            </button>
            <details
                v-if="'changedFiles' in record && record.changedFiles.length > 0"
                data-testid="run-checkpoint-details"
                class="basis-full rounded border bg-muted/10 px-2 py-1 text-xs"
            >
                <summary class="cursor-pointer text-muted-foreground">
                    {{ t("chat.checkpointPreviewPathsTitle") }}
                </summary>
                <ul class="mt-1 space-y-0.5">
                    <li
                        v-for="entry in record.changedFiles"
                        :key="`${entry.status}:${entry.path}`"
                        class="break-all font-mono"
                    >
                        {{ entry.status }} {{ entry.path }}
                    </li>
                </ul>
            </details>
        </template>

        <template
            v-else-if="
                (kind === 'captured' || kind === 'abnormal-captured') &&
                record.revert &&
                record.revert.state !== 'none'
            "
        >
            <span
                data-testid="run-checkpoint-reverted"
                class="inline-flex flex-wrap items-center gap-1.5 rounded-md border px-2 py-1"
                :class="
                    isPartialRevert
                        ? 'border-amber-500/40 bg-amber-500/10 text-foreground'
                        : 'bg-muted/40 text-muted-foreground'
                "
            >
                <ArchiveRestore class="size-3.5 shrink-0" aria-hidden="true" />
                {{ t("chat.checkpointMarkerReverted") }}
                <template v-if="revertedAt">· {{ revertedAt }}</template>
                <span
                    v-for="part in revertSummary"
                    :key="part"
                    data-testid="run-checkpoint-revert-summary"
                    class="text-muted-foreground"
                    >· {{ part }}</span
                >
            </span>
        </template>

        <template v-else-if="kind === 'degraded' || kind === 'expired'">
            <span
                data-testid="run-checkpoint-unavailable"
                :title="unrollableTitle"
                class="inline-flex items-center gap-1.5 rounded-md border border-border/60 bg-muted/20 px-2 py-1 text-muted-foreground"
            >
                <CircleAlert class="size-3.5 shrink-0 text-muted-foreground" aria-hidden="true" />
                {{ t("chat.checkpointMarkerUnrollable") }}
            </span>
        </template>

        <template v-else>
            <span
                data-testid="run-checkpoint-none"
                class="inline-flex items-center gap-1.5 rounded-md border bg-muted/20 px-2 py-1 text-muted-foreground"
            >
                <Clock class="size-3.5 shrink-0" aria-hidden="true" />
                {{
                    waitingForDurableRecord
                        ? t("chat.checkpointPreviewLoading")
                        : t("chat.checkpointMarkerNoSnapshot")
                }}
            </span>
        </template>
    </div>
</template>
