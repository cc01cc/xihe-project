<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref } from "vue";
import { useI18n } from "vue-i18n";
import { request, workspaceHeaders } from "../../../composables/api";
import { useDraftLeaveGuard } from "../../../composables/useDraftLeaveGuard";
import { presentCauseError, type ErrorPresentation } from "../../../lib/errorMessages";
import { readActiveWorkspaceId } from "../../../lib/workspaceContext";
import { notesPanelPreferred, setNotesPanelPreferred } from "../lib/panelPreference";
import NotebookReadPanel from "../components/NotebookReadPanel.vue";
import NotebookEditorPanel from "../components/NotebookEditorPanel.vue";
import NotebookStats from "../components/NotebookStats.vue";
import NotebookStatus from "../components/NotebookStatus.vue";
import NotebookEmptyState from "../components/NotebookEmptyState.vue";
import NotebookLeaveDialog from "../components/NotebookLeaveDialog.vue";
import NotebookHeader from "../components/NotebookHeader.vue";
import {
    nextPath,
    readPath,
    type NotebookExport,
    type NotebookMetadata,
    type ReadMode,
    type ReadWindow,
} from "../lib/notebookWire";

const READ_MODES: ReadMode[] = ["lines", "paragraphs", "skip_empty", "sampled", "search"];

withDefaults(defineProps<{ compact?: boolean }>(), { compact: false });
const { locale, t } = useI18n();
const notebook = ref<NotebookMetadata | null>(null);
const appendDraft = ref("");
const replaceDraft = ref("");
const replaceStart = ref(1);
const replaceEnd = ref(1);
const ttlDays = ref(7);
const readMode = ref<ReadMode>("lines");
const readQuery = ref("");
const everyN = ref(2);
const readWindow = ref<ReadWindow | null>(null);
const loading = ref(false);
const writing = ref<false | "append" | "replace" | "clear" | "import">(false);
const reading = ref(false);
const exporting = ref(false);
const loadingRead = ref(false);
const loadError = ref<ErrorPresentation | null>(null);
const writeError = ref<ErrorPresentation | null>(null);
const readError = ref<ErrorPresentation | null>(null);
const exportError = ref<ErrorPresentation | null>(null);
const notice = ref("");
const clearConfirmation = ref(false);
const editorClosed = ref(false);
const preferringPanel = ref(notesPanelPreferred());
let requestSequence = 0;
let readSequence = 0;

const hasUnsavedChanges = computed(
    () => appendDraft.value.length > 0 || replaceDraft.value.length > 0,
);
const { promptOpen: leavePromptOpen, setDrafts, keepEditing, discardDrafts } = useDraftLeaveGuard();

function updateLeaveGuard(): void {
    setDrafts(hasUnsavedChanges.value ? [t("workspaceNav.scratchpadPage.title")] : []);
}

function errorMessage(key: string, cause: unknown): ErrorPresentation {
    return presentCauseError(t, cause, t(key));
}

function localError(key: string): ErrorPresentation {
    return presentCauseError(t, undefined, t(key));
}

const NOTEBOOK_ERROR_KEYS: Record<string, string> = {
    SCRATCHPAD_CONFLICT: "workspaceNav.scratchpadPage.conflict",
    SCRATCHPAD_CURSOR_STALE: "workspaceNav.scratchpadPage.cursorStale",
    SCRATCHPAD_QUOTA_EXCEEDED: "workspaceNav.scratchpadPage.quotaExceeded",
    SCRATCHPAD_NOTEBOOK_EXPIRED: "workspaceNav.scratchpadPage.expired",
};

function notebookError(cause: unknown, fallbackKey: string): ErrorPresentation {
    const code = (cause as { problem?: { code?: string } } | null)?.problem?.code;
    const key = code ? NOTEBOOK_ERROR_KEYS[code] : undefined;
    return key ? localError(key) : errorMessage(fallbackKey, cause);
}

function formattedDate(value: string | null): string {
    if (!value) return t("workspaceNav.scratchpadPage.neverExpires");
    const language = locale.value === "en" ? "en-US" : "zh-Hans";
    return new Intl.DateTimeFormat(language, {
        dateStyle: "medium",
        timeStyle: "short",
    }).format(new Date(value));
}

function applyMetadata(next: NotebookMetadata): void {
    notebook.value = next;
    ttlDays.value = next.ttlDays;
}

function scopedHeaders(): Record<string, string> | undefined {
    const workspaceId = readActiveWorkspaceId();
    return workspaceId ? workspaceHeaders(workspaceId) : undefined;
}

async function loadNotebook(): Promise<void> {
    const sequence = ++requestSequence;
    loading.value = true;
    loadError.value = null;
    notice.value = "";
    try {
        const response = await request<NotebookMetadata>("/scratchpad/notebook");
        if (sequence !== requestSequence) return;
        applyMetadata(response);
    } catch (cause) {
        if (sequence === requestSequence) {
            loadError.value = errorMessage("workspaceNav.scratchpadPage.loadFailed", cause);
        }
    } finally {
        if (sequence === requestSequence) loading.value = false;
    }
}

function operationKey(): string {
    return `ui-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
}

async function submitWrite(
    action: "append" | "replace" | "clear" | "import",
    path: string,
    body: Record<string, unknown>,
): Promise<boolean> {
    const current = notebook.value;
    if (!current) return false;
    writing.value = action;
    writeError.value = null;
    notice.value = "";
    try {
        const saved = await request<NotebookMetadata>(path, {
            method: "POST",
            body: JSON.stringify({
                ...body,
                operationKey: operationKey(),
                revision: current.revision,
                ttlDays: ttlDays.value,
            }),
        });
        applyMetadata(saved);
        notice.value = t("workspaceNav.scratchpadPage.saved");
        return true;
    } catch (cause) {
        writeError.value = notebookError(cause, "workspaceNav.scratchpadPage.writeFailed");
        if (
            (cause as { problem?: { code?: string } } | null)?.problem?.code ===
            "SCRATCHPAD_CONFLICT"
        ) {
            await loadNotebook();
        }
        return false;
    } finally {
        writing.value = false;
    }
}

async function append(): Promise<void> {
    const body = appendDraft.value;
    if (!body.trim()) {
        writeError.value = localError("workspaceNav.scratchpadPage.appendRequired");
        return;
    }
    if (!(await submitWrite("append", "/scratchpad/notebook/append", { body }))) return;
    appendDraft.value = "";
    updateLeaveGuard();
    await readNotebook();
}

async function replaceRange(): Promise<void> {
    if (replaceStart.value < 1 || replaceEnd.value < replaceStart.value) {
        writeError.value = localError("workspaceNav.scratchpadPage.rangeInvalid");
        return;
    }
    if (
        !(await submitWrite("replace", "/scratchpad/notebook/replace-range", {
            body: replaceDraft.value,
            startLine: replaceStart.value,
            endLine: replaceEnd.value,
        }))
    ) {
        return;
    }
    replaceDraft.value = "";
    updateLeaveGuard();
    await readNotebook();
}

async function importFile(fileId: string): Promise<void> {
    const id = fileId.trim();
    if (!id) {
        writeError.value = localError("workspaceNav.scratchpadPage.importRequired");
        return;
    }
    if (!(await submitWrite("import", "/scratchpad/notebook/import", { fileId: id }))) return;
    await readNotebook();
}

async function clearNotebook(): Promise<void> {
    if (!clearConfirmation.value) {
        clearConfirmation.value = true;
        return;
    }
    if (!(await submitWrite("clear", "/scratchpad/notebook/clear", {}))) return;
    clearConfirmation.value = false;
    appendDraft.value = "";
    replaceDraft.value = "";
    updateLeaveGuard();
    readWindow.value = null;
    await readNotebook();
}

async function exportNotebook(): Promise<void> {
    exporting.value = true;
    exportError.value = null;
    notice.value = "";
    try {
        const exported = await request<NotebookExport>("/scratchpad/notebook/export", {
            headers: scopedHeaders(),
        });
        const blob = new Blob([exported.bodyMarkdown], { type: "text/markdown" });
        const url = URL.createObjectURL(blob);
        const anchor = document.createElement("a");
        anchor.href = url;
        anchor.download = `xihe-notebook-${new Date().toISOString().slice(0, 10)}.md`;
        document.body.appendChild(anchor);
        anchor.click();
        anchor.remove();
        URL.revokeObjectURL(url);
        notice.value = t("workspaceNav.scratchpadPage.exported");
    } catch (cause) {
        exportError.value = errorMessage("workspaceNav.scratchpadPage.exportFailed", cause);
    } finally {
        exporting.value = false;
    }
}

async function readNotebook(): Promise<void> {
    const sequence = ++readSequence;
    readError.value = null;
    if (readMode.value === "search" && !readQuery.value.trim()) {
        readError.value = localError("workspaceNav.scratchpadPage.searchRequired");
        return;
    }
    reading.value = true;
    try {
        const response = await request<ReadWindow>(
            readPath(readMode.value, { query: readQuery.value, everyN: everyN.value }),
        );
        if (sequence !== readSequence) return;
        readWindow.value = response;
        if (response.metadata) applyMetadata(response.metadata);
    } catch (cause) {
        if (sequence === readSequence) {
            readError.value = notebookError(cause, "workspaceNav.scratchpadPage.readFailed");
        }
    } finally {
        if (sequence === readSequence) reading.value = false;
    }
}

async function nextWindow(): Promise<void> {
    const current = readWindow.value;
    if (!current) return;
    loadingRead.value = true;
    readError.value = null;
    try {
        readWindow.value = await request<ReadWindow>(
            nextPath(current, { query: readQuery.value, everyN: everyN.value }),
        );
    } catch (cause) {
        readError.value = notebookError(cause, "workspaceNav.scratchpadPage.readFailed");
    } finally {
        loadingRead.value = false;
    }
}

function setPreferPanel(value: boolean | "indeterminate"): void {
    preferringPanel.value = value === true;
    setNotesPanelPreferred(preferringPanel.value);
}

onMounted(() => {
    void loadNotebook();
});

onScopeDispose(() => {
    requestSequence += 1;
    readSequence += 1;
});
</script>

<template>
    <section
        :class="
            compact
                ? 'flex h-full min-h-0 flex-1 flex-col gap-3 overflow-y-auto p-3'
                : 'flex min-h-0 flex-1 flex-col gap-5 overflow-y-auto p-4 sm:p-6'
        "
        data-testid="scratchpad-page"
    >
        <NotebookHeader
            :compact="compact"
            :loading="loading"
            :exporting="exporting"
            :preferring-panel="preferringPanel"
            @refresh="loadNotebook"
            @export="exportNotebook"
            @update:preferring-panel="setPreferPanel"
        />

        <NotebookStatus
            :loading="loading"
            :has-notebook="notebook !== null"
            :load-error="loadError"
            :export-error="exportError"
            :notice="notice"
        />

        <template v-if="notebook">
            <NotebookEmptyState v-if="notebook.stats.lines === 0" />

            <NotebookStats :stats="notebook.stats" :expires-at="notebook.expiresAt" />

            <div class="grid min-h-0 gap-4 xl:grid-cols-[minmax(0,1.15fr)_minmax(18rem,0.85fr)]">
                <NotebookEditorPanel
                    :revision="notebook.revision"
                    :ttl-days="ttlDays"
                    :append-draft="appendDraft"
                    :replace-draft="replaceDraft"
                    :replace-start="replaceStart"
                    :replace-end="replaceEnd"
                    :writing="writing"
                    :clear-confirmation="clearConfirmation"
                    :error="writeError"
                    :closed="editorClosed"
                    @update:ttl-days="ttlDays = $event"
                    @update:append-draft="
                        appendDraft = $event;
                        updateLeaveGuard();
                    "
                    @update:replace-draft="
                        replaceDraft = $event;
                        updateLeaveGuard();
                    "
                    @update:replace-start="
                        replaceStart = $event;
                        updateLeaveGuard();
                    "
                    @update:replace-end="
                        replaceEnd = $event;
                        updateLeaveGuard();
                    "
                    @append="append"
                    @replace="replaceRange"
                    @clear="clearNotebook"
                    @cancel-clear="clearConfirmation = false"
                    @import="importFile"
                    @close="editorClosed = true"
                    @reopen="editorClosed = false"
                />

                <NotebookReadPanel
                    v-if="notebook.stats.lines > 0"
                    :notebook="notebook"
                    :read-window="readWindow"
                    :mode="readMode"
                    :modes="READ_MODES"
                    :query="readQuery"
                    :every-n="everyN"
                    :reading="reading"
                    :loading-read="loadingRead"
                    :error="readError"
                    :format-date="formattedDate"
                    @update:mode="readMode = $event"
                    @update:query="readQuery = $event"
                    @update:every-n="everyN = $event"
                    @read="readNotebook"
                    @next="nextWindow"
                />
            </div>
        </template>

        <NotebookLeaveDialog :open="leavePromptOpen" @keep="keepEditing" @discard="discardDrafts" />
    </section>
</template>
