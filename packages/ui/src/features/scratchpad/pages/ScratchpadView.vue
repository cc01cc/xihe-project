<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import { FilePlus2, NotebookPen, Search, Trash2 } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import { Textarea } from "../../../components/ui/textarea";
import { request, workspaceHeaders } from "../../../composables/api";
import { presentCauseError } from "../../../lib/errorMessages";
import type { components } from "../../../types/generated/openapi";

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
}

const REF_KINDS = new Set<NoteRefKind>(["task", "decision", "run", "session"]);

const route = useRoute();
const router = useRouter();
const { locale, t } = useI18n();
const routeWorkspaceId = computed(() => String(route.params.workspaceId ?? ""));
const workspaceId = computed(() =>
    activeWorkspaceId.value || routeWorkspaceId.value,
);
const notes = ref<ScratchpadNote[]>([]);
const searchText = ref("");
const activeSearch = ref("");
const draft = ref<NoteDraft>(emptyDraft());
const savedDraft = ref<NoteDraft>(emptyDraft());
const editorOpen = ref(false);
const pendingSelection = ref<ScratchpadNote | "new" | null>(null);
const pendingWorkspaceId = ref<string | null>(null);
const activeWorkspaceId = ref("");
const loading = ref(false);
const saving = ref(false);
const deleting = ref(false);
const deleteConfirmation = ref(false);
const loadError = ref("");
const formError = ref("");
const saveNotice = ref("");
let requestSequence = 0;
let draftGeneration = 0;
let suppressRouteActivationFor: string | null = null;

const saveLabel = computed(() =>
    saving.value ? t("workspaceNav.scratchpadPage.saving") : t("workspaceNav.scratchpadPage.save"),
);
const saveDisabled = computed(() => saving.value || deleting.value);
const activeNote = computed(() =>
    draft.value.noteId ? notes.value.find((note) => note.id === draft.value.noteId) : undefined,
);
const hasUnsavedChanges = computed(
    () =>
        draft.value.noteId !== savedDraft.value.noteId ||
        draft.value.title !== savedDraft.value.title ||
        draft.value.body !== savedDraft.value.body ||
        draft.value.refsText !== savedDraft.value.refsText,
);

function emptyDraft(): NoteDraft {
    return { noteId: null, revision: null, title: "", body: "", refsText: "" };
}

function draftFromNote(note: ScratchpadNote): NoteDraft {
    return {
        noteId: note.id,
        revision: note.revision,
        title: note.title,
        body: note.body,
        refsText: note.refs.map((reference) => `${reference.kind}:${reference.id}`).join("\n"),
    };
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
    pendingWorkspaceId.value = null;
    draft.value = draftFromNote(note);
    savedDraft.value = { ...draft.value };
    editorOpen.value = true;
    formError.value = "";
    saveNotice.value = "";
    deleteConfirmation.value = false;
}

function startNewNote(): void {
    if (saving.value || deleting.value) return;
    if (hasUnsavedChanges.value) {
        pendingSelection.value = "new";
        return;
    }
    applyNewNote();
}

function applyNewNote(): void {
    draftGeneration += 1;
    pendingWorkspaceId.value = null;
    draft.value = emptyDraft();
    savedDraft.value = { ...draft.value };
    editorOpen.value = true;
    formError.value = "";
    saveNotice.value = "";
    deleteConfirmation.value = false;
}

function keepEditing(): void {
    pendingSelection.value = null;
    if (pendingWorkspaceId.value !== null) {
        const current = activeWorkspaceId.value;
        pendingWorkspaceId.value = null;
        if (routeWorkspaceId.value === current) return;
        // The route still points at the rejected workspace. Let this one
        // navigation event return to the editor's workspace without re-arming
        // the same confirmation in the route watcher.
        suppressRouteActivationFor = current;
        void router.replace(`/workbench/${encodeURIComponent(current)}/scratchpad`);
    }
}

function discardAndSelect(): void {
    const nextWorkspace = pendingWorkspaceId.value;
    const next = pendingSelection.value;
    pendingSelection.value = null;
    pendingWorkspaceId.value = null;
    if (nextWorkspace !== null) {
        activateWorkspace(nextWorkspace);
        navigateToWorkspace(nextWorkspace);
    } else if (next === "new") {
        applyNewNote();
    } else if (next) {
        applyNoteSelection(next);
    }
}

function activateWorkspace(nextWorkspaceId: string): void {
    activeWorkspaceId.value = nextWorkspaceId;
    draftGeneration += 1;
    draft.value = emptyDraft();
    savedDraft.value = { ...draft.value };
    editorOpen.value = false;
    pendingSelection.value = null;
    searchText.value = "";
    activeSearch.value = "";
    deleteConfirmation.value = false;
    void loadNotes();
}

function navigateToWorkspace(nextWorkspaceId: string): void {
    void router.push(`/workbench/${encodeURIComponent(nextWorkspaceId)}/scratchpad`);
}

async function loadNotes(query = ""): Promise<void> {
    const currentWorkspaceId = workspaceId.value;
    if (!currentWorkspaceId) {
        notes.value = [];
        loadError.value = "";
        return;
    }
    const sequence = ++requestSequence;
    const generation = draftGeneration;
    loading.value = true;
    loadError.value = "";
    activeSearch.value = query;
    try {
        const path = query
            ? `/scratchpad/search?${new URLSearchParams({ q: query }).toString()}`
            : "/scratchpad";
        const response = await request<ScratchpadNoteList>(path, {
            headers: workspaceHeaders(currentWorkspaceId),
        });
        if (sequence !== requestSequence || workspaceId.value !== currentWorkspaceId) return;
        notes.value = response.notes;
        if (generation === draftGeneration && !editorOpen.value && response.notes[0]) {
            draft.value = draftFromNote(response.notes[0]);
            savedDraft.value = { ...draft.value };
            editorOpen.value = true;
        }
    } catch (cause) {
        if (sequence === requestSequence && workspaceId.value === currentWorkspaceId) {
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

function submitSearch(): void {
    const query = searchText.value.trim();
    void loadNotes(query);
}

function clearSearch(): void {
    searchText.value = "";
    void loadNotes();
}

async function saveNote(): Promise<void> {
    const currentWorkspaceId = workspaceId.value;
    const generation = draftGeneration;
    const currentDraft = { ...draft.value };
    if (!currentWorkspaceId || saveDisabled.value) return;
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
    };
    try {
        const saved = currentDraft.noteId
            ? await request<ScratchpadNote>(
                  `/scratchpad/${encodeURIComponent(currentDraft.noteId)}`,
                  {
                      method: "PATCH",
                      headers: workspaceHeaders(currentWorkspaceId),
                      body: JSON.stringify({ ...body, revision: currentDraft.revision }),
                  },
              )
            : await request<ScratchpadNote>("/scratchpad", {
                  method: "POST",
                  headers: workspaceHeaders(currentWorkspaceId),
                  body: JSON.stringify(body),
              });
        if (workspaceId.value !== currentWorkspaceId) return;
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

async function deleteNote(): Promise<void> {
    const noteId = draft.value.noteId;
    const currentWorkspaceId = workspaceId.value;
    if (!noteId || !currentWorkspaceId || deleting.value) return;
    if (!deleteConfirmation.value) {
        deleteConfirmation.value = true;
        return;
    }

    deleting.value = true;
    formError.value = "";
    try {
        await request<void>(`/scratchpad/${encodeURIComponent(noteId)}`, {
            method: "DELETE",
            headers: workspaceHeaders(currentWorkspaceId),
        });
        if (workspaceId.value !== currentWorkspaceId) return;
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

watch(
    routeWorkspaceId,
    (nextWorkspaceId, previousWorkspaceId) => {
        if (suppressRouteActivationFor === nextWorkspaceId) {
            suppressRouteActivationFor = null;
            return;
        }
        if (pendingWorkspaceId.value === nextWorkspaceId) {
            return;
        }
        if (!previousWorkspaceId) {
            activeWorkspaceId.value = nextWorkspaceId;
            activateWorkspace(nextWorkspaceId);
            return;
        }
        if (hasUnsavedChanges.value) {
            pendingSelection.value = null;
            pendingWorkspaceId.value = nextWorkspaceId;
            return;
        }
        activateWorkspace(nextWorkspaceId);
    },
    { immediate: true },
);

onScopeDispose(() => {
    requestSequence += 1;
});
</script>

<template>
    <section
        class="flex min-h-0 flex-1 flex-col gap-5 overflow-y-auto p-4 sm:p-6"
        data-testid="scratchpad-page"
    >
        <header class="flex flex-wrap items-start justify-between gap-4">
            <div class="min-w-0">
                <h1 class="text-2xl font-semibold tracking-tight">
                    {{ t("workspaceNav.scratchpadPage.title") }}
                </h1>
                <p class="mt-1 max-w-3xl text-sm text-muted-foreground">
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
                        v-if="pendingSelection || pendingWorkspaceId"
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
                                type="submit"
                                :disabled="saveDisabled || deleting"
                                data-testid="scratchpad-save"
                            >
                                {{ saveLabel }}
                            </Button>
                            <Button
                                v-if="draft.noteId"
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
                                    t("workspaceNav.scratchpadPage.expires", {
                                        date: formattedDate(activeNote.expiresAt),
                                    })
                                }}
                            </p>
                        </div>
                    </div>
                </template>
            </form>
        </div>
    </section>
</template>
