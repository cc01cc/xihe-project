<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import HarnessCompletenessBadges from "./HarnessCompletenessBadges.vue";
import { formatTimestamp, harnessLabel } from "../lib/harnessHistoryLabels";
import type { HarnessDshDetail, HarnessDshEventRef } from "../lib/harnessHistoryWire";

const props = defineProps<{
    dsh: HarnessDshDetail | null;
    unavailableReason?: string | null;
}>();
const { locale } = useI18n();
const unavailable = computed(() => !props.dsh);

function eventRef(ref: HarnessDshEventRef | null): string {
    if (!ref) return "—";
    return `#${ref.sourceSeq} ${ref.eventType}${ref.toolName ? ` ${ref.toolName}` : ""}`;
}

function pairLabel(paired: boolean): string {
    return harnessLabel(locale.value, paired ? "paired" : "unpaired");
}
</script>

<template>
    <section class="harness-panel" data-testid="harness-dsh">
        <h2 class="harness-panel__title">{{ harnessLabel(locale, "dshTitle") }}</h2>
        <p
            v-if="unavailable"
            class="harness-muted harness-dsh-unavailable"
            data-testid="harness-dsh-unavailable"
        >
            <span>{{ harnessLabel(locale, "dshUnavailable") }}</span>
            <span v-if="unavailableReason" class="harness-mono">
                {{ unavailableReason }}
            </span>
        </p>
        <template v-else-if="dsh">
            <div class="harness-dsh-summary">
                <HarnessCompletenessBadges
                    :completeness="dsh.completeness"
                    :format-family="'dsh.session'"
                    :format-version="dsh.formatVersion"
                    :adapter-version="dsh.adapterVersion"
                />
                <span v-if="dsh.parentSessionId" class="harness-muted">
                    parent: {{ dsh.parentSessionId }}
                </span>
                <span class="harness-muted">
                    {{ harnessLabel(locale, "depth") }}: {{ dsh.delegationDepth }}
                </span>
                <span v-if="dsh.agentPreset" class="harness-muted">
                    preset: {{ dsh.agentPreset }}
                </span>
            </div>

            <details open class="harness-dsh-section">
                <summary>
                    {{ harnessLabel(locale, "tree") }}
                    <span class="harness-count">{{ dsh.edges.length }}</span>
                </summary>
                <p v-if="dsh.edges.length === 0" class="harness-muted">
                    {{ harnessLabel(locale, "noDshRows") }}
                </p>
                <ul v-else class="harness-dsh-rows" data-testid="harness-dsh-tree">
                    <li
                        v-for="edge in dsh.edges"
                        :key="`${edge.parentSessionId}:${edge.childSessionId}`"
                    >
                        <span>{{ edge.parentSessionId }}</span>
                        <span class="harness-muted">→</span>
                        <span>{{ edge.childSessionId }}</span>
                        <span class="harness-muted">
                            {{ edge.relationType }} · {{ harnessLabel(locale, "depth") }}
                            {{ edge.depth }}
                        </span>
                    </li>
                </ul>
            </details>

            <details class="harness-dsh-section">
                <summary>
                    {{ harnessLabel(locale, "subagents") }}
                    <span class="harness-count">{{ dsh.subagents.length }}</span>
                </summary>
                <p v-if="dsh.subagents.length === 0" class="harness-muted">
                    {{ harnessLabel(locale, "noDshRows") }}
                </p>
                <ul v-else class="harness-dsh-rows" data-testid="harness-dsh-subagents">
                    <li
                        v-for="subagent in dsh.subagents"
                        :key="`${subagent.kind}:${subagent.childSessionId ?? subagent.label}:${subagent.sourceSeq}`"
                    >
                        <span class="harness-badge">{{ subagent.kind }}</span>
                        <span class="harness-mono">{{ subagent.childSessionId ?? "—" }}</span>
                        <span>{{ subagent.label ?? "—" }}</span>
                        <span v-if="subagent.mode" class="harness-muted">{{ subagent.mode }}</span>
                        <span class="harness-badge" :data-matched="subagent.edgeMatched">
                            {{ harnessLabel(locale, subagent.edgeMatched ? "paired" : "unpaired") }}
                        </span>
                        <span class="harness-muted">
                            {{ harnessLabel(locale, "seq") }} {{ subagent.sourceSeq }}
                        </span>
                    </li>
                </ul>
            </details>

            <details class="harness-dsh-section">
                <summary>
                    {{ harnessLabel(locale, "tasks") }}
                    <span class="harness-count">{{ dsh.tasks.length }}</span>
                </summary>
                <p v-if="dsh.tasks.length === 0" class="harness-muted">
                    {{ harnessLabel(locale, "noDshRows") }}
                </p>
                <ul v-else class="harness-dsh-rows" data-testid="harness-dsh-tasks">
                    <li v-for="task in dsh.tasks" :key="`${task.teamId}:${task.taskId}`">
                        <span class="harness-mono">{{ task.taskId }}</span>
                        <span>{{ task.subject }}</span>
                        <span class="harness-muted">{{ task.status }}</span>
                        <span class="harness-muted">
                            {{ harnessLabel(locale, "revision") }} {{ task.revision }}
                        </span>
                        <span v-if="task.deleted" class="harness-badge harness-badge--warn">
                            {{ harnessLabel(locale, "tombstone") }}
                        </span>
                    </li>
                </ul>
            </details>

            <details class="harness-dsh-section">
                <summary>
                    {{ harnessLabel(locale, "todos") }}
                    <span class="harness-count">{{ dsh.todos.length }}</span>
                </summary>
                <p v-if="dsh.todos.length === 0" class="harness-muted">
                    {{ harnessLabel(locale, "noDshRows") }}
                </p>
                <ul v-else class="harness-dsh-rows" data-testid="harness-dsh-todos">
                    <li v-for="todo in dsh.todos" :key="todo.position">
                        <span class="harness-muted">
                            {{ harnessLabel(locale, "seq") }} {{ todo.snapshotSeq }}
                        </span>
                        <span>{{ todo.content }}</span>
                        <span class="harness-muted">{{ todo.status }}</span>
                    </li>
                </ul>
            </details>

            <details class="harness-dsh-section">
                <summary>
                    {{ harnessLabel(locale, "approvals") }}
                    <span class="harness-count">{{ dsh.approvals.length }}</span>
                </summary>
                <p v-if="dsh.approvals.length === 0" class="harness-muted">
                    {{ harnessLabel(locale, "noDshRows") }}
                </p>
                <ul v-else class="harness-dsh-rows" data-testid="harness-dsh-approvals">
                    <li
                        v-for="pair in dsh.approvals"
                        :key="pair.approvalId ?? eventRef(pair.asked)"
                    >
                        <span class="harness-mono">{{ pair.approvalId ?? "—" }}</span>
                        <span>{{ eventRef(pair.asked) }}</span>
                        <span>{{ eventRef(pair.decided) }}</span>
                        <span class="harness-badge">{{ pairLabel(pair.paired) }}</span>
                    </li>
                </ul>
            </details>

            <details class="harness-dsh-section">
                <summary>
                    {{ harnessLabel(locale, "jobs") }}
                    <span class="harness-count">{{ dsh.jobs.length }}</span>
                </summary>
                <p v-if="dsh.jobs.length === 0" class="harness-muted">
                    {{ harnessLabel(locale, "noDshRows") }}
                </p>
                <ul v-else class="harness-dsh-rows" data-testid="harness-dsh-jobs">
                    <li v-for="pair in dsh.jobs" :key="pair.jobId ?? eventRef(pair.registered)">
                        <span class="harness-mono">{{ pair.jobId ?? "—" }}</span>
                        <span>{{ eventRef(pair.registered) }}</span>
                        <span>{{ eventRef(pair.settled) }}</span>
                        <span class="harness-badge">{{ pairLabel(pair.paired) }}</span>
                    </li>
                </ul>
            </details>

            <details class="harness-dsh-section">
                <summary>
                    {{ harnessLabel(locale, "diffs") }}
                    <span class="harness-count">{{ dsh.diffs.length }}</span>
                </summary>
                <p v-if="dsh.diffs.length === 0" class="harness-muted">
                    {{ harnessLabel(locale, "noDshRows") }}
                </p>
                <ul v-else class="harness-dsh-rows" data-testid="harness-dsh-diffs">
                    <li v-for="diff in dsh.diffs" :key="diff.ref">
                        <span class="harness-mono">{{ diff.ref }}</span>
                        <span
                            >{{ diff.eventType
                            }}{{ diff.toolName ? ` ${diff.toolName}` : "" }}</span
                        >
                        <span class="harness-muted">{{
                            formatTimestamp(diff.occurredAt, locale)
                        }}</span>
                        <span
                            v-if="diff.payloadTruncated"
                            class="harness-badge harness-badge--warn"
                        >
                            truncated
                        </span>
                    </li>
                </ul>
            </details>
        </template>
    </section>
</template>

<style scoped>
.harness-panel {
    border: 1px solid var(--border-subtle, #d7dce2);
    border-radius: 0.75rem;
    padding: 1rem;
    background: var(--surface-raised, #fff);
}

.harness-panel__title {
    margin: 0 0 0.75rem;
    font-size: 1rem;
}

.harness-muted {
    color: var(--text-secondary, #5c6673);
    font-size: 0.82rem;
}

.harness-mono {
    font-family: var(--font-mono, monospace);
    font-size: 0.78rem;
}

.harness-count {
    color: var(--text-secondary, #5c6673);
    font-size: 0.78rem;
}

.harness-dsh-summary {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    align-items: center;
    margin-bottom: 0.75rem;
}

.harness-dsh-unavailable {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem 0.6rem;
    margin: 0;
}

.harness-dsh-section {
    border-top: 1px solid var(--border-subtle, #e4e7ec);
    padding: 0.55rem 0;
}

.harness-dsh-section summary {
    display: flex;
    gap: 0.45rem;
    align-items: center;
    cursor: pointer;
    font-weight: 600;
    font-size: 0.86rem;
}

.harness-dsh-rows {
    display: grid;
    gap: 0.35rem;
    margin: 0.5rem 0 0;
    padding: 0;
    list-style: none;
}

.harness-dsh-rows li {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem 0.8rem;
    align-items: baseline;
    padding: 0.4rem 0.5rem;
    border-radius: 0.45rem;
    background: var(--surface-muted, #f7f8fa);
    overflow-wrap: anywhere;
}

.harness-badge {
    border: 1px solid var(--border-subtle, #d7dce2);
    border-radius: 999px;
    padding: 0.05rem 0.45rem;
    font-size: 0.72rem;
}

.harness-badge--warn {
    border-color: var(--warning-border, #d39a2f);
    color: var(--warning-text, #7a5200);
}
</style>
