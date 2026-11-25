<script setup lang="ts">
import { toRef } from "vue";
import { useI18n } from "vue-i18n";
import type { WorkspaceAgentBinding } from "../../../../composables/api";
import type { WorkspaceAgentsPanelReactive } from "../../composables/useWorkspaceAgentsPanel";

/** task-1098 tranche2：从 WorkspaceAgentsPanel.vue 逐字外移；只经 panel 上下文取值。 */
const props = defineProps<{ panel: WorkspaceAgentsPanelReactive; agent: WorkspaceAgentBinding }>();
const { t } = useI18n();
const spawnPrincipalId = toRef(props.panel, "spawnPrincipalId");
const spawnSessions = toRef(props.panel, "spawnSessions");
const spawnState = toRef(props.panel, "spawnState");
const spawnError = toRef(props.panel, "spawnError");
const spawnIncludeArchived = toRef(props.panel, "spawnIncludeArchived");
const toggleSpawnSessions = props.panel.toggleSpawnSessions;
const toggleSpawnArchived = props.panel.toggleSpawnArchived;
const spawnSummary = props.panel.spawnSummary;
const spawnHasRedacted = toRef(props.panel, "spawnHasRedacted");
</script>

<template>
    <div class="border-t pt-3" data-testid="agent-delegated-section">
        <button
            type="button"
            class="flex w-full items-center justify-between gap-2 rounded-md border px-2 py-1 text-xs"
            :aria-expanded="spawnPrincipalId === agent.principalId"
            :aria-controls="`agent-delegated-panel-${agent.principalId}`"
            :data-testid="`agent-delegated-toggle-${agent.principalId}`"
            @click="toggleSpawnSessions(agent.principalId)"
        >
            <span class="font-medium">{{ t("workspace.agentDelegatedTitle") }}</span>
            <span class="text-muted-foreground">{{ spawnSummary(agent.principalId) }}</span>
        </button>
        <div
            v-if="spawnPrincipalId === agent.principalId"
            :id="`agent-delegated-panel-${agent.principalId}`"
            class="mt-2 space-y-2"
            :data-testid="`agent-delegated-panel-${agent.principalId}`"
        >
            <p
                v-if="spawnState === 'loading'"
                class="text-xs text-muted-foreground"
                data-testid="agent-delegated-loading"
            >
                {{ t("workspace.agentDelegatedLoading") }}
            </p>
            <p
                v-else-if="spawnState === 'forbidden'"
                class="rounded-md border border-dashed p-2 text-xs text-muted-foreground"
                :data-testid="`agent-delegated-forbidden-${agent.principalId}`"
            >
                {{ t("workspace.agentDelegatedForbidden") }}
            </p>
            <p
                v-else-if="spawnState === 'failed'"
                class="rounded-md border border-destructive/40 p-2 text-xs text-destructive"
                data-testid="agent-delegated-failed"
            >
                {{ spawnError || t("workspace.agentDelegatedUnavailable") }}
            </p>
            <template v-else-if="spawnState === 'ready' && spawnSessions">
                <div class="flex flex-wrap items-center gap-2 text-xs">
                    <span
                        class="font-medium"
                        :data-testid="`agent-delegated-count-${agent.principalId}`"
                    >
                        {{
                            t("workspace.agentDelegatedCount", {
                                count: spawnSessions.counts.all,
                            })
                        }}
                    </span>
                    <span
                        v-if="spawnSessions.counts.direct > 0"
                        class="text-muted-foreground"
                        :data-testid="`agent-delegated-direct-${agent.principalId}`"
                    >
                        {{
                            t("workspace.agentDelegatedDirectCount", {
                                count: spawnSessions.counts.direct,
                            })
                        }}
                    </span>
                    <span v-if="spawnSessions.truncated" class="text-muted-foreground">
                        {{
                            t("workspace.agentDelegatedTruncated", {
                                limit: spawnSessions.limit,
                            })
                        }}
                    </span>
                    <button
                        type="button"
                        class="rounded-full border px-1.5 py-0.5 text-xs"
                        :data-testid="`agent-delegated-archived-toggle-${agent.principalId}`"
                        @click="toggleSpawnArchived(agent.principalId)"
                    >
                        {{
                            spawnIncludeArchived
                                ? t("workspace.agentDelegatedExcludeArchived")
                                : t("workspace.agentDelegatedIncludeArchived")
                        }}
                    </button>
                </div>
                <p
                    v-if="!spawnIncludeArchived"
                    class="text-xs text-muted-foreground"
                    data-testid="agent-delegated-archived-note"
                >
                    {{ t("workspace.agentDelegatedArchivedNote") }}
                </p>
                <p
                    v-if="spawnHasRedacted"
                    class="text-xs text-muted-foreground"
                    :data-testid="`agent-delegated-redacted-${agent.principalId}`"
                >
                    {{ t("workspace.agentDelegatedRedactedHint") }}
                </p>
                <p
                    v-if="spawnSessions.counts.all === 0"
                    class="rounded-md border border-dashed p-2 text-xs text-muted-foreground"
                    data-testid="agent-delegated-empty"
                >
                    {{ t("workspace.agentDelegatedEmpty") }}
                </p>
                <ul v-else class="space-y-1.5" data-testid="agent-delegated-list">
                    <li
                        v-for="row in spawnSessions.sessions"
                        :key="row.id"
                        class="flex flex-wrap items-center gap-1.5 rounded-md border p-2 text-xs"
                        :data-testid="`agent-delegated-row-${row.id}`"
                    >
                        <span class="text-xs font-medium">
                            {{
                                row.readable
                                    ? row.title || t("workspace.agentDelegatedUntitled")
                                    : t("workspace.agentDelegatedTitleHidden")
                            }}
                        </span>
                        <span class="rounded-full border px-1.5 py-0.5 text-xs">
                            {{
                                t("workspace.agentDelegatedDepth", {
                                    depth: row.depth,
                                })
                            }}
                        </span>
                        <span
                            v-if="row.archived"
                            class="rounded-full border px-1.5 py-0.5 text-xs"
                            :data-testid="`agent-delegated-row-archived-${row.id}`"
                        >
                            {{ t("workspace.agentDelegatedArchived") }}
                        </span>
                        <span
                            v-if="row.runStatus"
                            class="text-xs text-muted-foreground"
                            :data-testid="`agent-delegated-row-status-${row.id}`"
                        >
                            {{
                                t("workspace.agentDelegatedRunStatus", {
                                    status: row.runStatus,
                                })
                            }}
                        </span>
                    </li>
                </ul>
            </template>
        </div>
    </div>
</template>
