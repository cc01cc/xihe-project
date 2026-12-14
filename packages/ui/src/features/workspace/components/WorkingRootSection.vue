<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { toast } from "vue-sonner";
import { api } from "@/composables/api";
import type { ApiRunWorkingRoot, ApiSession, ApiWorkspaceRoot } from "@/composables/api";
import { useAuthStore } from "@/stores/auth";
import { useSessionStore } from "@/stores/session";
import { presentCauseError } from "@/lib/errorMessages";

const props = defineProps<{
    sessionId: string | null;
    /** Frozen Run projection; read-only and never recomputed from session state. */
    runSnapshot?: ApiRunWorkingRoot | null;
}>();

const t = useT();
const runtimeT = useRuntimeT();
const auth = useAuthStore();
const sessionStore = useSessionStore();

const detail = ref<ApiSession | null>(null);
const latestRunSnapshot = ref<ApiRunWorkingRoot | null>(null);
const latestRunId = ref<string | null>(null);
const loading = ref(false);
const saving = ref(false);
const remappingDefault = ref(false);
const error = ref("");
let detailGeneration = 0;
let runSnapshotGeneration = 0;

const workspaceRoots = computed<ApiWorkspaceRoot[]>(() => {
    const roots = auth.workspace?.roots ?? [];
    return [...roots].sort((left, right) => left.position - right.position);
});
const defaultRootId = computed(() => auth.workspace?.defaultWorkingRootId ?? null);
const defaultRoot = computed(
    () => workspaceRoots.value.find((root) => root.id === defaultRootId.value) ?? null,
);
const sessionOverrideRootId = computed(() => {
    // The detail projection is authoritative even when it says "inherit" (null).
    // Falling through to a stale list row would resurrect a cleared override.
    if (detail.value) return detail.value.workingRootId ?? null;
    return sessionStore.currentSession?.workingRootId ?? null;
});
const effectiveRootId = computed(() => {
    if (detail.value && detail.value.effectiveWorkingRootId !== undefined) {
        return detail.value.effectiveWorkingRootId;
    }
    return sessionOverrideRootId.value ?? defaultRootId.value;
});
const effectiveSource = computed(() => {
    if (detail.value && detail.value.workingRootSource !== undefined) {
        return detail.value.workingRootSource;
    }
    return sessionOverrideRootId.value
        ? "session_override"
        : defaultRootId.value
          ? "workspace_default"
          : null;
});
const effectiveRoot = computed(
    () => workspaceRoots.value.find((root) => root.id === effectiveRootId.value) ?? null,
);
const rootBlockReason = computed<"no-roots" | "no-default" | "default-missing" | null>(() => {
    if (workspaceRoots.value.length === 0) return "no-roots";
    if (!defaultRootId.value) return "no-default";
    if (!defaultRoot.value) return "default-missing";
    return null;
});
const blockedReason = computed(() => {
    switch (rootBlockReason.value) {
        case "no-roots":
            return t("sessionSettings.workingRootBlockedNoRoots");
        case "no-default":
            return t("sessionSettings.workingRootBlockedNoDefault");
        case "default-missing":
            return t("sessionSettings.workingRootBlockedDefaultMissing");
        default:
            return "";
    }
});
const canEdit = computed(() => auth.canWriteWorkspace && !rootBlockReason.value);
const canRebindDefault = computed(
    () => auth.workspace?.workspaceRole === "OWNER" && workspaceRoots.value.length > 0,
);

function rootLabel(root: ApiWorkspaceRoot | null | undefined): string {
    if (!root) return t("sessionSettings.workingRootMissing");
    return (
        root.alias ||
        root.path ||
        t("sessionSettings.workingRootAliasFallback", { position: root.position + 1 })
    );
}

function rootForId(rootId: string | null | undefined): ApiWorkspaceRoot | null {
    if (!rootId) return null;
    return workspaceRoots.value.find((root) => root.id === rootId) ?? null;
}

const effectiveRunSnapshot = computed(() => props.runSnapshot ?? latestRunSnapshot.value);
const runRootLabel = computed(() =>
    effectiveRunSnapshot.value
        ? effectiveRunSnapshot.value.alias ||
          rootLabel(rootForId(effectiveRunSnapshot.value.rootId))
        : "",
);

async function loadDetail(): Promise<void> {
    const generation = ++detailGeneration;
    detail.value = null;
    error.value = "";
    if (!props.sessionId) return;
    loading.value = true;
    try {
        const session = await api.getSession(props.sessionId);
        if (generation !== detailGeneration) return;
        detail.value = session;
    } catch (cause) {
        if (generation !== detailGeneration) return;
        error.value = presentCauseError(
            runtimeT,
            cause,
            t("sessionSettings.workingRootReadFailed"),
        ).copy;
    } finally {
        if (generation === detailGeneration) loading.value = false;
    }
}

/**
 * The session settings surface shows the latest Run snapshot as a read-only
 * projection. It is advisory: a missing CP projection or a failed read must not
 * block the default/override controls.
 */
async function loadLatestRunSnapshot(sessionId: string | null): Promise<void> {
    const generation = ++runSnapshotGeneration;
    latestRunSnapshot.value = null;
    latestRunId.value = null;
    if (!sessionId) return;
    try {
        const runs = await api.listSessionRuns(sessionId, { page: 0, size: 1 });
        const latest = runs.runs[0];
        if (!latest) return;
        const status = await api.getChatRunStatus(latest.runId);
        if (generation !== runSnapshotGeneration) return;
        latestRunId.value = latest.runId;
        latestRunSnapshot.value = status.workingRoot ?? null;
    } catch {
        if (generation !== runSnapshotGeneration) return;
        latestRunSnapshot.value = null;
    }
}

watch(
    () => props.sessionId,
    (sessionId) => {
        void loadDetail();
        void loadLatestRunSnapshot(sessionId);
    },
    { immediate: true },
);

async function persist(patch: { workingRootId?: string | null; clearWorkingRoot?: boolean }) {
    if (!props.sessionId || saving.value) return;
    saving.value = true;
    error.value = "";
    try {
        const updated = await api.updateSession(props.sessionId, patch);
        detail.value = updated;
        sessionStore.applySessionRecord(updated);
        toast.success(t("sessionSettings.workingRootSaved"));
    } catch (cause) {
        error.value = presentCauseError(
            runtimeT,
            cause,
            t("sessionSettings.workingRootSaveFailed"),
        ).copy;
    } finally {
        saving.value = false;
    }
}

function useOverride(rootId: string): void {
    if (!canEdit.value || sessionOverrideRootId.value === rootId) return;
    void persist({ workingRootId: rootId });
}

function inheritDefault(): void {
    if (!canEdit.value || sessionOverrideRootId.value === null) return;
    void persist({ clearWorkingRoot: true });
}

async function rebindDefault(rootId: string): Promise<void> {
    if (!canRebindDefault.value || remappingDefault.value) return;
    const workspaceId = auth.workspace?.id;
    if (!workspaceId) return;
    remappingDefault.value = true;
    error.value = "";
    try {
        await api.updateWorkspace(workspaceId, { defaultWorkingRootId: rootId });
        await auth.refreshWorkspace();
        toast.success(t("sessionSettings.workingRootDefaultSaved"));
        await loadDetail();
    } catch (cause) {
        error.value = presentCauseError(
            runtimeT,
            cause,
            t("sessionSettings.workingRootDefaultSaveFailed"),
        ).copy;
    } finally {
        remappingDefault.value = false;
    }
}
</script>

<template>
    <section class="space-y-3 px-3 py-2" data-testid="working-root-section">
        <p class="text-muted-foreground" data-testid="working-root-description">
            {{ t("sessionSettings.workingRootDescription") }}
        </p>
        <p v-if="loading" class="text-muted-foreground" data-testid="working-root-loading">
            {{ t("sessionSettings.workingRootLoading") }}
        </p>
        <p v-else-if="error" class="text-destructive" data-testid="working-root-error">
            {{ error }}
        </p>
        <p
            v-if="blockedReason"
            class="rounded-md border border-destructive/40 bg-background px-2 py-1.5 text-destructive"
            data-testid="working-root-blocked"
            role="alert"
        >
            {{ blockedReason }}
        </p>

        <dl class="space-y-1">
            <div class="flex items-start justify-between gap-2">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("sessionSettings.workingRootDefaultLabel") }}
                </dt>
                <dd
                    class="min-w-0 break-all text-right"
                    data-testid="working-root-default"
                    :data-root-id="defaultRoot?.id ?? ''"
                >
                    {{ rootLabel(defaultRoot) }}
                </dd>
            </div>
            <div class="flex items-start justify-between gap-2">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("sessionSettings.workingRootSessionLabel") }}
                </dt>
                <dd
                    class="min-w-0 break-all text-right"
                    data-testid="working-root-session"
                    :data-source="sessionOverrideRootId ? 'session_override' : 'workspace_default'"
                >
                    {{
                        sessionOverrideRootId
                            ? rootLabel(rootForId(sessionOverrideRootId))
                            : t("sessionSettings.workingRootInherited")
                    }}
                </dd>
            </div>
            <div class="flex items-start justify-between gap-2">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("sessionSettings.workingRootEffectiveLabel") }}
                </dt>
                <dd
                    class="min-w-0 break-all text-right"
                    data-testid="working-root-effective"
                    :data-root-id="effectiveRootId ?? ''"
                    :data-source="effectiveSource ?? ''"
                >
                    {{ rootLabel(effectiveRoot) }}
                </dd>
            </div>
        </dl>
        <p class="text-muted-foreground" data-testid="working-root-next-run">
            {{ t("sessionSettings.workingRootAffectsNextRun") }}
        </p>

        <div
            v-if="effectiveRunSnapshot"
            class="rounded-md border border-border/70 bg-muted/30 px-2 py-1.5"
            data-testid="working-root-run-snapshot"
            :data-root-id="effectiveRunSnapshot.rootId"
            :data-source="effectiveRunSnapshot.source"
            :data-run-id="latestRunId ?? undefined"
            :data-readonly="true"
        >
            <div class="flex items-center justify-between gap-2">
                <p class="font-medium text-foreground">
                    {{ t("sessionSettings.workingRootRunSnapshotLabel") }}
                </p>
                <span class="rounded border border-border px-1 text-[10px] text-muted-foreground">
                    {{ t("sessionSettings.workingRootRunSnapshotReadOnly") }}
                </span>
            </div>
            <p class="mt-1 break-all" data-testid="working-root-run-snapshot-root">
                {{ runRootLabel }}
            </p>
            <p class="text-muted-foreground" data-testid="working-root-run-snapshot-source">
                {{
                    t("sessionSettings.workingRootRunSnapshotSource", {
                        source: effectiveRunSnapshot.source,
                    })
                }}
            </p>
            <p
                v-if="effectiveRunSnapshot.resolvedAt"
                class="break-all text-muted-foreground"
                data-testid="working-root-run-snapshot-resolved-at"
            >
                {{
                    t("sessionSettings.workingRootRunSnapshotResolvedAt", {
                        at: effectiveRunSnapshot.resolvedAt,
                    })
                }}
            </p>
        </div>

        <ul class="space-y-1" data-testid="working-root-options">
            <li
                v-for="root in workspaceRoots"
                :key="root.id"
                class="rounded-md border px-2 py-1.5"
                :class="
                    root.id === effectiveRootId
                        ? 'border-primary/50 bg-primary/5'
                        : 'border-border/70'
                "
                :data-testid="`working-root-option-${root.id}`"
                :data-default="root.id === defaultRootId"
                :data-session-override="root.id === sessionOverrideRootId"
                :data-access="root.access"
            >
                <div class="flex min-w-0 items-center gap-1">
                    <span class="min-w-0 flex-1 truncate font-medium">{{ rootLabel(root) }}</span>
                    <span
                        v-if="root.id === defaultRootId"
                        data-testid="working-root-option-default-badge"
                        class="shrink-0 rounded border border-primary/40 bg-primary/10 px-1 text-[10px] text-primary"
                        >{{ t("sessionSettings.workingRootDefaultBadge") }}</span
                    >
                    <span
                        v-if="root.id === sessionOverrideRootId"
                        data-testid="working-root-option-override-badge"
                        class="shrink-0 rounded border border-amber-500/40 bg-amber-500/10 px-1 text-[10px] text-amber-800 dark:text-amber-300"
                        >{{ t("sessionSettings.workingRootOverrideBadge") }}</span
                    >
                    <span
                        v-if="effectiveRunSnapshot?.rootId === root.id"
                        data-testid="working-root-option-run-badge"
                        class="shrink-0 rounded border border-border px-1 text-[10px] text-muted-foreground"
                        >{{ t("sessionSettings.workingRootRunSnapshotBadge") }}</span
                    >
                    <span
                        class="shrink-0 rounded border border-border px-1 text-[10px] text-muted-foreground"
                        data-testid="working-root-option-access"
                        >{{
                            root.access === "read"
                                ? t("sessionSettings.workingRootAccessRead")
                                : t("sessionSettings.workingRootAccessWrite")
                        }}</span
                    >
                </div>
                <div class="mt-1 flex flex-wrap items-center gap-1">
                    <button
                        type="button"
                        class="rounded border px-1.5 py-0.5 text-xs font-medium text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-50"
                        :disabled="!canEdit || saving || root.id === sessionOverrideRootId"
                        :data-testid="`working-root-use-${root.id}`"
                        @click="useOverride(root.id)"
                    >
                        {{ t("sessionSettings.workingRootUse") }}
                    </button>
                    <button
                        v-if="canRebindDefault && root.id !== defaultRootId"
                        type="button"
                        class="rounded border px-1.5 py-0.5 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-50"
                        :disabled="remappingDefault"
                        :data-testid="`working-root-set-default-${root.id}`"
                        @click="() => void rebindDefault(root.id)"
                    >
                        {{ t("sessionSettings.workingRootSetDefault") }}
                    </button>
                </div>
            </li>
        </ul>

        <button
            type="button"
            class="rounded border px-2 py-1 text-xs font-medium text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-50"
            :disabled="!canEdit || saving || sessionOverrideRootId === null"
            data-testid="working-root-inherit"
            @click="inheritDefault"
        >
            {{ t("sessionSettings.workingRootInherit") }}
        </button>
    </section>
</template>
