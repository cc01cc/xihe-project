<script setup lang="ts">
import { useI18n } from "vue-i18n";
import HarnessCompletenessBadges from "./HarnessCompletenessBadges.vue";
import { formatTimestamp, harnessLabel } from "../lib/harnessHistoryLabels";
import type { HarnessSessionView } from "../lib/harnessHistoryWire";

defineProps<{ sessions: HarnessSessionView[] }>();
const emit = defineEmits<{ select: [sessionId: string] }>();
const { locale } = useI18n();
</script>

<template>
    <section class="harness-panel" data-testid="harness-session-list">
        <h2 class="harness-panel__title">
            {{ harnessLabel(locale, "sessionsTitle") }}
            <span class="harness-count">{{ sessions.length }}</span>
        </h2>
        <p v-if="sessions.length === 0" class="harness-muted">
            {{ harnessLabel(locale, "noSessions") }}
        </p>
        <ul v-else class="harness-session-list">
            <li v-for="session in sessions" :key="session.sessionId" class="harness-session">
                <button
                    type="button"
                    class="harness-session__button"
                    :data-session-id="session.sessionId"
                    @click="emit('select', session.sessionId)"
                >
                    <span class="harness-session__head">
                        <span class="harness-kind">{{ session.sourceKind }}</span>
                        <span class="harness-session__title">
                            {{ session.title || session.sourceSessionId }}
                        </span>
                    </span>
                    <span class="harness-session__meta">
                        <span>{{ session.sourceSessionId }}</span>
                        <span>{{ formatTimestamp(session.startedAt, locale) }}</span>
                        <span v-if="session.cwdLabel">{{ session.cwdLabel }}</span>
                    </span>
                    <HarnessCompletenessBadges
                        :completeness="session.completeness"
                        :unverified="session.unverified"
                        :metadata-only="session.metadataOnly"
                        :format-family="session.formatFamily"
                        :format-version="session.formatVersion"
                        :adapter-version="session.adapterVersion"
                    />
                    <span class="harness-session__open">
                        {{ harnessLabel(locale, "openSession") }}
                    </span>
                </button>
            </li>
        </ul>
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
    display: flex;
    gap: 0.5rem;
    align-items: center;
    margin: 0 0 0.75rem;
    font-size: 1rem;
}

.harness-count {
    color: var(--text-secondary, #5c6673);
    font-size: 0.8rem;
}

.harness-muted {
    margin: 0;
    color: var(--text-secondary, #5c6673);
    font-size: 0.9rem;
}

.harness-session-list {
    display: grid;
    gap: 0.6rem;
    margin: 0;
    padding: 0;
    list-style: none;
}

.harness-session__button {
    display: grid;
    gap: 0.45rem;
    width: 100%;
    padding: 0.75rem;
    text-align: left;
    border: 1px solid var(--border-subtle, #d7dce2);
    border-radius: 0.6rem;
    background: var(--surface-base, #fff);
    color: inherit;
    cursor: pointer;
}

.harness-session__button:hover,
.harness-session__button:focus-visible {
    border-color: var(--accent-border, #5b7cfa);
    outline: none;
}

.harness-session__head {
    display: flex;
    gap: 0.5rem;
    align-items: baseline;
    min-width: 0;
}

.harness-kind {
    flex: none;
    border-radius: 0.35rem;
    padding: 0.1rem 0.4rem;
    background: var(--accent-surface, #eef2ff);
    color: var(--accent-text, #3347a8);
    font-size: 0.75rem;
    text-transform: lowercase;
}

.harness-session__title {
    overflow: hidden;
    font-weight: 600;
    text-overflow: ellipsis;
    white-space: nowrap;
}

.harness-session__meta {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem 0.9rem;
    color: var(--text-secondary, #5c6673);
    font-size: 0.78rem;
}

.harness-session__open {
    color: var(--accent-text, #3347a8);
    font-size: 0.8rem;
}
</style>
