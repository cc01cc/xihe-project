<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref } from "vue";
import { useI18n } from "vue-i18n";
import { RotateCcw } from "@lucide/vue";
import { request } from "../../../composables/api";
import { useDraftLeaveGuard } from "../../../composables/useDraftLeaveGuard";
import { presentCauseError, type ErrorPresentation } from "../../../lib/errorMessages";
import { Button } from "../../../components/ui/button";
import { notesPanelPreferred, setNotesPanelPreferred } from "../lib/panelPreference";
import NotebookEditorPanel from "../components/NotebookEditorPanel.vue";
import NotebookHeader from "../components/NotebookHeader.vue";
import NotebookLeaveDialog from "../components/NotebookLeaveDialog.vue";
import NotebookListPanel from "../components/NotebookListPanel.vue";
import NotebookStats from "../components/NotebookStats.vue";
import {
    notebookPath,
    type NotebookExport,
    type NotebookList,
    type NotebookMetadata,
} from "../lib/notebookWire";

withDefaults(defineProps<{ compact?: boolean }>(), { compact: false });

const { t, locale } = useI18n();
const notebooks = ref<NotebookMetadata[]>([]);
const selectedId = ref<string | null>(null);
const selected = ref<NotebookExport | null>(null);
const titleDraft = ref("");
const bodyDraft = ref("");
const ttlDays = ref(7);
const includeArchived = ref(false);
const loading = ref(false);
const loadingDetail = ref(false);
const saving = ref(false);
const creating = ref(false);
const archiving = ref(false);
const restoring = ref(false);
const archivingConfirmed = ref(false);
const exporting = ref(false);
const loadError = ref<ErrorPresentation | null>(null);
const writeError = ref<ErrorPresentation | null>(null);
const exportError = ref<ErrorPresentation | null>(null);
const notice = ref("");
const preferringPanel = ref(notesPanelPreferred());
const pendingAction = ref<(() => void) | null>(null);
let requestSequence = 0;
let detailSequence = 0;

const selectedMeta = computed(
    () => notebooks.value.find((notebook) => notebook.id === selectedId.value) ?? null,
);
const selectedArchived = computed(() => Boolean(selectedMeta.value?.archivedAt));
const hasUnsavedChanges = computed(() => {
    const current = selected.value;
    if (!current) return false;
    return (
        titleDraft.value !== current.title ||
        bodyDraft.value !== current.bodyMarkdown ||
        ttlDays.value !== current.ttlDays
    );
});

const { promptOpen: leavePromptOpen, setDrafts, keepEditing, discardDrafts } = useDraftLeaveGuard();
const dialogOpen = computed(() => leavePromptOpen.value || pendingAction.value !== null);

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
    SCRATCHPAD_IDEMPOTENCY_CONFLICT: "workspaceNav.scratchpadPage.conflict",
    SCRATCHPAD_QUOTA_EXCEEDED: "workspaceNav.scratchpadPage.quotaExceeded",
    SCRATCHPAD_NOTEBOOK_EXPIRED: "workspaceNav.scratchpadPage.expired",
    SCRATCHPAD_NOTEBOOK_NOT_FOUND: "workspaceNav.scratchpadPage.notFound",
};

function notebookError(cause: unknown, fallbackKey: string): ErrorPresentation {
    const code = (cause as { problem?: { code?: string } } | null)?.problem?.code;
    const key = code ? NOTEBOOK_ERROR_KEYS[code] : undefined;
    return key ? localError(key) : errorMessage(fallbackKey, cause);
}

function formattedDate(value: string): string {
    return new Intl.DateTimeFormat(locale.value === "en" ? "en-US" : "zh-Hans", {
        dateStyle: "medium",
        timeStyle: "short",
    }).format(new Date(value));
}

function operationKey(): string {
    return `ui-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
}

function runGuarded(action: () => void): void {
    if (hasUnsavedChanges.value) {
        pendingAction.value = action;
        return;
    }
    action();
}

async function loadDetail(notebookId: string): Promise<void> {
    const sequence = ++detailSequence;
    loadingDetail.value = true;
    loadError.value = null;
    writeError.value = null;
    try {
        const response = await request<NotebookExport>(notebookPath(notebookId));
        if (sequence !== detailSequence) return;
        selected.value = response;
        selectedId.value = response.id;
        titleDraft.value = response.title;
        bodyDraft.value = response.bodyMarkdown;
        ttlDays.value = response.ttlDays;
        archivingConfirmed.value = false;
        updateLeaveGuard();
    } catch (cause) {
        if (sequence === detailSequence) {
            loadError.value = notebookError(cause, "workspaceNav.scratchpadPage.loadFailed");
        }
    } finally {
        if (sequence === detailSequence) loadingDetail.value = false;
    }
}

async function loadList(preferredId?: string): Promise<void> {
    const sequence = ++requestSequence;
    loading.value = true;
    loadError.value = null;
    notice.value = "";
    try {
        const response = await request<NotebookList>(
            `/scratchpad/notebooks?includeArchived=${includeArchived.value}`,
        );
        if (sequence !== requestSequence) return;
        notebooks.value = response.notebooks;
        const wanted = preferredId ?? selectedId.value;
        const next =
            response.notebooks.find((item) => item.id === wanted) ??
            response.notebooks.find((item) => !item.archivedAt) ??
            response.notebooks[0] ??
            null;
        if (!next) {
            selectedId.value = null;
            selected.value = null;
            titleDraft.value = "";
            bodyDraft.value = "";
            updateLeaveGuard();
            return;
        }
        if (next.archivedAt) {
            selectedId.value = next.id;
            selected.value = null;
            titleDraft.value = next.title;
            bodyDraft.value = "";
            updateLeaveGuard();
            return;
        }
        await loadDetail(next.id);
    } catch (cause) {
        if (sequence === requestSequence) {
            loadError.value = errorMessage("workspaceNav.scratchpadPage.loadFailed", cause);
        }
    } finally {
        if (sequence === requestSequence) loading.value = false;
    }
}

function selectNotebook(notebook: NotebookMetadata): void {
    if (notebook.id === selectedId.value) return;
    runGuarded(() => {
        if (notebook.archivedAt) {
            detailSequence += 1;
            selectedId.value = notebook.id;
            selected.value = null;
            titleDraft.value = notebook.title;
            bodyDraft.value = "";
            updateLeaveGuard();
            return;
        }
        selectedId.value = notebook.id;
        void loadDetail(notebook.id);
    });
}

function toggleArchived(): void {
    runGuarded(() => {
        includeArchived.value = !includeArchived.value;
        selectedId.value = null;
        selected.value = null;
        void loadList();
    });
}

async function createNotebook(): Promise<void> {
    creating.value = true;
    writeError.value = null;
    try {
        const created = await request<NotebookMetadata>("/scratchpad/notebooks", {
            method: "POST",
            body: JSON.stringify({
                title: t("workspaceNav.scratchpadPage.untitled"),
                body: "",
                ttlDays: 7,
                operationKey: operationKey(),
            }),
        });
        includeArchived.value = false;
        await loadList(created.id);
    } catch (cause) {
        writeError.value = errorMessage("workspaceNav.scratchpadPage.createFailed", cause);
    } finally {
        creating.value = false;
    }
}

async function saveNotebook(): Promise<void> {
    const current = selected.value;
    if (!current) return;
    if (!titleDraft.value.trim()) {
        writeError.value = localError("workspaceNav.scratchpadPage.titleRequired");
        return;
    }
    saving.value = true;
    writeError.value = null;
    try {
        const saved = await request<NotebookMetadata>(notebookPath(current.id), {
            method: "PATCH",
            body: JSON.stringify({
                revision: current.revision,
                operationKey: operationKey(),
                title: titleDraft.value.trim(),
                body: bodyDraft.value,
                ttlDays: ttlDays.value,
            }),
        });
        selected.value = {
            ...saved,
            bodyMarkdown: bodyDraft.value,
            source: "notebook.export",
        };
        const index = notebooks.value.findIndex((item) => item.id === saved.id);
        if (index >= 0) notebooks.value[index] = saved;
        notice.value = t("workspaceNav.scratchpadPage.saved");
        updateLeaveGuard();
    } catch (cause) {
        writeError.value = notebookError(cause, "workspaceNav.scratchpadPage.writeFailed");
        const code = (cause as { problem?: { code?: string } } | null)?.problem?.code;
        if (code === "SCRATCHPAD_CONFLICT") await loadDetail(current.id);
    } finally {
        saving.value = false;
    }
}

async function archiveNotebook(): Promise<void> {
    const current = selected.value;
    if (!current) return;
    if (hasUnsavedChanges.value) {
        writeError.value = localError("workspaceNav.scratchpadPage.saveBeforeArchive");
        return;
    }
    if (!archivingConfirmed.value) {
        archivingConfirmed.value = true;
        return;
    }
    archiving.value = true;
    writeError.value = null;
    try {
        await request<NotebookMetadata>(`${notebookPath(current.id)}/archive`, {
            method: "POST",
            body: JSON.stringify({
                revision: current.revision,
                operationKey: operationKey(),
            }),
        });
        archivingConfirmed.value = false;
        selectedId.value = null;
        selected.value = null;
        await loadList();
    } catch (cause) {
        writeError.value = notebookError(cause, "workspaceNav.scratchpadPage.archiveFailed");
    } finally {
        archiving.value = false;
    }
}

async function restoreNotebook(notebook: NotebookMetadata): Promise<void> {
    restoring.value = true;
    writeError.value = null;
    try {
        await request<NotebookMetadata>(`${notebookPath(notebook.id)}/restore`, {
            method: "POST",
            body: JSON.stringify({
                revision: notebook.revision,
                operationKey: operationKey(),
                ttlDays: notebook.ttlDays,
            }),
        });
        includeArchived.value = false;
        await loadList(notebook.id);
    } catch (cause) {
        writeError.value = notebookError(cause, "workspaceNav.scratchpadPage.restoreFailed");
    } finally {
        restoring.value = false;
    }
}

function exportNotebook(): void {
    const current = selected.value;
    if (!current) return;
    exporting.value = true;
    exportError.value = null;
    try {
        const safeTitle = current.title.replace(/[\\/:*?"<>|]/g, "_").slice(0, 80);
        const blob = new Blob([current.bodyMarkdown], { type: "text/markdown" });
        const url = URL.createObjectURL(blob);
        const anchor = document.createElement("a");
        anchor.href = url;
        anchor.download = `${safeTitle || "notebook"}.md`;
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

function setPreferPanel(value: boolean | "indeterminate"): void {
    preferringPanel.value = value === true;
    setNotesPanelPreferred(preferringPanel.value);
}

function dialogDiscard(): void {
    discardDrafts();
    const action = pendingAction.value;
    pendingAction.value = null;
    if (action) {
        action();
    } else {
        updateLeaveGuard();
    }
}

function dialogKeep(): void {
    keepEditing();
    pendingAction.value = null;
}

onMounted(() => {
    void loadList();
});

onScopeDispose(() => {
    requestSequence += 1;
    detailSequence += 1;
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
            :loading="loading || loadingDetail || creating || restoring"
            :exporting="exporting"
            :preferring-panel="preferringPanel"
            @refresh="runGuarded(loadList)"
            @export="exportNotebook"
            @update:preferring-panel="setPreferPanel"
        />

        <div
            v-if="loadError"
            class="rounded-lg border border-destructive/40 px-3 py-2 text-sm text-destructive"
            role="alert"
        >
            {{ loadError.copy }}
        </div>
        <div
            v-else-if="notice"
            class="rounded-lg border bg-muted px-3 py-2 text-sm text-muted-foreground"
            role="status"
        >
            {{ notice }}
        </div>

        <div class="grid min-h-0 flex-1 gap-4 lg:grid-cols-[18rem_minmax(0,1fr)]">
            <NotebookListPanel
                :notebooks="notebooks"
                :selected-id="selectedId"
                :include-archived="includeArchived"
                :loading="loading || creating"
                @select="selectNotebook"
                @create="createNotebook"
                @toggle-archived="toggleArchived"
                @restore="restoreNotebook"
            />

            <div class="min-w-0">
                <div v-if="loadingDetail" class="p-6 text-sm text-muted-foreground" role="status">
                    {{ t("workspaceNav.scratchpadPage.loading") }}
                </div>
                <section
                    v-else-if="selectedArchived && selectedMeta"
                    class="flex h-full min-h-64 flex-col items-start justify-center gap-3 rounded-xl border bg-card p-8"
                    data-testid="scratchpad-archived-detail"
                >
                    <h2 class="text-lg font-semibold">{{ selectedMeta.title }}</h2>
                    <p class="text-sm text-muted-foreground">
                        {{
                            t("workspaceNav.scratchpadPage.archivedHint", {
                                date: formattedDate(
                                    selectedMeta.archivedAt ?? selectedMeta.updatedAt,
                                ),
                            })
                        }}
                    </p>
                    <Button
                        :disabled="restoring"
                        data-testid="scratchpad-restore"
                        @click="restoreNotebook(selectedMeta)"
                    >
                        <RotateCcw class="mr-2 size-4" aria-hidden="true" />
                        {{
                            restoring
                                ? t("workspaceNav.scratchpadPage.restoring")
                                : t("workspaceNav.scratchpadPage.restore")
                        }}
                    </Button>
                </section>
                <NotebookEditorPanel
                    v-else-if="selected"
                    :title="titleDraft"
                    :body="bodyDraft"
                    :ttl-days="ttlDays"
                    :revision="selected.revision"
                    :saving="saving"
                    :archiving="archiving"
                    :dirty="hasUnsavedChanges"
                    :archiving-confirmed="archivingConfirmed"
                    :error="writeError"
                    @update:title="
                        titleDraft = $event;
                        updateLeaveGuard();
                    "
                    @update:body="
                        bodyDraft = $event;
                        updateLeaveGuard();
                    "
                    @update:ttl-days="
                        ttlDays = $event;
                        updateLeaveGuard();
                    "
                    @save="saveNotebook"
                    @archive="archiveNotebook"
                    @cancel-archive="archivingConfirmed = false"
                    @export="exportNotebook"
                />
                <div
                    v-else-if="!notebooks.length"
                    class="flex h-full min-h-64 flex-col items-center justify-center gap-3 rounded-xl border border-dashed p-8 text-center"
                    data-testid="scratchpad-empty"
                >
                    <h2 class="text-lg font-semibold">
                        {{ t("workspaceNav.scratchpadPage.emptyTitle") }}
                    </h2>
                    <p class="max-w-md text-sm text-muted-foreground">
                        {{ t("workspaceNav.scratchpadPage.emptyBody") }}
                    </p>
                    <Button
                        :disabled="creating"
                        data-testid="scratchpad-empty-create"
                        @click="createNotebook"
                    >
                        {{ t("workspaceNav.scratchpadPage.newNotebook") }}
                    </Button>
                </div>
                <div
                    v-else-if="!selectedArchived"
                    class="flex h-full min-h-64 items-center justify-center rounded-xl border border-dashed p-8 text-sm text-muted-foreground"
                >
                    {{ t("workspaceNav.scratchpadPage.selectNotebook") }}
                </div>

                <NotebookStats
                    v-if="selected && !loadingDetail"
                    class="mt-4"
                    :stats="selected.stats"
                    :expires-at="selected.expiresAt"
                />
            </div>
        </div>

        <NotebookLeaveDialog :open="dialogOpen" @keep="dialogKeep" @discard="dialogDiscard" />
    </section>
</template>
