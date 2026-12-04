<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { FilePlus2, NotebookPen, Search, Trash2 } from "@lucide/vue";
import {
    AlertDialog,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../../../components/ui/alert-dialog";
import { Button } from "../../../components/ui/button";
import { Checkbox } from "../../../components/ui/checkbox";
import { Input } from "../../../components/ui/input";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import { Textarea } from "../../../components/ui/textarea";
import { request } from "../../../composables/api";
import { useDraftLeaveGuard } from "../../../composables/useDraftLeaveGuard";
import { presentCauseError } from "../../../lib/errorMessages";
import type { components } from "../../../types/generated/openapi";
import { notesPanelPreferred, setNotesPanelPreferred } from "../lib/panelPreference";

type ScratchpadNote = components["schemas"]["ScratchpadNote"];
type ScratchpadNoteRef = components["schemas"]["ScratchpadNoteRef"];
type ScratchpadNoteList = components["schemas"]["ScratchpadNoteList"];
type NoteRefKind = ScratchpadNoteRef["kind"];

interface NoteDraft {
    noteId: string | null;
    revision: number | null;
    title: string;
    body: string;
    refsText: string;
    ttlDays: number;
}

const REF_KINDS = new Set<NoteRefKind>(["task", "decision", "run", "session"]);
const TTL_OPTIONS = [3, 7, 14] as const;
const RECOVERY_DAYS = 7;
const props = withDefaults(defineProps<{ compact?: boolean }>(), { compact: false });

const { locale, t } = useI18n();
const notes = ref<ScratchpadNote[]>([]);
const searchText = ref("");
const activeSearch = ref("");
const recoverableView = ref(false);
const preferringPanel = ref(notesPanelPreferred());
const draft = ref<NoteDraft>(emptyDraft());
const savedDraft = ref<NoteDraft>(emptyDraft());
const editorOpen = ref(false);
const pendingSelection = ref<ScratchpadNote | "new" | null>(null);
const loading = ref(false);
const saving = ref(false);
const deleting = ref(false);
const deleteConfirmation = ref(false);
const loadError = ref("");
const formError = ref("");
const saveNotice = ref("");
let requestSequence = 0;
let draftGeneration = 0;

const saveLabel = computed(() =>
    saving.value ? t("workspaceNav.scratchpadPage.saving") : t("workspaceNav.scratchpadPage.save"),
);
const saveDisabled = computed(() => saving.value || deleting.value || recoverableView.value);
const activeNote = computed(() =>
    draft.value.noteId ? notes.value.find((note) => note.id === draft.value.noteId) : undefined,
);
const hasUnsavedChanges = computed(
    () =>
        draft.value.noteId !== savedDraft.value.noteId ||
        draft.value.title !== savedDraft.value.title ||
        draft.value.body !== savedDraft.value.body ||
        draft.value.refsText !== savedDraft.value.refsText ||
        draft.value.ttlDays !== savedDraft.value.ttlDays,
);
const {
    promptOpen: leavePromptOpen,
    setDrafts: setLeaveDrafts,
    keepEditing: keepEditingBeforeLeave,
    discardDrafts: discardDraftsBeforeLeave,
} = useDraftLeaveGuard();

watch(
    hasUnsavedChanges,
    (dirty) => {
        setLeaveDrafts(dirty ? ["scratchpad"] : []);
    },
    { immediate: true },
);

function emptyDraft(): NoteDraft {
    return {
        noteId: null,
        revision: null,
        title: "",
        body: "",
        refsText: "",
        ttlDays: 7,
    };
}

function draftFromNote(note: ScratchpadNote): NoteDraft {
    return {
        noteId: note.id,
        revision: note.revision,
        title: note.title,
        body: note.body,
        refsText: note.refs.map((reference) => `${reference.kind}:${reference.id}`).join("\n"),
        ttlDays: note.ttlDays,
    };
}

const bodyCharacterCount = computed(() => Array.from(draft.value.body).length);
const bodyCharacterLimit = 8000;

function daysLeft(value: string): number {
    return Math.max(0, Math.ceil((new Date(value).getTime() - Date.now()) / 86_400_000));
}

function recoveryDaysLeft(value: string): number {
    return Math.max(
        0,
        Math.ceil(
            (new Date(value).getTime() + RECOVERY_DAYS * 86_400_000 - Date.now()) / 86_400_000,
        ),
    );
}

function setPreferPanel(value: boolean | "indeterminate"): void {
    preferringPanel.value = value === true;
    setNotesPanelPreferred(preferringPanel.value);
}

function parseRefs(value: string): ScratchpadNoteRef[] {
    const lines = value
        .split(/\r?\n/u)
        .map((line) => line.trim())
        .filter(Boolean);
    return lines.map((line) => {
        const separator = line.indexOf(":");
        const kind = line.slice(0, separator) as NoteRefKind;
        const id = line.slice(separator + 1).trim();
        if (separator < 1 || !REF_KINDS.has(kind) || !id) {
            throw new Error("invalid reference");
        }
        return { kind, id };
    });
}

function errorMessage(key: string, cause: unknown): string {
    return presentCauseError(t, cause, t(key)).copy;
}

function formattedDate(value: string): string {
    const language = locale.value === "en" ? "en-US" : "zh-Hans";
    return new Intl.DateTimeFormat(language, { dateStyle: "medium" }).format(new Date(value));
}

function selectNote(note: ScratchpadNote): void {
    if (saving.value || deleting.value) return;
    if (hasUnsavedChanges.value) {
        pendingSelection.value = note;
        return;
    }
    applyNoteSelection(note);
}

function applyNoteSelection(note: ScratchpadNote): void {
    draftGeneration += 1;
    draft.value = draftFromNote(note);
    savedDraft.value = { ...draft.value };
    editorOpen.value = true;
    formError.value = "";
    saveNotice.value = "";
    deleteConfirmation.value = false;
}

function startNewNote(): void {
    if (saving.value || deleting.value || recoverableView.value) return;
    if (hasUnsavedChanges.value) {
        pendingSelection.value = "new";
        return;
    }
    applyNewNote();
}

function applyNewNote(): void {
    draftGeneration += 1;
    draft.value = emptyDraft();
    savedDraft.value = { ...draft.value };
    editorOpen.value = true;
    formError.value = "";
    saveNotice.value = "";
    deleteConfirmation.value = false;
}

function keepEditing(): void {
    pendingSelection.value = null;
}

function discardAndSelect(): void {
    const next = pendingSelection.value;
    pendingSelection.value = null;
    if (next === "new") {
        applyNewNote();
    } else if (next) {
        applyNoteSelection(next);
    }
}

function discardDraftAndLeave(): void {
    draftGeneration += 1;
    draft.value = { ...savedDraft.value };
    discardDraftsBeforeLeave();
}

async function loadNotes(query = ""): Promise<void> {
    const sequence = ++requestSequence;
    const generation = draftGeneration;
    loading.value = true;
    loadError.value = "";
    activeSearch.value = query;
    try {
        const params = new URLSearchParams();
        if (query) params.set("q", query);
        if (recoverableView.value) params.set("state", "recoverable");
        const path = params.size ? `/scratchpad/notes?${params.toString()}` : "/scratchpad/notes";
        const response = await request<ScratchpadNoteList>(path);
        if (sequence !== requestSequence) return;
        notes.value = response.notes;
        if (generation === draftGeneration && !editorOpen.value && response.notes[0]) {
            draft.value = draftFromNote(response.notes[0]);
            savedDraft.value = { ...draft.value };
            editorOpen.value = true;
        }
    } catch (cause) {
        if (sequence === requestSequence) {
            loadError.value = errorMessage(
                query
                    ? "workspaceNav.scratchpadPage.searchFailed"
                    : "workspaceNav.scratchpadPage.loadFailed",
                cause,
            );
        }
    } finally {
        if (sequence === requestSequence) loading.value = false;
    }
}

function setNotesView(recoverable: boolean): void {
    if (recoverableView.value === recoverable) return;
    recoverableView.value = recoverable;
    draftGeneration += 1;
    draft.value = emptyDraft();
    savedDraft.value = { ...draft.value };
    editorOpen.value = false;
    pendingSelection.value = null;
    deleteConfirmation.value = false;
    void loadNotes(activeSearch.value);
}

function submitSearch(): void {
    const query = searchText.value.trim();
    void loadNotes(query);
}

function clearSearch(): void {
    searchText.value = "";
    void loadNotes();
}

async function saveNote(): Promise<void> {
    const generation = draftGeneration;
    const currentDraft = { ...draft.value };
    if (saveDisabled.value) return;
    if (!currentDraft.title.trim() || !currentDraft.body.trim()) {
        formError.value = t("workspaceNav.scratchpadPage.required");
        return;
    }

    let refs: ScratchpadNoteRef[];
    try {
        refs = parseRefs(currentDraft.refsText);
    } catch {
        formError.value = t("workspaceNav.scratchpadPage.refsInvalid");
        return;
    }

    saving.value = true;
    formError.value = "";
    saveNotice.value = "";
    deleteConfirmation.value = false;
    const body = {
        title: currentDraft.title.trim(),
        body: currentDraft.body,
        refs,
        ttlDays: currentDraft.ttlDays,
    };
    try {
        const saved = currentDraft.noteId
            ? await request<ScratchpadNote>(
                  `/scratchpad/notes/${encodeURIComponent(currentDraft.noteId)}`,
                  {
                      method: "PATCH",
                      body: JSON.stringify({ ...body, revision: currentDraft.revision }),
                  },
              )
            : await request<ScratchpadNote>("/scratchpad/notes", {
                  method: "POST",
                  body: JSON.stringify(body),
              });
        notes.value = [saved, ...notes.value.filter((note) => note.id !== saved.id)];
        if (generation === draftGeneration) {
            draft.value = draftFromNote(saved);
            savedDraft.value = { ...draft.value };
            saveNotice.value = t("workspaceNav.scratchpadPage.saved");
        }
    } catch (cause) {
        if (generation === draftGeneration) {
            formError.value = errorMessage("workspaceNav.scratchpadPage.saveFailed", cause);
        }
    } finally {
        saving.value = false;
    }
}

async function recoverNote(): Promise<void> {
    const noteId = draft.value.noteId;
    if (!noteId || deleting.value || saving.value) return;
    deleting.value = true;
    formError.value = "";
    try {
        const recovered = await request<ScratchpadNote>(
            `/scratchpad/notes/${encodeURIComponent(noteId)}/recover`,
            {
                method: "POST",
                body: JSON.stringify({ ttlDays: draft.value.ttlDays }),
            },
        );
        recoverableView.value = false;
        draftGeneration += 1;
        draft.value = draftFromNote(recovered);
        savedDraft.value = { ...draft.value };
        editorOpen.value = true;
        saveNotice.value = t("workspaceNav.scratchpadPage.recovered");
        await loadNotes(activeSearch.value);
    } catch (cause) {
        formError.value = errorMessage("workspaceNav.scratchpadPage.recoverFailed", cause);
    } finally {
        deleting.value = false;
    }
}

async function deleteNote(): Promise<void> {
    const noteId = draft.value.noteId;
    if (!noteId || deleting.value) return;
    if (!deleteConfirmation.value) {
        deleteConfirmation.value = true;
        return;
    }

    deleting.value = true;
    formError.value = "";
    try {
        await request<void>(`/scratchpad/notes/${encodeURIComponent(noteId)}`, {
            method: "DELETE",
        });
        notes.value = notes.value.filter((note) => note.id !== noteId);
        draftGeneration += 1;
        draft.value = emptyDraft();
        savedDraft.value = { ...draft.value };
        editorOpen.value = false;
        deleteConfirmation.value = false;
    } catch (cause) {
        formError.value = errorMessage("workspaceNav.scratchpadPage.deleteFailed", cause);
    } finally {
        deleting.value = false;
    }
}

onMounted(() => {
    void loadNotes();
});

onScopeDispose(() => {
    requestSequence += 1;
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
        <header class="flex flex-wrap items-start justify-between gap-4">
            <div class="min-w-0">
                <h1
                    :class="
                        compact ? 'text-lg font-semibold' : 'text-2xl font-semibold tracking-tight'
                    "
                >
                    {{ t("workspaceNav.scratchpadPage.title") }}
                </h1>
                <p v-if="!compact" class="mt-1 max-w-3xl text-sm text-muted-foreground">
                    {{ t("workspaceNav.scratchpadPage.description") }}
                </p>
            </div>
            <Button
                data-testid="scratchpad-new"
                :disabled="saving || deleting"
                @click="startNewNote"
            >
                <FilePlus2 class="mr-2 size-4" aria-hidden="true" />
                {{ t("workspaceNav.scratchpadPage.newNote") }}
            </Button>
        </header>

        <div class="flex flex-wrap items-center justify-between gap-3">
            <div class="flex gap-1 rounded-lg border p-1" role="tablist">
                <button
                    type="button"
                    role="tab"
                    :aria-selected="!recoverableView"
                    class="rounded-md px-3 py-1.5 text-xs font-medium transition-colors"
                    :class="
                        !recoverableView
                            ? 'bg-primary text-primary-foreground'
                            : 'text-muted-foreground hover:bg-muted'
                    "
                    data-testid="scratchpad-view-active"
                    @click="setNotesView(false)"
                >
                    {{ t("workspaceNav.scratchpadPage.activeView") }}
                </button>
                <button
                    type="button"
                    role="tab"
                    :aria-selected="recoverableView"
                    class="rounded-md px-3 py-1.5 text-xs font-medium transition-colors"
                    :class="
                        recoverableView
                            ? 'bg-primary text-primary-foreground'
                            : 'text-muted-foreground hover:bg-muted'
                    "
                    data-testid="scratchpad-view-recoverable"
                    @click="setNotesView(true)"
                >
                    {{ t("workspaceNav.scratchpadPage.recoverableView") }}
                </button>
            </div>
            <label class="flex cursor-pointer items-center gap-2 text-xs text-muted-foreground">
                <Checkbox
                    :model-value="preferringPanel"
                    :aria-label="t('workspaceNav.scratchpadPage.openInNewSessions')"
                    data-testid="scratchpad-prefer-panel"
                    @update:model-value="setPreferPanel"
                />
                {{ t("workspaceNav.scratchpadPage.openInNewSessions") }}
            </label>
        </div>

        <form
            class="flex flex-col gap-2 sm:flex-row sm:items-end"
            role="search"
            @submit.prevent="submitSearch"
        >
            <div class="min-w-0 flex-1">
                <label for="scratchpad-search" class="mb-1 block text-sm font-medium">
                    {{ t("workspaceNav.scratchpadPage.searchLabel") }}
                </label>
                <Input
                    id="scratchpad-search"
                    v-model="searchText"
                    :placeholder="t('workspaceNav.scratchpadPage.searchPlaceholder')"
                    data-testid="scratchpad-search"
                />
            </div>
            <Button type="submit" variant="outline" :disabled="loading">
                <Search class="mr-2 size-4" aria-hidden="true" />
                {{ t("workspaceNav.scratchpadPage.search") }}
            </Button>
            <Button
                v-if="activeSearch"
                type="button"
                variant="ghost"
                :disabled="loading"
                @click="clearSearch"
            >
                {{ t("workspaceNav.scratchpadPage.clearSearch") }}
            </Button>
        </form>

        <div
            class="grid min-h-0 gap-4 lg:flex-1 lg:grid-cols-[minmax(15rem,0.8fr)_minmax(0,1.2fr)]"
        >
            <aside class="flex min-h-64 min-w-0 flex-col rounded-xl border bg-card">
                <h2 class="border-b px-4 py-3 text-sm font-semibold">
                    {{ t("workspaceNav.scratchpadPage.notes") }}
                </h2>
                <p
                    v-if="loadError"
                    class="m-4 rounded-lg border border-destructive/40 p-3 text-sm text-destructive"
                    role="alert"
                >
                    {{ loadError }}
                </p>
                <p v-else-if="loading" class="p-4 text-sm text-muted-foreground" role="status">
                    {{ t("workspaceNav.scratchpadPage.loading") }}
                </p>
                <div v-else-if="notes.length" class="min-h-0 flex-1 overflow-y-auto p-2">
                    <button
                        v-for="note in notes"
                        :key="note.id"
                        type="button"
                        class="mb-1 flex w-full flex-col gap-1 rounded-lg border-l-2 px-3 py-3 text-left transition-colors hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring"
                        :class="
                            draft.noteId === note.id
                                ? 'border-l-primary bg-muted'
                                : 'border-l-transparent'
                        "
                        :aria-current="draft.noteId === note.id ? 'true' : undefined"
                        :disabled="saving || deleting"
                        :data-testid="`scratchpad-note-${note.id}`"
                        @click="selectNote(note)"
                    >
                        <span class="w-full truncate text-sm font-medium">
                            {{ note.title }}
                        </span>
                        <span class="line-clamp-2 w-full break-words text-xs text-muted-foreground">
                            {{ note.body }}
                        </span>
                        <span class="text-xs text-muted-foreground">
                            {{
                                t("workspaceNav.scratchpadPage.updated", {
                                    date: formattedDate(note.updatedAt),
                                })
                            }}
                        </span>
                        <span class="text-xs text-muted-foreground">
                            {{
                                recoverableView
                                    ? t("workspaceNav.scratchpadPage.recoveryWindow", {
                                          days: recoveryDaysLeft(note.expiresAt),
                                      })
                                    : t("workspaceNav.scratchpadPage.remainingDays", {
                                          days: daysLeft(note.expiresAt),
                                      })
                            }}
                        </span>
                    </button>
                </div>
                <div
                    v-else
                    class="flex flex-1 flex-col items-center justify-center gap-2 p-6 text-center"
                >
                    <NotebookPen class="size-8 text-muted-foreground" aria-hidden="true" />
                    <h3 class="text-sm font-medium">
                        {{
                            activeSearch
                                ? t("workspaceNav.scratchpadPage.noResultsTitle")
                                : t("workspaceNav.scratchpadPage.noNotesTitle")
                        }}
                    </h3>
                    <p class="max-w-xs text-sm text-muted-foreground">
                        {{
                            activeSearch
                                ? t("workspaceNav.scratchpadPage.noResultsBody")
                                : t("workspaceNav.scratchpadPage.noNotesBody")
                        }}
                    </p>
                </div>
            </aside>

            <form
                class="flex min-h-64 min-w-0 flex-col gap-4 rounded-xl border bg-card p-4 sm:p-5"
                data-testid="scratchpad-editor"
                @submit.prevent="saveNote"
            >
                <div
                    v-if="!editorOpen"
                    class="flex flex-1 flex-col items-center justify-center gap-3 p-6 text-center"
                >
                    <NotebookPen class="size-9 text-muted-foreground" aria-hidden="true" />
                    <p class="max-w-sm text-sm text-muted-foreground">
                        {{ t("workspaceNav.scratchpadPage.selectNote") }}
                    </p>
                </div>
                <template v-else>
                    <div
                        v-if="pendingSelection"
                        class="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-destructive/40 p-3"
                        role="alert"
                        data-testid="scratchpad-discard-confirmation"
                    >
                        <p class="text-sm">{{ t("workspaceNav.scratchpadPage.unsavedChanges") }}</p>
                        <div class="flex gap-2">
                            <Button type="button" variant="ghost" @click="keepEditing">
                                {{ t("workspaceNav.scratchpadPage.keepEditing") }}
                            </Button>
                            <Button type="button" variant="destructive" @click="discardAndSelect">
                                {{ t("workspaceNav.scratchpadPage.discardChanges") }}
                            </Button>
                        </div>
                    </div>
                    <div>
                        <label for="scratchpad-title" class="mb-1 block text-sm font-medium">
                            {{ t("workspaceNav.scratchpadPage.editorTitle") }}
                        </label>
                        <Input
                            id="scratchpad-title"
                            v-model="draft.title"
                            maxlength="200"
                            :placeholder="t('workspaceNav.scratchpadPage.editorTitlePlaceholder')"
                            :disabled="saving || deleting"
                            data-testid="scratchpad-title"
                            @update:model-value="formError = ''"
                        />
                    </div>
                    <div class="flex min-h-40 flex-1 flex-col">
                        <label for="scratchpad-body" class="mb-1 block text-sm font-medium">
                            {{ t("workspaceNav.scratchpadPage.body") }}
                        </label>
                        <Textarea
                            id="scratchpad-body"
                            v-model="draft.body"
                            maxlength="8000"
                            class="min-h-40 flex-1 resize-y"
                            :placeholder="t('workspaceNav.scratchpadPage.bodyPlaceholder')"
                            :disabled="saving || deleting"
                            data-testid="scratchpad-body"
                            @update:model-value="formError = ''"
                        />
                        <div class="mt-1 flex items-center justify-between gap-3 text-xs">
                            <span class="text-muted-foreground">
                                {{
                                    t("workspaceNav.scratchpadPage.characterCount", {
                                        count: bodyCharacterCount,
                                        limit: bodyCharacterLimit,
                                    })
                                }}
                            </span>
                            <span class="text-muted-foreground">
                                {{ t("workspaceNav.scratchpadPage.expiresHint") }}
                            </span>
                        </div>
                    </div>
                    <div>
                        <label for="scratchpad-ttl" class="mb-1 block text-sm font-medium">
                            {{ t("workspaceNav.scratchpadPage.ttlLabel") }}
                        </label>
                        <Select
                            :model-value="String(draft.ttlDays)"
                            :disabled="saving || deleting"
                            @update:model-value="
                                draft.ttlDays = Number($event);
                                formError = '';
                            "
                        >
                            <SelectTrigger
                                id="scratchpad-ttl"
                                class="w-full"
                                data-testid="scratchpad-ttl"
                            >
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem
                                    v-for="days in TTL_OPTIONS"
                                    :key="days"
                                    :value="String(days)"
                                >
                                    {{
                                        t("workspaceNav.scratchpadPage.ttlOption", {
                                            days,
                                        })
                                    }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                    </div>
                    <div>
                        <label for="scratchpad-refs" class="mb-1 block text-sm font-medium">
                            {{ t("workspaceNav.scratchpadPage.refs") }}
                        </label>
                        <Textarea
                            id="scratchpad-refs"
                            v-model="draft.refsText"
                            class="min-h-20 resize-y"
                            :placeholder="t('workspaceNav.scratchpadPage.refsPlaceholder')"
                            :disabled="saving || deleting"
                            data-testid="scratchpad-refs"
                            @update:model-value="formError = ''"
                        />
                        <p class="mt-1 text-xs text-muted-foreground">
                            {{ t("workspaceNav.scratchpadPage.refsHint") }}
                        </p>
                    </div>
                    <p
                        v-if="formError"
                        class="rounded-lg border border-destructive/40 px-3 py-2 text-sm text-destructive"
                        role="alert"
                    >
                        {{ formError }}
                    </p>
                    <p v-if="saveNotice" class="text-sm text-muted-foreground" role="status">
                        {{ saveNotice }}
                    </p>
                    <div class="flex flex-wrap items-center justify-between gap-3 border-t pt-4">
                        <div class="flex items-center gap-2">
                            <Button
                                v-if="recoverableView && draft.noteId"
                                type="button"
                                :disabled="saving || deleting"
                                data-testid="scratchpad-recover"
                                @click="recoverNote"
                            >
                                {{ t("workspaceNav.scratchpadPage.recover") }}
                            </Button>
                            <Button
                                v-if="!recoverableView"
                                type="submit"
                                :disabled="saveDisabled || deleting"
                                data-testid="scratchpad-save"
                            >
                                {{ saveLabel }}
                            </Button>
                            <Button
                                v-if="draft.noteId && !recoverableView"
                                type="button"
                                variant="destructive"
                                :disabled="saving || deleting"
                                data-testid="scratchpad-delete"
                                @click="deleteNote"
                            >
                                <Trash2 class="mr-2 size-4" aria-hidden="true" />
                                {{
                                    deleteConfirmation
                                        ? t("workspaceNav.scratchpadPage.confirmDelete")
                                        : t("workspaceNav.scratchpadPage.delete")
                                }}
                            </Button>
                            <Button
                                v-if="deleteConfirmation"
                                type="button"
                                variant="ghost"
                                :disabled="deleting"
                                @click="deleteConfirmation = false"
                            >
                                {{ t("workspaceNav.scratchpadPage.cancelDelete") }}
                            </Button>
                        </div>
                        <div v-if="activeNote" class="text-xs text-muted-foreground">
                            <p>
                                {{
                                    t("workspaceNav.scratchpadPage.updated", {
                                        date: formattedDate(activeNote.updatedAt),
                                    })
                                }}
                            </p>
                            <p>
                                {{
                                    recoverableView
                                        ? t("workspaceNav.scratchpadPage.recoveryWindow", {
                                              days: recoveryDaysLeft(activeNote.expiresAt),
                                          })
                                        : t("workspaceNav.scratchpadPage.remainingDays", {
                                              days: daysLeft(activeNote.expiresAt),
                                          })
                                }}
                            </p>
                        </div>
                    </div>
                </template>
            </form>
        </div>

        <AlertDialog
            :open="leavePromptOpen"
            @update:open="(value: boolean) => !value && keepEditingBeforeLeave()"
        >
            <AlertDialogContent data-testid="scratchpad-leave-confirm">
                <AlertDialogHeader>
                    <AlertDialogTitle>
                        {{ t("workspaceNav.scratchpadPage.title") }}
                    </AlertDialogTitle>
                    <AlertDialogDescription>
                        {{ t("workspaceNav.scratchpadPage.unsavedChanges") }}
                    </AlertDialogDescription>
                </AlertDialogHeader>
                <AlertDialogFooter>
                    <AlertDialogCancel
                        data-testid="scratchpad-leave-keep"
                        @click="keepEditingBeforeLeave"
                    >
                        {{ t("workspaceNav.scratchpadPage.keepEditing") }}
                    </AlertDialogCancel>
                    <Button
                        type="button"
                        variant="destructive"
                        data-testid="scratchpad-leave-discard"
                        @click="discardDraftAndLeave"
                    >
                        {{ t("workspaceNav.scratchpadPage.discardChanges") }}
                    </Button>
                </AlertDialogFooter>
            </AlertDialogContent>
        </AlertDialog>
    </section>
</template>
