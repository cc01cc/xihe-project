<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { api, request } from "@/composables/api";
import { presentCauseError } from "@/lib/errorMessages";
import SessionContextTemplate from "../chat/components/SessionContextTemplate.vue";
import SessionModelBindingSection from "../chat/components/SessionModelBindingSection.vue";
import ContextSourcesU1 from "../chat/components/ContextSourcesU1.vue";
import { useSessionBranches } from "../chat/composables/useSessionBranches";
import { useSessionParticipantsStore } from "../stores/sessionParticipants";
import { useSessionStore } from "@/stores/session";
import SessionMemberDetailDrawer from "./SessionMemberDetailDrawer.vue";
import DecisionContextCard from "../chat/components/DecisionContextCard.vue";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import SettingsSectionCard from "../../../components/settings/SettingsSectionCard.vue";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../../components/ui/empty";
import SessionConfigEditor from "./SessionConfigEditor.vue";
import SessionMcpBudgetSection from "./SessionMcpBudgetSection.vue";
import SessionAgentGrantPanel from "../../settings/SessionAgentGrantPanel.vue";
import SessionAuditPanel from "../../../components/audit/SessionAuditPanel.vue";
import WorkingRootSection from "./WorkingRootSection.vue";
import { useSessionConfigSnapshot } from "../composables/useSessionConfigSnapshot";

/**
 * PLAN-0626 M2: the dock's `context` panel — the session-level settings that used to be
 * a chat-column expansion (BL-121). Living in the dock is what makes "边看会话边改配置"
 * possible; the chat column keeps a read-only summary row as the entry.
 *
 * The testids are the pre-existing ones on purpose: the five e2e specs that drive these
 * controls only need an "open the panel" step, not new selectors (D26-09 testid 稳定纪律).
 *
 * `data-testid="session-settings-expanded"` stays on this body: it *is* the expanded
 * settings surface, just relocated.
 *
 * **Duplication guard (task-90)**: this body is the ONE node that may carry
 * `session-settings-expanded`. The mobile sheet wrapper in `SessionSettingsPanel.vue`
 * used to carry the same testid *and* the same `id` (`session-settings-panel-<id>`),
 * so at 390px the two mounted nested (wrapper → this body) and every strict-mode
 * locator resolved to 2 elements. The wrapper is a scroll/disclosure shell, not a
 * second settings surface ⇒ it got its own names (`session-settings-mobile-sheet` /
 * `session-settings-panel-<id>`) and this body's id moved to
 * `session-settings-body-<id>`. Uniqueness is asserted by
 * `chat/__tests__/sessionSettingsExpandedUnique.spec.ts` (count === 1 through the
 * real composition) — a comment is not the judgment.
 *
 * task-1580: the model block is its own component (`SessionModelBindingSection.vue`);
 * this body only mounts it. The model implementation must not be duplicated here.
 */
const props = defineProps<{ sessionId: string | null }>();

const { t } = useI18n();
const participantStore = useSessionParticipantsStore();
const sessionStore = useSessionStore();
const { branchOptions, selectedBranchId, branchSelectionDisabled, selectBranch } =
    useSessionBranches(() => props.sessionId ?? "");
const selectedMemberId = ref<string | null>(null);
const members = computed(() => participantStore.participants ?? []);
const selectedMember = computed(
    () => members.value.find((member) => member.participantId === selectedMemberId.value) ?? null,
);
const canManageMembers = computed(() => participantStore.capabilities.manage);
const workspaceId = computed(
    () =>
        sessionStore.sessions.find((session) => session.id === props.sessionId)?.workspaceId ?? "",
);

type IsolationMode = "scoped" | "workspace";
const isolation = ref<IsolationMode>("workspace");
const isolationLoading = ref(false);
const isolationSaving = ref(false);
const isolationError = ref("");
const executionMode = ref("");

const isolationOptions = computed(() => [
    { value: "workspace", label: t("sessionSettings.isolationWorkspaceLabel") },
    { value: "scoped", label: t("sessionSettings.isolationScopedLabel") },
]);
const mxcAvailable = computed(() => executionMode.value === "windows-mxc");
const scopedDisabled = computed(() => !mxcAvailable.value);

async function loadIsolation(sessionId: string | null): Promise<void> {
    isolationError.value = "";
    if (!sessionId) return;
    isolationLoading.value = true;
    try {
        const current = await request<{ isolation?: IsolationMode }>(
            `/sessions/${sessionId}/isolation`,
        );
        isolation.value = current.isolation === "scoped" ? "scoped" : "workspace";
    } catch (cause) {
        isolationError.value = presentCauseError(
            t,
            cause,
            t("sessionSettings.isolationReadFailed"),
        ).copy;
    } finally {
        isolationLoading.value = false;
    }
}

async function loadExecutionMode(id: string): Promise<void> {
    executionMode.value = "";
    if (!id) return;
    try {
        const environment = await api.getWorkspaceEnvironment(id);
        executionMode.value = environment.executionMode ?? "";
    } catch {
        executionMode.value = "";
    }
}

async function changeIsolation(value: unknown): Promise<void> {
    const next: IsolationMode = value === "scoped" ? "scoped" : "workspace";
    if (!props.sessionId || next === isolation.value || isolationSaving.value) return;
    if (next === "scoped" && scopedDisabled.value) return;
    const previous = isolation.value;
    isolationSaving.value = true;
    isolationError.value = "";
    try {
        const saved = await request<{ isolation?: IsolationMode }>(
            `/sessions/${props.sessionId}/isolation`,
            { method: "PATCH", body: JSON.stringify({ isolation: next }) },
        );
        isolation.value = saved.isolation === "scoped" ? "scoped" : "workspace";
        toast.success(t("sessionSettings.isolationSaved"));
    } catch (cause) {
        isolation.value = previous;
        isolationError.value = presentCauseError(
            t,
            cause,
            t("sessionSettings.isolationSaveFailed"),
        ).copy;
    } finally {
        isolationSaving.value = false;
    }
}

const {
    snapshot,
    snapshotLoading,
    snapshotError,
    advancedOpen,
    snapshotEntries,
    configSummaryGroups,
    overrideCount,
    inheritedCount,
    sourceLabel,
    displayValue,
    loadSnapshot,
} = useSessionConfigSnapshot();

watch(
    () => props.sessionId,
    (sessionId) => {
        void loadSnapshot(sessionId);
        void loadIsolation(sessionId);
        void participantStore.ensureLoaded(sessionId);
    },
    { immediate: true },
);

watch(
    workspaceId,
    (id) => {
        void loadExecutionMode(id);
    },
    { immediate: true },
);

async function reloadParticipants(): Promise<void> {
    await participantStore.reload();
}
</script>

<template>
    <section
        data-testid="session-context-panel"
        :aria-label="t('sessionSettings.title')"
        class="flex min-h-0 flex-1 flex-col overflow-y-auto text-xs"
    >
        <Empty v-if="!sessionId" data-testid="session-context-panel-empty" class="p-4">
            <EmptyHeader>
                <EmptyTitle>{{ t("workspace.noSession") }}</EmptyTitle>
                <EmptyDescription>{{ t("sessionSettings.openInPanel") }}</EmptyDescription>
            </EmptyHeader>
        </Empty>

        <div
            v-else
            :id="`session-settings-body-${sessionId}`"
            data-testid="session-settings-expanded"
            class="divide-y divide-border"
        >
            <SettingsSectionCard
                :title="t('sessionSettings.workingRootTitle')"
                :description="t('sessionSettings.workingRootSectionDescription')"
                variant="nested"
                :padded="false"
                data-testid="session-settings-section-working-root"
            >
                <WorkingRootSection :session-id="sessionId" />
            </SettingsSectionCard>

            <SettingsSectionCard
                :title="t('sessionSettings.grantTitle')"
                :description="t('sessionSettings.grantSectionDescription')"
                variant="nested"
                :padded="false"
                data-testid="session-settings-section-agent-grant"
            >
                <SessionAgentGrantPanel :session-id="sessionId" :workspace-id="workspaceId" />
            </SettingsSectionCard>

            <SettingsSectionCard
                :title="t('sessionSettings.isolationTitle')"
                variant="nested"
                data-testid="session-settings-section-isolation"
            >
                <div
                    class="space-y-2 px-3 py-2"
                    data-testid="session-isolation-section"
                    :data-isolation="isolation"
                    :data-execution-mode="executionMode"
                    :data-saving="isolationSaving"
                >
                    <p class="text-muted-foreground">
                        {{ t("sessionSettings.isolationAffectsNextRun") }}
                    </p>
                    <p
                        v-if="isolationLoading"
                        class="text-muted-foreground"
                        data-testid="session-isolation-loading"
                    >
                        {{ t("sessionSettings.isolationLoading") }}
                    </p>
                    <Select
                        v-else
                        :model-value="isolation"
                        :disabled="isolationSaving"
                        data-testid="session-isolation-select"
                        @update:model-value="changeIsolation"
                    >
                        <SelectTrigger
                            class="w-full"
                            data-testid="session-isolation-select-trigger"
                            :aria-label="t('sessionSettings.isolationTitle')"
                        >
                            <SelectValue />
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem
                                v-for="option in isolationOptions"
                                :key="option.value"
                                :value="option.value"
                                :disabled="option.value === 'scoped' && scopedDisabled"
                            >
                                {{ option.label }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                    <p
                        v-if="scopedDisabled"
                        class="text-muted-foreground"
                        data-testid="session-isolation-scoped-disabled"
                    >
                        {{ t("sessionSettings.isolationScopedDisabled") }}
                    </p>
                    <p class="text-muted-foreground">
                        {{ t("sessionSettings.isolationMxcPerCall") }}
                    </p>
                    <p class="text-muted-foreground">
                        {{ t("sessionSettings.isolationScopedMeaning") }}
                    </p>
                    <div
                        class="space-y-2 rounded-md border border-border/60 px-3 py-2"
                        data-testid="session-isolation-host-advisory"
                    >
                        <p class="font-medium text-foreground">
                            {{ t("sessionSettings.isolationHostTitle") }}
                        </p>
                        <div data-testid="session-isolation-host-invalid">
                            <p class="font-medium">
                                {{ t("sessionSettings.isolationHostInvalidTitle") }}
                            </p>
                            <ul class="list-disc space-y-0.5 pl-4 text-muted-foreground">
                                <li data-testid="session-isolation-host-invalid-file-path">
                                    {{ t("sessionSettings.isolationHostFilePath") }}
                                </li>
                                <li data-testid="session-isolation-host-invalid-command-path">
                                    {{ t("sessionSettings.isolationHostCommandPath") }}
                                </li>
                                <li data-testid="session-isolation-host-invalid-workspace-write">
                                    {{ t("sessionSettings.isolationHostWorkspaceWrite") }}
                                </li>
                                <li data-testid="session-isolation-host-invalid-network">
                                    {{ t("sessionSettings.isolationHostNetwork") }}
                                </li>
                            </ul>
                        </div>
                        <div data-testid="session-isolation-host-valid">
                            <p class="font-medium">
                                {{ t("sessionSettings.isolationHostValidTitle") }}
                            </p>
                            <ul class="list-disc space-y-0.5 pl-4 text-muted-foreground">
                                <li data-testid="session-isolation-host-valid-capabilities">
                                    {{ t("sessionSettings.isolationHostCapabilities") }}
                                </li>
                                <li data-testid="session-isolation-host-valid-credentials">
                                    {{ t("sessionSettings.isolationHostCredentials") }}
                                </li>
                                <li data-testid="session-isolation-host-valid-governance">
                                    {{ t("sessionSettings.isolationHostGovernance") }}
                                </li>
                                <li data-testid="session-isolation-host-valid-tool-entry">
                                    {{ t("sessionSettings.isolationHostToolEntry") }}
                                </li>
                            </ul>
                        </div>
                    </div>
                    <p
                        v-if="isolationError"
                        class="text-destructive"
                        data-testid="session-isolation-error"
                    >
                        {{ isolationError }}
                    </p>
                </div>
            </SettingsSectionCard>

            <SettingsSectionCard
                :title="t('sessionSettings.configSnapshotTitle')"
                :description="t('sessionSettings.configSnapshotDescription')"
                variant="nested"
                :padded="false"
                data-testid="session-settings-section-config-snapshot"
            >
                <p
                    v-if="snapshotLoading"
                    class="px-3 py-2 text-muted-foreground"
                    data-testid="session-config-snapshot-loading"
                >
                    {{ t("sessionSettings.configSnapshotLoading") }}
                </p>
                <p
                    v-else-if="snapshotError"
                    class="px-3 py-2 text-destructive"
                    data-testid="session-config-snapshot-error"
                >
                    {{ snapshotError }}
                </p>
                <Empty
                    v-else-if="snapshotEntries.length === 0"
                    class="py-4"
                    data-testid="session-config-snapshot-empty"
                >
                    <EmptyHeader>
                        <EmptyTitle>{{ t("sessionSettings.configSnapshotEmpty") }}</EmptyTitle>
                    </EmptyHeader>
                </Empty>
                <div v-else class="divide-y divide-border/60">
                    <p
                        class="px-3 py-2 text-muted-foreground"
                        data-testid="session-config-summary-counts"
                    >
                        {{
                            t("sessionSettings.configSnapshotSummaryCounts", {
                                total: snapshotEntries.length,
                                overrides: overrideCount,
                                inherited: inheritedCount,
                            })
                        }}
                    </p>
                    <section
                        v-for="group in configSummaryGroups"
                        :key="group.id"
                        class="px-3 py-2"
                        :data-testid="`session-config-summary-group-${group.id}`"
                        :data-overrides="group.overrides.length"
                        :data-inherited="group.inherited.length"
                    >
                        <div class="mb-1 flex items-center justify-between gap-2">
                            <h4 class="text-xs font-semibold text-card-foreground">
                                {{ group.label }}
                            </h4>
                        </div>
                        <ul
                            v-if="group.overrides.length > 0"
                            class="space-y-1"
                            :data-testid="`session-config-summary-overrides-${group.id}`"
                        >
                            <li
                                v-for="entry in group.overrides"
                                :key="entry.key"
                                class="flex min-w-0 items-start justify-between gap-2 rounded border border-amber-500/30 bg-amber-500/5 px-2 py-1"
                                :data-testid="`session-config-summary-override-${entry.key}`"
                                :data-source="entry.src"
                            >
                                <span class="min-w-0">
                                    <span class="block break-words font-medium">
                                        {{ entry.label }}
                                    </span>
                                    <span class="block break-words text-muted-foreground">
                                        {{ entry.value }}
                                    </span>
                                    <span
                                        v-if="entry.clamped"
                                        class="block text-muted-foreground"
                                        :data-testid="`session-config-summary-clamped-${entry.key}`"
                                    >
                                        {{
                                            t("sessionSettings.configSnapshotClampedFrom", {
                                                value: entry.clampedFrom ?? "",
                                            })
                                        }}
                                    </span>
                                </span>
                                <span
                                    class="shrink-0 rounded border border-amber-500/40 px-1 text-amber-800 dark:text-amber-300"
                                    :data-testid="`session-config-summary-src-${entry.key}`"
                                >
                                    {{ sourceLabel(entry.src) }}
                                </span>
                            </li>
                        </ul>
                        <p
                            v-else
                            class="text-muted-foreground"
                            :data-testid="`session-config-summary-all-inherited-${group.id}`"
                        >
                            {{ t("sessionSettings.configSnapshotAllInherited") }}
                        </p>
                        <details
                            v-if="group.inherited.length > 0"
                            class="mt-2"
                            :data-testid="`session-config-summary-inherited-${group.id}`"
                        >
                            <summary
                                class="cursor-pointer select-none text-muted-foreground"
                                :data-testid="`session-config-summary-inherited-toggle-${group.id}`"
                            >
                                {{
                                    t("sessionSettings.configSnapshotInheritedCount", {
                                        count: group.inherited.length,
                                    })
                                }}
                            </summary>
                            <ul class="mt-1 space-y-1">
                                <li
                                    v-for="entry in group.inherited"
                                    :key="entry.key"
                                    class="flex min-w-0 items-start justify-between gap-2 rounded border border-border/60 px-2 py-1"
                                    :data-testid="`session-config-summary-inherited-row-${entry.key}`"
                                    :data-source="entry.src"
                                >
                                    <span class="min-w-0">
                                        <span class="block break-words">{{ entry.label }}</span>
                                        <span class="block break-words text-muted-foreground">
                                            {{ entry.value }}
                                        </span>
                                        <span
                                            v-if="entry.clamped"
                                            class="block text-muted-foreground"
                                        >
                                            {{
                                                t("sessionSettings.configSnapshotClampedFrom", {
                                                    value: entry.clampedFrom ?? "",
                                                })
                                            }}
                                        </span>
                                    </span>
                                    <span
                                        class="shrink-0 rounded border px-1"
                                        :data-testid="`session-config-summary-inherited-src-${entry.key}`"
                                    >
                                        {{ sourceLabel(entry.src) }}
                                    </span>
                                </li>
                            </ul>
                        </details>
                    </section>
                    <p
                        class="px-3 py-2 text-muted-foreground"
                        data-testid="session-config-summary-group-source"
                    >
                        {{ t("sessionSettings.configSnapshotCapturedAt") }}：
                        <span class="break-all font-mono">{{ snapshot?.capturedAt }}</span>
                        · {{ t("sessionSettings.configSnapshotDigest") }}：
                        <span class="break-all font-mono">{{ snapshot?.digest }}</span>
                        <template v-if="snapshot?.inheritedFrom">
                            · {{ t("sessionSettings.configSnapshotInheritedFrom") }}：
                            <span class="break-all font-mono">{{ snapshot.inheritedFrom }}</span>
                        </template>
                        <template v-if="snapshot?.updatedBy">
                            · {{ t("sessionSettings.configSnapshotUpdatedBy") }}：
                            <span class="break-all font-mono">{{ snapshot.updatedBy }}</span>
                        </template>
                    </p>
                </div>
            </SettingsSectionCard>

            <SettingsSectionCard
                v-if="!snapshotLoading && !snapshotError && snapshotEntries.length > 0"
                v-model:open="advancedOpen"
                :title="t('sessionSettings.configSnapshotAdvancedTitle')"
                :description="t('sessionSettings.configSnapshotAdvancedDescription')"
                variant="nested"
                collapsible
                toggle-test-id="session-config-advanced-toggle"
                :padded="false"
                data-testid="session-settings-section-config-advanced"
            >
                <div class="divide-y divide-border/60">
                    <ul class="divide-y divide-border/60">
                        <li
                            v-for="entry in snapshotEntries"
                            :key="entry.key"
                            class="flex min-w-0 items-start gap-2 px-3 py-2"
                            :data-testid="`session-config-snapshot-${entry.key}`"
                            :data-source="entry.value.src"
                        >
                            <code class="min-w-0 flex-1 break-all text-muted-foreground">{{
                                entry.key
                            }}</code>
                            <span
                                class="shrink-0 rounded border px-1"
                                :data-testid="`session-config-snapshot-src-${entry.key}`"
                                >{{ sourceLabel(entry.value.src) }}</span
                            >
                            <code
                                class="max-w-[45%] min-w-0 whitespace-pre-wrap break-all"
                                :title="displayValue(entry.key, entry.value.v)"
                                :data-testid="`session-config-snapshot-value-${entry.key}`"
                                >{{ displayValue(entry.key, entry.value.v) }}</code
                            >
                            <span
                                v-if="entry.value.clamped"
                                class="shrink-0 text-muted-foreground"
                                :data-testid="`session-config-snapshot-clamped-${entry.key}`"
                                >{{
                                    t("sessionSettings.configSnapshotClampedFrom", {
                                        value: entry.value.clampedFrom ?? "",
                                    })
                                }}</span
                            >
                        </li>
                    </ul>
                </div>
            </SettingsSectionCard>

            <SettingsSectionCard
                v-if="!snapshotLoading && !snapshotError && snapshotEntries.length > 0"
                :title="t('sessionSettings.configEditorTitle')"
                :description="t('sessionSettings.configEditorDescription')"
                variant="nested"
                :padded="false"
                data-testid="session-settings-section-config-editor"
            >
                <SessionConfigEditor
                    :session-id="sessionId"
                    :snapshot="snapshot"
                    :loading="snapshotLoading"
                    @saved="(updated) => (snapshot = updated)"
                />
            </SettingsSectionCard>

            <SettingsSectionCard
                :title="t('sessionSettings.memberPermissionTitle')"
                variant="nested"
                data-testid="session-settings-section-member-permission"
            >
                <p
                    v-if="participantStore.loading"
                    class="text-muted-foreground"
                    data-testid="session-member-permission-loading"
                >
                    {{ t("workspace.participantsLoading") }}
                </p>
                <p
                    v-else-if="participantStore.error || participantStore.forbidden"
                    class="text-destructive"
                    data-testid="session-member-permission-error"
                >
                    {{ t("workspace.participantsLoadFailed") }}
                </p>
                <p
                    v-else-if="members.length === 0"
                    class="text-muted-foreground"
                    data-testid="session-member-permission-empty"
                >
                    {{ t("workspace.participantsEmptyNone") }}
                </p>
                <ul v-else class="space-y-1">
                    <li v-for="member in members" :key="member.participantId">
                        <button
                            type="button"
                            class="flex w-full min-w-0 items-center justify-between gap-2 rounded border px-2 py-1 text-left hover:bg-accent/40"
                            :data-testid="`session-member-permission-${member.participantId}`"
                            @click="selectedMemberId = member.participantId"
                        >
                            <span class="min-w-0 truncate">
                                {{ member.displayName || t("workspace.participantUnknownName") }}
                            </span>
                            <span class="shrink-0 text-muted-foreground">
                                {{
                                    t("sessionSettings.memberPermissionEffectiveCount", {
                                        count: member.effectivePermission?.length ?? 0,
                                    })
                                }}
                            </span>
                        </button>
                    </li>
                </ul>
            </SettingsSectionCard>

            <SettingsSectionCard :title="t('sessionSettings.modelLabel')" variant="nested">
                <SessionModelBindingSection :session-id="sessionId" />
            </SettingsSectionCard>

            <SettingsSectionCard
                :title="t('chat.contextTemplateLabel')"
                variant="nested"
                data-testid="session-settings-section-template"
            >
                <SessionContextTemplate :session-id="sessionId" />
            </SettingsSectionCard>

            <div class="min-w-0 px-3 py-2" data-testid="session-settings-section-context">
                <ContextSourcesU1 :session-id="sessionId" />
            </div>

            <SettingsSectionCard
                v-if="workspaceId"
                :title="t('sessionSettings.relatedDecisionsTitle')"
                variant="nested"
                data-testid="session-settings-section-decisions"
            >
                <DecisionContextCard :workspace-id="workspaceId" />
            </SettingsSectionCard>

            <SettingsSectionCard
                v-if="sessionId"
                :title="t('auditPanels.sessionTitle')"
                variant="nested"
                data-testid="session-settings-section-audit"
            >
                <SessionAuditPanel :session-id="sessionId" />
            </SettingsSectionCard>

            <SettingsSectionCard
                :title="t('chat.branchSelectorLabel')"
                variant="nested"
                data-testid="session-settings-section-branch"
            >
                <Select
                    :model-value="selectedBranchId"
                    :disabled="branchSelectionDisabled"
                    @update:model-value="(value) => selectBranch(String(value ?? ''))"
                >
                    <SelectTrigger
                        :id="`session-branch-${sessionId}`"
                        data-testid="session-branch-select"
                        class="w-full min-w-0 truncate rounded-md border bg-background px-2 py-1 text-xs outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-60"
                        :aria-label="t('chat.branchSelectorLabel')"
                        :title="
                            branchOptions.find((branch) => branch.branchId === selectedBranchId)
                                ?.label
                        "
                    >
                        <SelectValue />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem
                            v-for="branch in branchOptions"
                            :key="branch.branchId"
                            :value="branch.branchId"
                        >
                            {{ branch.label }}
                        </SelectItem>
                    </SelectContent>
                </Select>
            </SettingsSectionCard>

            <SettingsSectionCard
                v-if="sessionId && workspaceId"
                :title="t('settings.instanceResources.mcpBudget.title')"
                :description="t('settings.instanceResources.mcpBudget.subtitle')"
                variant="nested"
                data-testid="session-settings-section-mcp-budget"
            >
                <SessionMcpBudgetSection :session-id="sessionId" :workspace-id="workspaceId" />
            </SettingsSectionCard>
        </div>
        <SessionMemberDetailDrawer
            :open="selectedMember !== null"
            :session-id="sessionId"
            :participant="selectedMember"
            :can-manage="canManageMembers"
            @update:open="
                (open) => {
                    if (!open) selectedMemberId = null;
                }
            "
            @changed="reloadParticipants"
        />
    </section>
</template>
