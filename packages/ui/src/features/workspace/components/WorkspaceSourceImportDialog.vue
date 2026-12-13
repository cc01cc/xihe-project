<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useT } from "@/i18n/useT";
import Dialog from "../../../components/ui/dialog/Dialog.vue";
import DialogContent from "../../../components/ui/dialog/DialogContent.vue";
import DialogTitle from "../../../components/ui/dialog/DialogTitle.vue";
import { api } from "../../../composables/api";
import { validateField, type FormFieldRuleId } from "../../../lib/formValidation";
import { logger } from "../../../lib/logger";

const props = defineProps<{ open: boolean; workspaceId: string }>();
const emit = defineEmits<{ close: []; completed: [] }>();

const t = useT();

const path = ref(""),
    entries = ref<Array<{ name: string; kind: string; readable: boolean; size: number }>>([]);
const error = ref<string | null>(null),
    loading = ref(false),
    importing = ref(false);
const excludeRules = ref("node_modules\ntarget\n.venv\n.tmp"),
    importId = ref<string | null>(null);
/** 源路径必填（`workspaceForm.rootPath`）；排除规则是多行文本（`textarea.optional.2000`）。 */
const tried = ref(false);
const fieldCheck = (ruleId: FormFieldRuleId, read: () => string) =>
    computed(() => validateField(ruleId, read(), { touched: tried.value }));
const pathValidation = fieldCheck("workspaceForm.rootPath", () => path.value);
const excludeRulesValidation = fieldCheck("textarea.optional.2000", () => excludeRules.value);
const status = ref<string | null>(null),
    errorCode = ref<string | null>(null),
    recovered = ref(false);
let pollTimer: ReturnType<typeof setTimeout> | undefined;

const TERMINAL = new Set(["completed", "cancelled", "failed"]),
    ACTIVE = new Set(["queued", "running"]);

/** Import status is durable, so it is always shown through i18n labels. */
const statusLabel = computed(() => {
    switch (status.value) {
        case "queued":
            return t("workspace.importQueued");
        case "running":
            return t("workspace.importRunning");
        case "completed":
            return t("workspace.importCompleted");
        case "cancelled":
            return t("workspace.importCancelled");
        case "failed":
            return t("workspace.importFailed");
        default:
            return status.value ?? "";
    }
});

function stopPolling() {
    if (pollTimer) {
        clearTimeout(pollTimer);
        pollTimer = undefined;
    }
}

async function browse(nextPath = path.value) {
    if (pathValidation.value.submitDisabled) return;
    if (!nextPath.trim()) return;
    loading.value = true;
    error.value = null;
    try {
        const result = await api.listImportSources(nextPath.trim());
        path.value = result.path;
        entries.value = result.entries;
    } catch (cause) {
        logger.warn("Failed to read import source directory", cause);
        error.value = cause instanceof Error ? cause.message : t("workspace.importSourceFailed");
    } finally {
        loading.value = false;
    }
}

function openEntry(entry: { name: string; kind: string }) {
    if (entry.kind === "directory")
        void browse(`${path.value.replace(/[\\/]$/, "")}/${entry.name}`);
}

async function startImport() {
    tried.value = true;
    if (importing.value) return;
    if (pathValidation.value.submitDisabled || excludeRulesValidation.value.submitDisabled) return;
    importing.value = true;
    error.value = null;
    errorCode.value = null;
    recovered.value = false;
    status.value = "queued";
    try {
        const result = await api.startWorkspaceImport(props.workspaceId, {
            sourcePath: path.value,
            excludeRules: excludeRules.value
                .split(/\r?\n/)
                .map((rule) => rule.trim())
                .filter(Boolean),
            idempotencyKey: crypto.randomUUID(),
        });
        importId.value = String(result.importId);
        await poll();
    } catch (cause) {
        logger.warn("Failed to start the workspace import", cause);
        error.value = cause instanceof Error ? cause.message : t("workspace.importStartFailed");
        importing.value = false;
    }
}

async function poll() {
    if (!importId.value) return;
    try {
        const result = await api.getWorkspaceImport(importId.value);
        applyStatus(result);
    } catch (cause) {
        logger.warn("Failed to poll the workspace import", cause);
        error.value = cause instanceof Error ? cause.message : t("workspace.importStartFailed");
        importing.value = false;
        return;
    }
    if (TERMINAL.has(status.value ?? "")) {
        importing.value = false;
        if (status.value === "completed") emit("completed");
        return;
    }
    pollTimer = setTimeout(() => void poll(), 1000);
}

function applyStatus(result: Record<string, unknown>) {
    status.value = String(result.status ?? "unknown");
    errorCode.value = result.errorCode ? String(result.errorCode) : null;
}

/** Recover an in-flight import after a reload/disconnect using durable records. */
async function recover() {
    try {
        const records = await api.listWorkspaceImports(props.workspaceId);
        const active = records
            .filter((record) => ACTIVE.has(String(record.status)))
            .sort((a, b) => String(b.createdAt ?? "").localeCompare(String(a.createdAt ?? "")))[0];
        if (!active) return;
        importId.value = String(active.importId);
        applyStatus(active);
        importing.value = true;
        recovered.value = true;
        pollTimer = setTimeout(() => void poll(), 1000);
    } catch (cause) {
        // Recovery is best-effort; a missing list endpoint must not block a fresh import.
        logger.warn("Failed to recover in-flight workspace imports", cause);
    }
}

async function cancelImport() {
    if (!importId.value || !importing.value) return;
    try {
        const result = await api.cancelWorkspaceImport(importId.value);
        stopPolling();
        applyStatus(result);
        importing.value = false;
    } catch (cause) {
        logger.warn("Failed to cancel the workspace import", cause);
        error.value = cause instanceof Error ? cause.message : t("workspace.importCancelFailed");
    }
}

function close() {
    emit("close");
}

watch(
    () => props.open,
    (open) => {
        if (!open) {
            stopPolling();
            return;
        }
        error.value = null;
        status.value = null;
        errorCode.value = null;
        importId.value = null;
        importing.value = false;
        recovered.value = false;
        void recover();
    },
    { immediate: true },
);

onBeforeUnmount(stopPolling);
</script>

<template>
    <Dialog :open="open" @update:open="(value) => !value && close()">
        <DialogContent
            width="form"
            :show-close-button="false"
            class="max-h-[calc(100vh-2rem)] overflow-y-auto rounded-lg border bg-background p-5 shadow-xl"
            data-testid="workspace-import-dialog"
        >
            <div class="flex items-center justify-between">
                <DialogTitle class="text-base font-semibold">
                    {{ t("workspace.importDialogTitle") }}
                </DialogTitle>
                <button
                    type="button"
                    class="text-muted-foreground"
                    data-testid="workspace-import-close"
                    @click="close"
                >
                    {{ t("workspace.importClose") }}
                </button>
            </div>
            <div class="mt-4 flex gap-2">
                <input
                    v-model="path"
                    data-form-field="workspaceForm.rootPath"
                    class="min-w-0 flex-1 rounded border bg-background px-2 py-1.5 text-sm"
                    :placeholder="t('workspace.sourcePathPlaceholder')"
                    data-testid="workspace-import-path"
                    :disabled="importing"
                />
                <button
                    type="button"
                    class="rounded border px-3 py-1.5 text-sm"
                    data-testid="workspace-import-read"
                    :disabled="loading || importing || pathValidation.submitDisabled"
                    @click="browse()"
                >
                    {{ t("workspace.readDirectory") }}
                </button>
            </div>
            <p
                v-if="pathValidation.showError"
                class="mt-1 text-xs text-destructive"
                data-testid="workspace-import-path-error"
            >
                {{ t(pathValidation.primaryIssue!.messageKey) }}
            </p>
            <p
                v-if="error"
                class="mt-3 text-sm text-destructive"
                data-testid="workspace-import-error"
            >
                {{ error }}
            </p>
            <div
                class="mt-3 max-h-48 overflow-auto rounded border text-sm"
                data-testid="workspace-import-entries"
            >
                <button
                    v-for="entry in entries"
                    :key="entry.name"
                    type="button"
                    class="block w-full border-b px-3 py-2 text-left last:border-0 hover:bg-muted/50"
                    :disabled="importing || entry.kind !== 'directory'"
                    @click="openEntry(entry)"
                >
                    {{ entry.kind === "directory" ? "📁" : "📄" }} {{ entry.name }}
                </button>
                <p v-if="entries.length === 0" class="p-3 text-muted-foreground">
                    {{ t("workspace.sourceEmpty") }}
                </p>
            </div>
            <label class="mt-3 block text-xs text-muted-foreground">
                {{ t("workspace.importExcludeRules") }}
                <textarea
                    v-model="excludeRules"
                    data-form-field="textarea.optional.2000"
                    class="mt-1 min-h-20 w-full rounded border bg-background p-2 text-sm"
                    data-testid="workspace-import-exclude"
                    :disabled="importing"
                />
            </label>
            <p
                v-if="excludeRulesValidation.showError"
                class="mt-1 text-xs text-destructive"
                data-testid="workspace-import-exclude-error"
            >
                {{ t(excludeRulesValidation.primaryIssue!.messageKey) }}
            </p>
            <p
                v-if="recovered"
                class="mt-2 text-xs text-muted-foreground"
                data-testid="workspace-import-recovered"
            >
                {{ t("workspace.importRecovered") }}
            </p>
            <div class="mt-4 flex items-center justify-between gap-2">
                <span
                    v-if="status"
                    class="text-xs text-muted-foreground"
                    data-testid="workspace-import-status"
                >
                    {{ t("workspace.importStatusLabel") }}：{{ statusLabel
                    }}<template v-if="errorCode"> · {{ errorCode }}</template>
                </span>
                <span v-else />
                <div class="flex items-center gap-2">
                    <button
                        v-if="importing"
                        type="button"
                        class="rounded border px-3 py-1.5 text-sm"
                        data-testid="workspace-import-cancel"
                        @click="cancelImport"
                    >
                        {{ t("workspace.importCancel") }}
                    </button>
                    <button
                        type="button"
                        class="rounded bg-primary px-3 py-1.5 text-sm text-primary-foreground disabled:opacity-50"
                        data-testid="workspace-import-start"
                        :disabled="
                            importing ||
                            pathValidation.submitDisabled ||
                            excludeRulesValidation.submitDisabled
                        "
                        @click="startImport"
                    >
                        {{ t("workspace.importStart") }}
                    </button>
                </div>
            </div>
        </DialogContent>
    </Dialog>
</template>
