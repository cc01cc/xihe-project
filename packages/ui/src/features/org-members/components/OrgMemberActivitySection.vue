<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { ApiError, request, type ApiOrgUnitMember } from "../../../composables/api";
import { presentCauseError, type ErrorPresentation } from "../../../lib/errorMessages";
import { DATE_FALLBACK, formatDateTime } from "../../../lib/dateFormat";
import ShortIdText from "../../../components/ShortIdText.vue";
import ErrorBlock from "../../../components/settings/AgentPrincipalDetailErrorBlock.vue";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import { parseHumanSubjectSummary, type HumanSubjectSummary } from "../subjectSummary";

/**
 * The human half of the unified subject-detail shell.
 *
 * <p>The server reads exactly one workspace at a time. This component never fans out over
 * sessions or workspaces to reconstruct a run list; the workspace selector only changes which
 * single authorized aggregate is requested. Rows that the server marks unreadable stay in the
 * count but render no title.</p>
 */
const props = withDefaults(
    defineProps<{
        member: ApiOrgUnitMember | null;
        workspaces: Array<{ id: string; name: string }>;
        preferredWorkspaceIds?: string[];
    }>(),
    { preferredWorkspaceIds: () => [] },
);

const t = useT();
const runtimeT = useRuntimeT();
const selectedWorkspaceId = ref("");
const state = ref<"idle" | "loading" | "ready" | "forbidden" | "failed">("idle");
const summary = ref<HumanSubjectSummary | null>(null);
const failure = ref<ErrorPresentation | null>(null);
let generation = 0;

const workspaceKey = computed(() =>
    props.workspaces.map((workspace) => `${workspace.id}:${workspace.name}`).join("|"),
);
const preferredKey = computed(() => props.preferredWorkspaceIds.join("|"));
const redactedCount = computed(
    () => (summary.value?.sessions.sessions ?? []).filter((row) => !row.readable).length,
);

async function load(): Promise<void> {
    const member = props.member;
    const workspaceId = selectedWorkspaceId.value;
    if (!member || member.memberKind !== "human" || !workspaceId) return;
    const ticket = ++generation;
    state.value = "loading";
    failure.value = null;
    try {
        const raw = await request<unknown>(
            `/members/${encodeURIComponent(member.memberId)}/subject-summary?workspaceId=${encodeURIComponent(workspaceId)}`,
        );
        const parsed = parseHumanSubjectSummary(raw);
        if (ticket !== generation) return;
        if (parsed.workspaceId !== workspaceId || parsed.subjectUserId !== member.memberId) {
            throw new Error("subject summary identity mismatch");
        }
        summary.value = parsed;
        state.value = "ready";
    } catch (cause) {
        if (ticket !== generation) return;
        summary.value = null;
        if (cause instanceof ApiError && cause.problem.status === 403) {
            state.value = "forbidden";
            return;
        }
        state.value = "failed";
        failure.value = presentCauseError(
            runtimeT,
            cause,
            t("agentBindings.principalSessionsUnavailable"),
        );
    }
}

watch(
    [() => props.member?.memberId, () => props.member?.memberKind, workspaceKey, preferredKey],
    () => {
        generation += 1;
        summary.value = null;
        failure.value = null;
        if (!props.member || props.member.memberKind !== "human" || props.workspaces.length === 0) {
            selectedWorkspaceId.value = "";
            state.value = "idle";
            return;
        }
        const preferred = props.preferredWorkspaceIds.find((id) =>
            props.workspaces.some((workspace) => workspace.id === id),
        );
        const currentIsValid = props.workspaces.some(
            (workspace) => workspace.id === selectedWorkspaceId.value,
        );
        if (!currentIsValid) {
            selectedWorkspaceId.value = preferred ?? props.workspaces[0]?.id ?? "";
        }
        void load();
    },
    { immediate: true },
);

function onWorkspaceChange(value: unknown): void {
    selectedWorkspaceId.value = typeof value === "string" ? value : "";
    void load();
}
</script>

<template>
    <section
        v-if="member?.memberKind === 'human'"
        class="border-t pt-4"
        data-testid="org-member-activity"
    >
        <div class="flex flex-wrap items-start justify-between gap-3">
            <div>
                <h3 class="text-sm font-semibold">
                    {{ t("agentBindings.principalSessionsTitle") }}
                </h3>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ t("agentBindings.principalSessionsDesc") }}
                </p>
            </div>
            <Select
                v-if="workspaces.length > 0"
                :model-value="selectedWorkspaceId"
                :disabled="state === 'loading'"
                @update:model-value="onWorkspaceChange"
            >
                <SelectTrigger
                    class="w-56"
                    :aria-label="t('agentBindings.sessionsWorkspace')"
                    data-testid="org-member-activity-workspace-trigger"
                >
                    <SelectValue :placeholder="t('agentBindings.sessionsWorkspace')" />
                </SelectTrigger>
                <SelectContent>
                    <SelectItem
                        v-for="workspace in workspaces"
                        :key="workspace.id"
                        :value="workspace.id"
                    >
                        {{ workspace.name }}
                    </SelectItem>
                </SelectContent>
            </Select>
        </div>

        <p
            v-if="!member || workspaces.length === 0"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-activity-empty-workspaces"
        >
            {{ t("orgMembers.detailWorkspacesEmpty") }}
        </p>

        <p
            v-else-if="state === 'loading'"
            class="mt-2 flex items-center gap-2 text-sm text-muted-foreground"
            data-testid="org-member-activity-loading"
        >
            <LoaderCircle class="size-4" aria-hidden="true" />
            {{ t("agentBindings.principalSessionsLoading") }}
        </p>

        <p
            v-else-if="state === 'forbidden'"
            class="mt-2 rounded-md border border-dashed p-3 text-sm text-muted-foreground"
            data-testid="org-member-activity-forbidden"
        >
            {{ t("agentBindings.principalSessionsForbidden") }}
        </p>

        <div v-else-if="state === 'failed'" class="mt-2 space-y-2">
            <ErrorBlock v-if="failure" :presentation="failure" testid="org-member-activity-error" />
            <Button
                type="button"
                variant="outline"
                size="sm"
                data-testid="org-member-activity-retry"
                @click="load"
            >
                {{ t("common.retry") }}
            </Button>
        </div>

        <template v-else-if="state === 'ready' && summary">
            <div class="mt-3 grid gap-2 sm:grid-cols-2" data-testid="org-member-activity-counts">
                <div class="rounded-md border p-3 text-sm">
                    <p class="text-xs text-muted-foreground">
                        {{ t("agentBindings.principalSessionsTitle") }}
                    </p>
                    <p class="mt-1 font-medium" data-testid="org-member-activity-sessions-count">
                        {{
                            t("agentBindings.principalSessionsCountAll", {
                                count: summary.sessions.counts.all,
                            })
                        }}
                    </p>
                </div>
                <div class="rounded-md border p-3 text-sm">
                    <p class="text-xs text-muted-foreground">
                        {{ t("settings.auditTypeApproval") }}
                    </p>
                    <p class="mt-1" data-testid="org-member-activity-approvals-count">
                        {{ t("settings.auditStatusLabels.pending") }}
                        {{ summary.approvals.pending }} ·
                        {{ t("settings.auditStatusLabels.approved") }}
                        {{ summary.approvals.approved }}
                        · {{ t("settings.auditStatusLabels.rejected") }}
                        {{ summary.approvals.rejected }}
                    </p>
                </div>
                <div class="rounded-md border p-3 text-sm">
                    <p class="text-xs text-muted-foreground">{{ t("workspaceNav.tasks") }}</p>
                    <p class="mt-1" data-testid="org-member-activity-tasks-count">
                        {{
                            t("workspaceTask.counts", {
                                completed: summary.tasks.completed,
                                inProgress: summary.tasks.inProgress,
                                pending: summary.tasks.pending,
                            })
                        }}
                    </p>
                </div>
                <div class="rounded-md border p-3 text-sm">
                    <p class="text-xs text-muted-foreground">
                        {{ t("workspaceNav.decisions") }}
                    </p>
                    <p class="mt-1 font-medium" data-testid="org-member-activity-decisions-count">
                        {{ summary.decisions.all }}
                    </p>
                </div>
            </div>

            <p
                v-if="summary.sessions.truncated"
                class="mt-2 text-xs text-muted-foreground"
                data-testid="org-member-activity-truncated"
            >
                {{
                    t("agentBindings.principalSessionsTruncated", {
                        limit: summary.sessions.limit,
                    })
                }}
            </p>
            <p
                v-if="redactedCount > 0"
                class="mt-2 text-xs text-muted-foreground"
                data-testid="org-member-activity-redacted"
            >
                {{ t("agentBindings.principalSessionsRedactedHint") }}
            </p>

            <p
                v-if="summary.sessions.counts.all === 0"
                class="mt-2 rounded-md border border-dashed p-3 text-sm text-muted-foreground"
                data-testid="org-member-activity-empty"
            >
                {{ t("agentBindings.principalSessionsEmpty") }}
            </p>
            <ul v-else class="mt-2 space-y-1.5" data-testid="org-member-activity-sessions">
                <li
                    v-for="row in summary.sessions.sessions"
                    :key="row.id"
                    class="flex flex-wrap items-center gap-2 rounded-md border px-3 py-2 text-xs"
                    :data-testid="`org-member-activity-session-${row.id}`"
                >
                    <span class="font-medium">
                        {{
                            row.readable
                                ? row.title || t("agentBindings.principalSessionsUntitled")
                                : t("agentBindings.principalSessionsTitleHidden")
                        }}
                    </span>
                    <ShortIdText :uuid="row.id" :copyable="false" />
                    <Badge v-if="row.archived" variant="outline">
                        {{ t("agentBindings.principalSessionsArchived") }}
                    </Badge>
                    <span class="ms-auto text-muted-foreground">
                        {{ formatDateTime(row.updatedAt, DATE_FALLBACK) }}
                    </span>
                </li>
            </ul>
        </template>
    </section>
</template>
