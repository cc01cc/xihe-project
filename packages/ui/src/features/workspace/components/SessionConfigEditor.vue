<script setup lang="ts">
/**
 * The editable half of the Session configuration surface.
 *
 * The read-only source summary stays in `SessionContextPanel.vue`. This component adds
 * the actual editor: every row CP marks `session_surface`, with its desired/effective
 * values, source layer, clamp reason, declared range and `boundsRevision`.
 *
 * Facts, not guesses:
 * - the snapshot decides which keys exist and what the effective/desired values are;
 * - `/config/{domain}/meta?layer=instance` decides `overridable` and declared bounds;
 * - CP's PATCH decides whether a value is legal; the UI never invents an effective range.
 *
 * "Reset to inherited" calls `DELETE /sessions/{id}/config/{key}`. It carries the
 * current digest and returns the freshly rendered snapshot, so a conflict keeps the draft.
 */
import { computed, reactive, ref, watch } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { toast } from "vue-sonner";
import { request } from "@/composables/api";
import { presentCauseError } from "@/lib/errorMessages";
import {
    buildSessionConfigRows,
    changedDrafts,
    configMetaDomains,
    draftTestId,
    effectiveRangeText,
    effectiveSourcesText,
    filterRows,
    isConfigMetaUnreadable,
    isSessionConfigConflict,
    runtimeSessionConfigValues,
    resetTestId,
    rowTestId,
    rowFieldTestId,
    sessionConfigProblemCode,
    type SessionConfigEditorMeta,
    type SessionConfigFilter,
    type SessionConfigGroupId,
    type SessionConfigKeyMeta,
    type SessionConfigRow,
    type SessionConfigSnapshotView,
    wireValueFor,
} from "@/lib/sessionConfigEditor";
import { Button } from "@/components/ui/button";
import { Textarea } from "@/components/ui/textarea";

const props = defineProps<{
    sessionId: string | null;
    snapshot: SessionConfigSnapshotView | null;
    loading?: boolean;
}>();

const emit = defineEmits<{
    saved: [snapshot: SessionConfigSnapshotView];
}>();

const t = useT();
const runtimeT = useRuntimeT();

const meta = ref<SessionConfigEditorMeta>({ keys: {} });
const metaLoading = ref(false);
const metaError = ref("");
const drafts = reactive<Record<string, string>>({});
const filter = ref<SessionConfigFilter>("all");
const saving = ref(false);
const saveError = ref("");
const conflict = ref(false);
const rowError = ref("");
const rowErrorKey = ref("");
const resettingKey = ref("");

const GROUP_LABEL_KEYS: Record<SessionConfigGroupId, string> = {
    model: "sessionSettings.configSnapshotGroupModel",
    agent: "sessionSettings.configSnapshotGroupPermissions",
    other: "sessionSettings.configSnapshotGroupOther",
};

const SOURCE_LABEL_KEYS: Record<string, string> = {
    instance: "sessionSettings.configSnapshotSourceInstance",
    user: "sessionSettings.configSnapshotSourceUser",
    "workspace-default": "sessionSettings.configSnapshotSourceWorkspaceDefault",
    workspace: "sessionSettings.configSnapshotSourceWorkspace",
    default: "sessionSettings.configSnapshotSourceDefault",
    env: "sessionSettings.configSnapshotSourceEnv",
    inherited: "sessionSettings.configSnapshotSourceInherited",
    session: "sessionSettings.configSnapshotSourceSession",
};

function sourceLabel(src: string): string {
    const key = SOURCE_LABEL_KEYS[src];
    return key ? runtimeT(key) : src;
}

function guardrailReasonLabel(reason: string): string {
    switch (reason) {
        case "meta-unavailable":
            return t("sessionSettings.guardrailMetaUnavailable");
        case "INSTANCE_ONLY":
            return t("sessionSettings.guardrailInstanceOnly");
        case "ENV_LOCKED":
            return t("sessionSettings.guardrailEnvLocked");
        case "ADMIN_LOCKED":
            return t("sessionSettings.guardrailAdminLocked");
        default:
            return reason;
    }
}

/**
 * Snapshot keys are `domain.leaf`; meta is requested per domain, then merged into the
 * fully qualified key the snapshot uses. Never assume one domain is the whole surface.
 */
async function loadMeta(sessionId: string | null): Promise<void> {
    meta.value = { keys: {} };
    metaError.value = "";
    if (!sessionId || !props.snapshot) return;
    // Only ask domains that actually declare UI metadata. The snapshot can contain
    // session-surface keys from domains without a meta endpoint (e.g. `mcp`), and a blind
    // request there answers 400 INVALID_DOMAIN. Unknown domains stay read-only instead.
    const domains = configMetaDomains(
        Object.keys(runtimeSessionConfigValues(props.snapshot.values)),
    );
    if (domains.length === 0) return;
    metaLoading.value = true;
    try {
        const responses = await Promise.all(
            domains.map(async (domain) => {
                try {
                    const body = await request<{ keys?: SessionConfigKeyMeta[] }>(
                        `/config/${domain}/meta?layer=instance`,
                    );
                    return body.keys ?? [];
                } catch (cause) {
                    // A user who can read the session but not instance config keeps read-only
                    // rows. Anything else is a real failure, not a silent empty domain.
                    if (!isConfigMetaUnreadable(cause)) {
                        metaError.value = presentCauseError(
                            widenTranslate(t),
                            cause,
                            t("sessionSettings.configSnapshotReadFailed"),
                        ).copy;
                    }
                    return [];
                }
            }),
        );
        const keys: Record<string, SessionConfigKeyMeta> = {};
        for (const items of responses) {
            for (const item of items) keys[item.key] = item;
        }
        meta.value = { keys };
    } finally {
        metaLoading.value = false;
    }
}

const rows = computed<SessionConfigRow[]>(() =>
    props.snapshot ? buildSessionConfigRows(props.snapshot.values, meta.value) : [],
);

const visibleRows = computed(() => filterRows(rows.value, filter.value));

const groupedRows = computed(() => {
    const groups = new Map<SessionConfigGroupId, SessionConfigRow[]>();
    for (const row of visibleRows.value) {
        const list = groups.get(row.group) ?? [];
        list.push(row);
        groups.set(row.group, list);
    }
    return [...groups.entries()]
        .sort(([left], [right]) => {
            const order = ["model", "agent", "other"];
            return order.indexOf(left) - order.indexOf(right);
        })
        .map(([id, items]) => ({ id, label: runtimeT(GROUP_LABEL_KEYS[id]), items }));
});

const modifiedCount = computed(
    () => rows.value.filter((row) => row.value.src === "session").length,
);
const clampedCount = computed(() => rows.value.filter((row) => row.value.clamped).length);

/** Seed drafts whenever a fresh snapshot arrives, but never clobber an in-progress edit. */
function seedDrafts(snapshot: SessionConfigSnapshotView | null): void {
    for (const key of Object.keys(drafts)) delete drafts[key];
    if (!snapshot) return;
    for (const [key, value] of Object.entries(runtimeSessionConfigValues(snapshot.values))) {
        // Edit the effective value; `desired` stays a separate, read-only provenance.
        // Seeding a clamped desired would make the row dirty without a user edit and
        // resubmitting an out-of-range value is rejected by CP's update path.
        drafts[key] = value.v;
    }
}

watch(
    () => props.snapshot,
    (snapshot) => {
        seedDrafts(snapshot);
        void loadMeta(props.sessionId);
    },
    { immediate: true },
);

watch(
    () => props.sessionId,
    () => {
        void loadMeta(props.sessionId);
    },
);

function draftFor(row: SessionConfigRow): string {
    return drafts[row.key] ?? row.value.v;
}

function setDraft(row: SessionConfigRow, event: Event): void {
    const target = event.target as HTMLInputElement | HTMLTextAreaElement;
    drafts[row.key] = target.value;
    rowError.value = "";
    rowErrorKey.value = "";
}

function isDirty(row: SessionConfigRow): boolean {
    return draftFor(row) !== row.value.v;
}

const dirtyCount = computed(() => rows.value.filter((row) => isDirty(row)).length);

function rangeText(row: SessionConfigRow): string {
    return effectiveRangeText(row.effectiveBound);
}

function resetDisabledReason(row: SessionConfigRow): string {
    return row.overridable ? "" : t("sessionSettings.configEditorGuardrail");
}

function showReset(row: SessionConfigRow): boolean {
    return row.overridable && (row.value.src === "session" || isDirty(row));
}

function resetLabel(row: SessionConfigRow): string {
    return row.value.src === "session"
        ? t("sessionSettings.configEditorReset")
        : t("sessionSettings.configEditorDiscardDraft");
}

async function resetRow(row: SessionConfigRow): Promise<void> {
    if (!row.overridable) return;
    if (row.value.src !== "session") {
        // Already inherited: reset means discard this unsaved local draft, not a server write.
        drafts[row.key] = row.value.v;
        rowError.value = "";
        rowErrorKey.value = "";
        return;
    }
    if (!props.sessionId || !props.snapshot) {
        return;
    }
    if (resettingKey.value) return;
    resettingKey.value = row.key;
    saveError.value = "";
    conflict.value = false;
    rowError.value = "";
    rowErrorKey.value = "";
    try {
        const updated = await request<SessionConfigSnapshotView>(
            `/sessions/${props.sessionId}/config/${encodeURIComponent(row.key)}`,
            { method: "DELETE", headers: { "If-Match": props.snapshot.digest } },
        );
        emit("saved", updated);
        seedDrafts(updated);
        toast.success(t("sessionSettings.configEditorResetDone"));
    } catch (cause) {
        conflict.value = isSessionConfigConflict(cause);
        saveError.value = presentCauseError(
            widenTranslate(t),
            cause,
            conflict.value
                ? t("sessionSettings.configEditorConflict")
                : t("sessionSettings.configEditorResetFailed"),
        ).copy;
    } finally {
        resettingKey.value = "";
    }
}

async function save(): Promise<void> {
    if (!props.sessionId || !props.snapshot || saving.value) return;
    const changes = changedDrafts(
        rows.value,
        Object.fromEntries(rows.value.map((row) => [row.key, draftFor(row)])) as Record<
            string,
            string
        >,
    );
    if (Object.keys(changes).length === 0) return;
    saving.value = true;
    saveError.value = "";
    conflict.value = false;
    rowError.value = "";
    rowErrorKey.value = "";
    try {
        const wireChanges = Object.fromEntries(
            rows.value
                .filter((row) => changes[row.key] !== undefined)
                .map((row) => [row.key, wireValueFor(row, changes[row.key] as string)]),
        );
        const body = JSON.stringify({ values: wireChanges, digest: props.snapshot.digest });
        const updated = await request<SessionConfigSnapshotView>(
            `/sessions/${props.sessionId}/config`,
            { method: "PATCH", body },
        );
        emit("saved", updated);
        seedDrafts(updated);
        toast.success(t("sessionSettings.configEditorSaved"));
    } catch (cause) {
        conflict.value = isSessionConfigConflict(cause);
        const code = sessionConfigProblemCode(cause);
        if (!conflict.value && code === "SESSION_CONFIG_OUT_OF_RANGE") {
            rowErrorKey.value = Object.keys(changes)[0] ?? "";
            rowError.value = t("sessionSettings.configEditorOutOfRange");
            saveError.value = rowError.value;
        } else if (!conflict.value && code === "SESSION_CONFIG_INSTANCE_ONLY") {
            saveError.value = t("sessionSettings.configEditorGuardrailWrite");
        } else if (!conflict.value && code === "SESSION_CONFIG_UNKNOWN_KEY") {
            saveError.value = t("sessionSettings.configEditorUnknownKey");
        } else {
            saveError.value = presentCauseError(
                widenTranslate(t),
                cause,
                conflict.value
                    ? t("sessionSettings.configEditorConflict")
                    : t("sessionSettings.configEditorSaveFailed"),
            ).copy;
        }
    } finally {
        saving.value = false;
    }
}

async function reloadAfterConflict(): Promise<void> {
    if (!props.sessionId) return;
    saveError.value = "";
    conflict.value = false;
    try {
        const latest = await request<SessionConfigSnapshotView>(
            `/sessions/${props.sessionId}/config`,
        );
        emit("saved", latest);
        seedDrafts(latest);
        await loadMeta(props.sessionId);
    } catch (cause) {
        saveError.value = presentCauseError(
            widenTranslate(t),
            cause,
            t("sessionSettings.configSnapshotReadFailed"),
        ).copy;
    }
}
</script>

<template>
    <div
        class="space-y-2 px-3 py-2"
        data-testid="session-config-editor"
        :data-loading="loading === true"
        :data-saving="saving"
        :data-conflict="conflict"
        :data-dirty="dirtyCount"
    >
        <p class="text-muted-foreground" data-testid="session-config-editor-help">
            {{ t("sessionSettings.configEditorDescription") }}
        </p>
        <p
            v-if="metaLoading"
            class="text-muted-foreground"
            data-testid="session-config-editor-meta-loading"
        >
            {{ t("sessionSettings.configEditorMetaLoading") }}
        </p>
        <p
            v-else-if="metaError"
            class="text-destructive"
            data-testid="session-config-editor-meta-error"
        >
            {{ metaError }}
        </p>

        <div class="flex flex-wrap items-center gap-1" data-testid="session-config-editor-filters">
            <Button
                v-for="item in ['all', 'modified', 'inherited', 'clamped'] as const"
                :key="item"
                type="button"
                size="xs"
                :variant="filter === item ? 'secondary' : 'outline'"
                :data-testid="`session-config-editor-filter-${item}`"
                :aria-pressed="filter === item"
                @click="filter = item"
            >
                {{
                    t(
                        `sessionSettings.configEditorFilter${item === "all" ? "All" : item === "modified" ? "Modified" : item === "inherited" ? "Inherited" : "Clamped"}`,
                    )
                }}
            </Button>
            <span class="ml-auto text-muted-foreground" data-testid="session-config-editor-counts">
                {{
                    t("sessionSettings.configEditorCounts", {
                        total: rows.length,
                        modified: modifiedCount,
                        clamped: clampedCount,
                        dirty: dirtyCount,
                    })
                }}
            </span>
        </div>

        <p
            v-if="visibleRows.length === 0"
            class="text-muted-foreground"
            data-testid="session-config-editor-filter-empty"
        >
            {{ t("sessionSettings.configEditorFilterEmpty") }}
        </p>

        <section
            v-for="group in groupedRows"
            :key="group.id"
            class="space-y-1"
            :data-testid="`session-config-editor-group-${group.id}`"
        >
            <h4 class="text-xs font-semibold text-foreground">{{ group.label }}</h4>
            <div
                v-for="row in group.items"
                :key="row.key"
                class="rounded-md border border-border/60 px-2 py-1.5"
                :data-testid="rowTestId(row.key)"
                :data-source="row.value.src"
                :data-overridable="row.overridable"
                :data-clamped="row.value.clamped"
                :data-dirty="isDirty(row)"
            >
                <div class="flex min-w-0 items-start justify-between gap-2">
                    <code class="min-w-0 break-all text-muted-foreground">{{ row.key }}</code>
                    <span
                        class="shrink-0 rounded border px-1"
                        :data-testid="rowFieldTestId(row.key, 'src')"
                        >{{ sourceLabel(row.value.src) }}</span
                    >
                </div>

                <div class="mt-1 flex flex-wrap items-center gap-x-2 gap-y-1 text-muted-foreground">
                    <span :data-testid="rowFieldTestId(row.key, 'effective')">
                        <span class="font-medium text-foreground">{{
                            t("sessionSettings.configEditorEffectiveLabel")
                        }}</span>
                        <code class="break-all">{{
                            row.value.v || t("sessionSettings.configSnapshotEmptyValue")
                        }}</code>
                    </span>
                    <span
                        v-if="row.value.desired !== undefined && row.value.desired !== row.value.v"
                        :data-testid="rowFieldTestId(row.key, 'desired')"
                    >
                        {{
                            t("sessionSettings.configEditorDesiredLabel", {
                                value: row.value.desired,
                            })
                        }}
                    </span>
                    <span v-if="rangeText(row)" :data-testid="rowFieldTestId(row.key, 'range')">
                        {{
                            t("sessionSettings.configEditorEffectiveRange", {
                                range: rangeText(row),
                            })
                        }}
                    </span>
                    <span
                        v-if="effectiveSourcesText(row.effectiveBound)"
                        :data-testid="rowFieldTestId(row.key, 'bounds-sources')"
                    >
                        {{
                            t("sessionSettings.configEditorBoundsSources", {
                                sources: effectiveSourcesText(row.effectiveBound),
                            })
                        }}
                    </span>
                    <span
                        v-if="row.value.boundsRevision"
                        class="break-all font-mono"
                        :data-testid="rowFieldTestId(row.key, 'bounds-revision')"
                        >{{
                            t("sessionSettings.configEditorBoundsRevision", {
                                revision: row.value.boundsRevision,
                            })
                        }}</span
                    >
                </div>

                <p
                    v-if="row.value.clamped"
                    class="mt-1 text-muted-foreground"
                    :data-testid="rowFieldTestId(row.key, 'clamped')"
                >
                    {{
                        t("sessionSettings.configSnapshotClampedFrom", {
                            value: row.value.clampedFrom ?? "",
                        })
                    }}
                    <template v-if="row.value.clampedBy">
                        ·
                        {{
                            t("sessionSettings.configEditorClampedBy", { key: row.value.clampedBy })
                        }}
                    </template>
                </p>

                <p
                    v-if="!row.overridable"
                    class="mt-1 text-muted-foreground"
                    :data-testid="rowFieldTestId(row.key, 'guardrail')"
                >
                    {{ t("sessionSettings.configEditorGuardrail") }}
                    <template v-if="row.guardrailReason">
                        · {{ guardrailReasonLabel(row.guardrailReason) }}
                    </template>
                </p>
                <p
                    v-else-if="rowError && rowErrorKey === row.key"
                    class="mt-1 text-destructive"
                    :data-testid="rowFieldTestId(row.key, 'row-error')"
                >
                    {{ rowError }}
                </p>

                <div v-if="row.overridable" class="mt-1 flex min-w-0 items-start gap-1">
                    <Textarea
                        :value="draftFor(row)"
                        :rows="row.kind === 'json' ? 3 : 1"
                        :disabled="saving"
                        :aria-label="t('sessionSettings.configEditorDraftLabel', { key: row.key })"
                        :data-testid="draftTestId(row.key)"
                        class="min-h-8 min-w-0 flex-1 text-xs"
                        @input="setDraft(row, $event)"
                    />
                    <Button
                        v-if="showReset(row)"
                        type="button"
                        size="xs"
                        variant="outline"
                        :disabled="saving || resettingKey === row.key"
                        :title="resetDisabledReason(row)"
                        :data-testid="resetTestId(row.key)"
                        @click="() => void resetRow(row)"
                        >{{ resetLabel(row) }}</Button
                    >
                </div>
            </div>
        </section>

        <p v-if="conflict" class="text-destructive" data-testid="session-config-editor-conflict">
            {{ t("sessionSettings.configEditorConflict") }}
            <Button
                type="button"
                size="xs"
                variant="outline"
                data-testid="session-config-editor-reload"
                @click="() => void reloadAfterConflict()"
                >{{ t("sessionSettings.configEditorReload") }}</Button
            >
        </p>
        <p
            v-else-if="saveError"
            class="text-destructive"
            data-testid="session-config-editor-save-error"
        >
            {{ saveError }}
        </p>

        <div class="flex items-center justify-end gap-1">
            <Button
                type="button"
                size="xs"
                :disabled="saving || dirtyCount === 0"
                data-testid="session-config-editor-save"
                @click="() => void save()"
                >{{
                    saving
                        ? t("sessionSettings.configEditorSaving")
                        : t("sessionSettings.configEditorSave")
                }}</Button
            >
        </div>
    </div>
</template>
