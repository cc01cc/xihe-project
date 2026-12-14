<script setup lang="ts">
import { computed, nextTick, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { ChevronDown, ChevronUp } from "@lucide/vue";
import MotionStateIcon from "@/components/MotionStateIcon.vue";
import { api } from "../../../../composables/api";
import { validateField } from "../../../../lib/formValidation";
import { presentCauseError } from "../../../../lib/errorMessages";
import { logger } from "../../../../lib/logger";
import type { CheckpointPreview, CheckpointPreviewEntry } from "../../../../types";
import CheckpointDialogShell from "./CheckpointDialogShell.vue";

/**
 * Required dry-run preview of a workspace slice restore. Type changes are the only
 * explicit acknowledgement gate; the preview never fabricates a conflict or fingerprint state.
 */
const props = withDefaults(
    defineProps<{
        show: boolean;
        workspaceId: string;
        sliceRef: string;
        busy?: boolean;
        error?: string | null;
    }>(),
    {
        busy: false,
        error: null,
    },
);

const emit = defineEmits<{
    confirm: [acknowledgeTypeChanges: string[], acknowledgeNestedRepos: string[], force: boolean];
    close: [];
}>();

const t = useT();
const runtimeT = useRuntimeT();

const loading = ref(false),
    loadError = ref<string | null>(null),
    preview = ref<CheckpointPreview | null>(null);
const typeConflictAck = ref(false),
    forceNestedAck = ref(false),
    nestedDriftAck = ref(false),
    expanded = ref(false),
    cancelButton = ref<HTMLButtonElement | null>(null);
const retryButton = ref<HTMLButtonElement | null>(null);
let loadGeneration = 0;

const counts = computed(() => preview.value?.counts ?? null);
const opaqueNestedRepos = computed(() => preview.value?.opaqueNestedRepos ?? []);
const entries = computed(() => preview.value?.entries ?? []);
const visibleEntries = computed(() =>
    expanded.value ? entries.value : entries.value.slice(0, 20),
);
const hiddenEntryCount = computed(() => Math.max(0, entries.value.length - 20));
const typeConflictPaths = computed(() =>
    entries.value.filter((entry) => entry.state === "type_conflict").map((entry) => entry.path),
);
const typeConflictRequired = computed(() => (counts.value?.typeConflict ?? 0) > 0);
const typeConflictIncomplete = computed(
    () =>
        typeConflictRequired.value &&
        typeConflictPaths.value.length < (counts.value?.typeConflict ?? 0),
);

const nestedRepos = computed(() => preview.value?.nestedRepoAffected ?? []);
const dirtyNestedRepos = computed(() => nestedRepos.value.filter((repo) => repo.dirty));
const driftedNestedRepos = computed(() => nestedRepos.value.filter((repo) => repo.headMoved));

const canSubmit = computed(
    () =>
        Boolean(preview.value) &&
        !loading.value &&
        !loadError.value &&
        !typeConflictIncomplete.value &&
        (!typeConflictRequired.value || typeConflictAck.value) &&
        (dirtyNestedRepos.value.length === 0 || forceNestedAck.value) &&
        (driftedNestedRepos.value.length === 0 || nestedDriftAck.value) &&
        !typeConflictAckValidation.value.submitDisabled &&
        !forceNestedAckValidation.value.submitDisabled &&
        !nestedDriftAckValidation.value.submitDisabled &&
        !props.busy,
);

/**
 * 三个确认勾选都是**条件必填**：只有预览真的命中对应冲突 / 脏仓 / 漂移时才要求勾上。
 * `boolean.required` 的判据是「值必须是字符串 true/false」⇒ 未勾选（布尔 false 归一成空串）
 * 判非法；未命中时按「不适用 ⇒ 通过」喂 "true"，不把可选路径判成必填。
 */
const tried = ref(false);
const typeConflictAckValidation = computed(() =>
    validateField("boolean.required", typeConflictRequired.value ? typeConflictAck.value : "true", {
        touched: tried.value,
    }),
);
const forceNestedAckValidation = computed(() =>
    validateField(
        "boolean.required",
        dirtyNestedRepos.value.length > 0 ? forceNestedAck.value : "true",
        { touched: tried.value },
    ),
);
const nestedDriftAckValidation = computed(() =>
    validateField(
        "boolean.required",
        driftedNestedRepos.value.length > 0 ? nestedDriftAck.value : "true",
        { touched: tried.value },
    ),
);

function entryActionLabel(entry: CheckpointPreviewEntry): string {
    if (entry.action === "restore") return t("chat.checkpointEntryRestore");
    return t("chat.checkpointEntryDelete");
}

function entryStateLabel(entry: CheckpointPreviewEntry): string {
    if (entry.state === "noop") return t("chat.checkpointEntryNoop");
    if (entry.state === "type_conflict") return t("chat.checkpointEntryTypeConflict");
    return "";
}

function focusCancel() {
    void nextTick(() => cancelButton.value?.focus());
}

async function loadPreview() {
    const workspaceId = props.workspaceId,
        sliceRef = props.sliceRef;
    if (!workspaceId || !sliceRef) return;
    const generation = ++loadGeneration;
    loading.value = true;
    loadError.value = null;
    preview.value = null;
    typeConflictAck.value = false;
    forceNestedAck.value = false;
    nestedDriftAck.value = false;
    expanded.value = false;
    try {
        const result = await api.previewWorkspaceCheckpointRevert(workspaceId, sliceRef);
        if (
            generation !== loadGeneration ||
            props.workspaceId !== workspaceId ||
            props.sliceRef !== sliceRef
        )
            return;
        preview.value = result;
    } catch (cause) {
        if (
            generation !== loadGeneration ||
            props.workspaceId !== workspaceId ||
            props.sliceRef !== sliceRef
        )
            return;
        loadError.value = presentCauseError(
            runtimeT,
            cause,
            t("chat.checkpointPreviewFailed"),
        ).copy;
        logger.warn("Failed to load workspace slice restore preview", cause);
    } finally {
        if (generation === loadGeneration) {
            loading.value = false;
            // The preview replaces the loading state: (re)anchor the conservative default.
            if (loadError.value) {
                void nextTick(() => retryButton.value?.focus());
            } else {
                focusCancel();
            }
        }
    }
}

watch(
    () => [props.show, props.workspaceId, props.sliceRef] as const,
    ([show]) => {
        if (show) {
            void loadPreview();
        } else {
            loadGeneration += 1;
        }
    },
    { immediate: true },
);

function handleShowChange(value: boolean) {
    if (!value) handleClose();
}

function handleClose() {
    if (props.busy) return;
    emit("close");
}

function submit() {
    tried.value = true;
    if (!preview.value || !canSubmit.value) return;
    // The acknowledgement list always covers every head-drifted repo the preview reported
    // (ruling (a)); force is sent only when the user confirmed overwriting dirty repos.
    emit(
        "confirm",
        typeConflictRequired.value ? typeConflictPaths.value : [],
        driftedNestedRepos.value.map((repo) => repo.repoPath),
        dirtyNestedRepos.value.length > 0 && forceNestedAck.value,
    );
}
</script>

<template>
    <CheckpointDialogShell
        :show="show"
        :title="t('chat.checkpointPreviewTitle')"
        :description="t('chat.checkpointPreviewDescription')"
        @update:show="handleShowChange"
        @initial-focus="focusCancel"
    >
        <div class="space-y-4">
            <p
                v-if="loading"
                data-testid="revert-preview-loading"
                class="flex items-center gap-2 text-sm text-muted-foreground"
            >
                <MotionStateIcon state="running" size="size-4" />
                {{ t("chat.checkpointPreviewLoading") }}
            </p>

            <div v-else-if="loadError" data-testid="revert-preview-error" class="space-y-3">
                <p class="text-sm text-destructive" role="alert">{{ loadError }}</p>
                <button
                    type="button"
                    ref="retryButton"
                    data-testid="revert-preview-retry"
                    class="inline-flex min-h-8 items-center rounded-lg border px-3 py-1.5 text-sm font-medium transition hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    @click="loadPreview"
                >
                    {{ t("chat.checkpointPreviewRetry") }}
                </button>
            </div>

            <template v-else-if="preview">
                <div
                    v-if="counts"
                    data-testid="revert-preview-counts"
                    class="grid grid-cols-3 gap-2"
                >
                    <div class="rounded-lg border bg-muted/20 p-2 text-center">
                        <div class="text-xs text-muted-foreground">
                            {{ t("chat.checkpointPreviewRestore") }}
                        </div>
                        <div
                            data-testid="revert-preview-restore-count"
                            class="text-lg font-semibold"
                        >
                            {{ counts.restore }}
                        </div>
                    </div>
                    <div class="rounded-lg border bg-muted/20 p-2 text-center">
                        <div class="text-xs text-muted-foreground">
                            {{ t("chat.checkpointPreviewDelete") }}
                        </div>
                        <div
                            data-testid="revert-preview-delete-count"
                            class="text-lg font-semibold"
                        >
                            {{ counts.delete }}
                        </div>
                    </div>
                    <div class="rounded-lg border bg-muted/20 p-2 text-center">
                        <div class="text-xs text-muted-foreground">
                            {{ t("chat.checkpointPreviewTypeConflict") }}
                        </div>
                        <div
                            data-testid="revert-preview-type-conflict-count"
                            class="text-lg font-semibold"
                        >
                            {{ counts.typeConflict }}
                        </div>
                    </div>
                </div>

                <p
                    data-testid="revert-preview-concurrent-write-risk"
                    class="rounded-lg border border-amber-500/40 bg-amber-500/10 p-2 text-xs text-amber-900 dark:text-amber-100"
                >
                    {{ t("chat.checkpointPreviewConcurrentWriteRisk") }}
                </p>

                <div
                    v-if="opaqueNestedRepos.length > 0"
                    data-testid="revert-preview-opaque-nested-repos"
                    class="space-y-1 rounded-lg border border-amber-500/40 bg-amber-500/10 p-2"
                >
                    <p class="text-xs font-medium">
                        {{ t("chat.checkpointPreviewOpaqueNestedRepos") }}
                    </p>
                    <ul class="space-y-1 text-xs text-muted-foreground">
                        <li
                            v-for="repo in opaqueNestedRepos"
                            :key="repo"
                            class="break-all font-mono"
                        >
                            {{ repo }}
                        </li>
                    </ul>
                </div>

                <div data-testid="revert-preview-paths">
                    <p class="mb-1 text-xs font-medium tracking-wide text-muted-foreground">
                        {{ t("chat.checkpointPreviewPathsTitle") }}
                    </p>
                    <ul
                        v-if="visibleEntries.length > 0"
                        class="max-h-48 space-y-1 overflow-y-auto rounded-lg border bg-muted/10 p-2 text-xs"
                    >
                        <li
                            v-for="entry in visibleEntries"
                            :key="`${entry.action}:${entry.path}`"
                            class="flex flex-wrap items-baseline gap-1.5"
                        >
                            <span
                                class="rounded border px-1 py-0.5 text-xs text-muted-foreground"
                                >{{ entryActionLabel(entry) }}</span
                            >
                            <span class="break-all font-mono">{{ entry.path }}</span>
                            <span
                                v-if="entry.state !== 'execute'"
                                data-testid="revert-preview-entry-state"
                                class="rounded border border-amber-500/40 bg-amber-500/10 px-1 py-0.5 text-xs"
                            >
                                {{ entryStateLabel(entry)
                                }}<template v-if="entry.reason">: {{ entry.reason }}</template>
                            </span>
                        </li>
                    </ul>
                    <p
                        v-else
                        data-testid="revert-preview-no-entries"
                        class="text-sm text-muted-foreground"
                    >
                        {{ t("chat.checkpointPreviewNoEntries") }}
                    </p>
                    <button
                        v-if="hiddenEntryCount > 0"
                        type="button"
                        data-testid="revert-preview-expand"
                        class="mt-1 inline-flex items-center gap-1 text-xs text-muted-foreground underline underline-offset-2 hover:text-foreground"
                        @click="expanded = !expanded"
                    >
                        <component
                            :is="expanded ? ChevronUp : ChevronDown"
                            class="size-3.5"
                            aria-hidden="true"
                        />
                        {{
                            expanded
                                ? t("chat.checkpointPreviewCollapse")
                                : t("chat.checkpointPreviewExpand")
                        }}
                    </button>
                    <p
                        v-if="preview.truncated"
                        data-testid="revert-preview-truncated"
                        class="mt-1 text-xs text-muted-foreground"
                    >
                        {{ t("chat.checkpointPreviewTruncated") }}
                    </p>
                </div>

                <div class="space-y-2">
                    <label v-if="typeConflictRequired" class="flex items-start gap-2 text-sm">
                        <input
                            v-model="typeConflictAck"
                            data-form-field="boolean.required"
                            data-testid="revert-preview-type-conflict-ack"
                            type="checkbox"
                            class="mt-0.5 size-4 rounded border"
                        />
                        <span>{{ t("chat.checkpointTypeConflictAck") }}</span>
                    </label>
                    <p
                        v-if="typeConflictAckValidation.showError"
                        class="text-xs text-destructive"
                        data-testid="revert-preview-type-conflict-ack-error"
                    >
                        {{ t(typeConflictAckValidation.primaryIssue!.messageKey) }}
                    </p>
                    <p
                        v-if="typeConflictIncomplete"
                        data-testid="revert-preview-type-conflict-incomplete"
                        class="text-xs text-destructive"
                        role="alert"
                    >
                        {{ t("chat.checkpointPreviewTypeConflictIncomplete") }}
                    </p>
                    <div
                        v-if="nestedRepos.length > 0"
                        data-testid="revert-preview-nested-repos"
                        class="space-y-2 rounded-lg border border-amber-500/40 bg-amber-500/5 p-2"
                    >
                        <p class="text-sm font-medium">
                            {{ t("chat.checkpointNestedRepoImpactTitle") }}
                        </p>
                        <ul class="space-y-1 text-xs">
                            <li
                                v-for="repo in nestedRepos"
                                :key="repo.repoPath"
                                data-testid="revert-preview-nested-repo-row"
                                class="flex flex-wrap items-center gap-1.5"
                            >
                                <span class="truncate font-mono">{{ repo.repoPath }}</span>
                                <span
                                    v-if="repo.dirty"
                                    class="rounded bg-background px-1 py-px text-destructive"
                                >
                                    {{ t("chat.checkpointNestedRepoDirty") }}
                                </span>
                                <span
                                    v-if="repo.headMoved"
                                    class="rounded bg-amber-500/15 px-1 py-px text-foreground"
                                >
                                    {{ t("chat.checkpointNestedRepoHeadMoved") }}
                                </span>
                            </li>
                        </ul>
                        <label
                            v-if="dirtyNestedRepos.length > 0"
                            class="flex items-start gap-2 text-sm"
                        >
                            <input
                                v-model="forceNestedAck"
                                data-form-field="boolean.required"
                                data-testid="revert-preview-nested-force-ack"
                                type="checkbox"
                                class="mt-0.5 size-4 rounded border"
                            />
                            <span>{{ t("chat.checkpointNestedRepoForceAck") }}</span>
                        </label>
                        <p
                            v-if="forceNestedAckValidation.showError"
                            class="text-xs text-destructive"
                            data-testid="revert-preview-nested-force-ack-error"
                        >
                            {{ t(forceNestedAckValidation.primaryIssue!.messageKey) }}
                        </p>
                        <label
                            v-if="driftedNestedRepos.length > 0"
                            class="flex items-start gap-2 text-sm"
                        >
                            <input
                                v-model="nestedDriftAck"
                                data-form-field="boolean.required"
                                data-testid="revert-preview-nested-drift-ack"
                                type="checkbox"
                                class="mt-0.5 size-4 rounded border"
                            />
                            <span>{{ t("chat.checkpointNestedRepoDriftAck") }}</span>
                        </label>
                        <p
                            v-if="nestedDriftAckValidation.showError"
                            class="text-xs text-destructive"
                            data-testid="revert-preview-nested-drift-ack-error"
                        >
                            {{ t(nestedDriftAckValidation.primaryIssue!.messageKey) }}
                        </p>
                    </div>
                </div>

                <p
                    v-if="error"
                    data-testid="revert-preview-submit-error"
                    class="text-sm text-destructive"
                    role="alert"
                >
                    {{ error }}
                </p>

                <!--
                    保留 `min-h-9`：本组是弹窗底部动作键，按内容几何而非栏高定位 ——
                    `py-2` 上下 = 16px，`text-sm` 行盒 20px ⇒ 内盒 36px（1px 描边另计）。
                    `h-9` = 36 与该内盒同档，也与 shadcn `button` 的 `lg` 一致。
                    改 `min-h-8` 不会让按钮变矮（内盒仍 36），只会把 36 的下限错标成 32。
                -->
                <div class="flex flex-wrap justify-end gap-2 border-t pt-3">
                    <button
                        ref="cancelButton"
                        type="button"
                        data-testid="revert-preview-cancel"
                        class="inline-flex min-h-9 items-center justify-center rounded-lg border px-3 py-2 text-sm font-medium transition hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-50"
                        :disabled="busy"
                        @click="handleClose"
                    >
                        {{ t("common.cancel") }}
                    </button>
                    <button
                        type="button"
                        data-testid="revert-preview-confirm"
                        class="inline-flex min-h-9 items-center justify-center rounded-lg border border-destructive/40 bg-background px-3 py-2 text-sm font-medium text-destructive transition hover:bg-destructive/10 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
                        :disabled="!canSubmit"
                        @click="submit"
                    >
                        <MotionStateIcon v-if="busy" state="running" size="size-4" class="mr-1.5" />
                        {{ t("chat.checkpointPreviewConfirm") }}
                    </button>
                </div>
            </template>
        </div>
    </CheckpointDialogShell>
</template>
