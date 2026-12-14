<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { toast } from "vue-sonner";
import {
    api,
    ApiError,
    request,
    type AgentPrincipalUpdateBody,
    type AgentPrincipalUpdateView,
} from "../../composables/api";
import { presentCauseError, type ErrorPresentation } from "../../lib/errorMessages";
import { validateField } from "../../lib/formValidation";
import { formatDate } from "../../lib/dateFormat";
import { Button } from "../ui/button";
import { Textarea } from "../ui/textarea";
import ErrorBlock from "./AgentPrincipalDetailErrorBlock.vue";

/**
 * the persona editor and its append-only revision history.
 *
 * <p>Why a child component: the drawer is under the file-size ratchet, and persona history is a
 * self-contained read/write face. The child owns only its draft and revision list; the drawer
 * keeps the single group-save entry by calling the exposed {@link save}.</p>
 */
const props = withDefaults(
    defineProps<{
        principalId: string;
        templateName: string | null;
        systemPrompt?: string | null;
        editable?: boolean;
    }>(),
    {
        systemPrompt: null,
        editable: false,
    },
);

const emit = defineEmits<{
    changed: [systemPrompt: string | null];
}>();

interface PersonaRevisionView {
    revision: number;
    systemPrompt: string | null;
    createdAt: string;
    createdBy: string;
}

const t = useT();
const runtimeT = useRuntimeT();
const K = "agentPrincipalDetail." as const;
const PERSONA_MAX_LENGTH = 65_536;

const draft = ref("");
const baseline = ref("");
const saving = ref(false);
const error = ref<ErrorPresentation | null>(null);
const revisions = ref<PersonaRevisionView[]>([]);
const historyState = ref<"idle" | "loading" | "ready" | "error">("idle");
const restoring = ref<number | null>(null);
const currentRevision = computed(() => revisions.value[0]?.revision ?? null);
const validation = computed(() => validateField("principal.systemPrompt", draft.value));
const valid = computed(() => validation.value.valid);
const dirty = computed(() => draft.value !== baseline.value);
const saveBlocked = computed(() => !props.editable || !dirty.value || !valid.value || saving.value);

let alive = true;
onBeforeUnmount(() => {
    alive = false;
});

function base(): string {
    return `/agent-principals/${encodeURIComponent(props.principalId)}/persona`;
}

function personaError(cause: unknown, fallback: string): ErrorPresentation {
    const presentation = presentCauseError(runtimeT, cause, fallback);
    if (cause instanceof ApiError && cause.problem.code === "AGENT_PRINCIPAL_OWNER_MISMATCH") {
        return { ...presentation, copy: t(`${K}ownerMismatch`) };
    }
    return presentation;
}

async function loadRevisions(): Promise<void> {
    const principalId = props.principalId;
    if (!principalId) {
        revisions.value = [];
        historyState.value = "idle";
        return;
    }
    historyState.value = "loading";
    try {
        const rows = await request<PersonaRevisionView[]>(`${base()}/revisions`, {
            cache: "no-store",
        });
        if (!alive || props.principalId !== principalId) return;
        revisions.value = Array.isArray(rows)
            ? rows.filter(
                  (row) =>
                      typeof row?.revision === "number" &&
                      (row.systemPrompt === null || typeof row.systemPrompt === "string"),
              )
            : [];
        historyState.value = "ready";
    } catch {
        if (!alive || props.principalId !== principalId) return;
        revisions.value = [];
        historyState.value = "error";
    }
}

function resetDraft(): void {
    draft.value = props.systemPrompt ?? "";
    baseline.value = draft.value;
    error.value = null;
}

watch(
    () => props.principalId,
    () => {
        resetDraft();
        void loadRevisions();
    },
    { immediate: true },
);

watch(
    () => props.systemPrompt,
    () => {
        if (!dirty.value) {
            draft.value = props.systemPrompt ?? "";
            baseline.value = draft.value;
        }
    },
);

async function save(): Promise<void> {
    if (saveBlocked.value) return;
    const principalId = props.principalId;
    saving.value = true;
    error.value = null;
    try {
        const body: AgentPrincipalUpdateBody = {
            systemPrompt: draft.value.trim() === "" ? null : draft.value,
        };
        const view: AgentPrincipalUpdateView = await api.updateAgentPrincipal(principalId, body);
        if (!alive || props.principalId !== principalId) return;
        draft.value = view.systemPrompt ?? "";
        baseline.value = draft.value;
        emit("changed", view.systemPrompt);
        await loadRevisions();
        toast.success(t(`${K}personaSaved`));
    } catch (cause) {
        if (alive && props.principalId === principalId) {
            error.value = personaError(cause, t(`${K}saveFailed`));
        }
    } finally {
        saving.value = false;
    }
}

async function restore(target: PersonaRevisionView): Promise<void> {
    if (!props.editable || restoring.value !== null) return;
    const principalId = props.principalId;
    restoring.value = target.revision;
    error.value = null;
    try {
        await request<void>(`${base()}/revisions/${target.revision}/restore`, { method: "POST" });
        if (!alive || props.principalId !== principalId) return;
        draft.value = target.systemPrompt ?? "";
        baseline.value = draft.value;
        emit("changed", target.systemPrompt);
        await loadRevisions();
        toast.success(t(`${K}personaRestored`));
    } catch (cause) {
        if (alive && props.principalId === principalId) {
            error.value = personaError(cause, t(`${K}personaRestoreFailed`));
            toast.error(t(`${K}personaRestoreFailed`));
        }
    } finally {
        restoring.value = null;
    }
}

defineExpose({ dirty, valid, saving, save });
</script>

<template>
    <div class="space-y-1" data-testid="apd-persona" :data-dirty="dirty">
        <p class="text-sm font-medium text-muted-foreground">
            {{ t(`${K}sectionPersona`) }}
        </p>
        <p class="text-sm">
            {{ templateName || t(`${K}personaFallback`) }}
        </p>
        <Textarea
            v-if="editable"
            v-model="draft"
            data-form-field="principal.systemPrompt"
            data-testid="apd-persona-input"
            rows="6"
            :maxlength="PERSONA_MAX_LENGTH"
            :disabled="saving"
            :placeholder="t(`${K}personaPlaceholder`)"
        />
        <p
            v-if="!valid"
            class="text-xs text-destructive"
            role="alert"
            data-testid="apd-persona-too-long"
        >
            {{ t(`${K}personaTooLong`, { max: PERSONA_MAX_LENGTH }) }}
        </p>
        <span
            v-if="editable && dirty"
            class="text-xs text-amber-600 dark:text-amber-400"
            data-testid="apd-persona-unsaved"
        >
            {{ t(`${K}unsaved`) }}
        </span>
        <div v-if="error" class="space-y-2">
            <ErrorBlock :presentation="error" testid="apd-persona-error" />
            <Button
                v-if="editable"
                type="button"
                variant="outline"
                size="sm"
                data-testid="apd-persona-retry"
                :disabled="saving"
                @click="save"
            >
                {{ t(`${K}retry`) }}
            </Button>
        </div>
        <p class="text-xs leading-5 text-muted-foreground">
            {{ editable ? t(`${K}personaEditHint`) : t(`${K}personaFrozenNote`) }}
        </p>
        <p
            v-if="currentRevision !== null"
            class="text-xs text-muted-foreground"
            data-testid="apd-persona-revision"
        >
            {{ t(`${K}personaRevision`, { revision: currentRevision }) }}
        </p>
        <details
            v-if="historyState !== 'idle'"
            class="rounded-md border border-border/70 px-3 py-2"
            data-testid="apd-persona-history"
        >
            <summary class="cursor-pointer text-xs font-medium">
                {{ t(`${K}personaHistory`) }}
            </summary>
            <p v-if="historyState === 'loading'" class="mt-2 text-xs text-muted-foreground">
                {{ t(`${K}personaHistoryLoading`) }}
            </p>
            <p
                v-else-if="historyState === 'error'"
                class="mt-2 text-xs text-destructive"
                data-testid="apd-persona-history-error"
            >
                {{ t(`${K}personaHistoryLoadFailed`) }}
            </p>
            <p v-else-if="revisions.length === 0" class="mt-2 text-xs text-muted-foreground">
                {{ t(`${K}personaHistoryEmpty`) }}
            </p>
            <ul v-else class="mt-2 space-y-2">
                <li
                    v-for="revision in revisions"
                    :key="revision.revision"
                    class="flex items-start justify-between gap-3 border-t border-border/50 pt-2 first:border-t-0 first:pt-0"
                    :data-testid="`apd-persona-revision-${revision.revision}`"
                >
                    <div class="min-w-0 space-y-1">
                        <p class="text-xs font-medium">
                            {{ t(`${K}personaRevision`, { revision: revision.revision }) }}
                            <span class="font-normal text-muted-foreground">
                                · {{ formatDate(revision.createdAt) }}
                            </span>
                        </p>
                        <p
                            class="max-h-16 overflow-hidden whitespace-pre-wrap break-words text-xs text-muted-foreground"
                        >
                            {{ revision.systemPrompt || t(`${K}personaFallback`) }}
                        </p>
                    </div>
                    <Button
                        v-if="editable && revision.revision !== currentRevision"
                        type="button"
                        variant="outline"
                        size="sm"
                        class="shrink-0"
                        :data-testid="`apd-persona-restore-${revision.revision}`"
                        :disabled="restoring !== null"
                        @click="restore(revision)"
                    >
                        {{ t(`${K}personaRestore`) }}
                    </Button>
                </li>
            </ul>
        </details>
    </div>
</template>
