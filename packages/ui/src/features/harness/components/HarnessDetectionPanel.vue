<script setup lang="ts">
import { useI18n } from "vue-i18n";
import HarnessCompletenessBadges from "./HarnessCompletenessBadges.vue";
import { formatTimestamp, harnessLabel } from "../lib/harnessHistoryLabels";
import type { HarnessDetectionView } from "../lib/harnessHistoryWire";

defineProps<{ detections: HarnessDetectionView[] }>();
const { locale } = useI18n();
</script>

<template>
    <section class="harness-panel" data-testid="harness-detections">
        <h2 class="harness-panel__title">
            {{ harnessLabel(locale, "detectionsTitle") }}
            <span class="harness-count">{{ detections.length }}</span>
        </h2>
        <p v-if="detections.length === 0" class="harness-muted">
            {{ harnessLabel(locale, "noDetections") }}
        </p>
        <ul v-else class="harness-detections">
            <li
                v-for="detection in detections"
                :key="`${detection.sourceKind}:${detection.sourceSessionId}:${detection.status}`"
                class="harness-detection"
            >
                <div class="harness-detection__head">
                    <span class="harness-kind">{{ detection.sourceKind }}</span>
                    <span class="harness-detection__id">{{ detection.sourceSessionId }}</span>
                    <span class="harness-status" :data-status="detection.status">
                        {{ detection.status }}
                    </span>
                </div>
                <HarnessCompletenessBadges
                    :completeness="detection.completeness"
                    :unverified="detection.unverified"
                    :metadata-only="detection.metadataOnly"
                    :format-family="detection.formatFamily"
                    :format-version="detection.formatVersion"
                    :adapter-version="detection.adapterVersion"
                />
                <div class="harness-detection__meta">
                    <span>{{
                        formatTimestamp(detection.finishedAt ?? detection.startedAt, locale)
                    }}</span>
                    <span v-if="detection.eventCount">{{ detection.eventCount }} events</span>
                    <span v-if="detection.attachmentCount">
                        {{ detection.attachmentCount }} attachments
                    </span>
                </div>
                <p v-if="detection.detectionEvidence" class="harness-detection__evidence">
                    {{ detection.detectionEvidence }}
                </p>
                <p v-if="detection.errorCode" class="harness-detection__error">
                    <strong>{{ detection.errorCode }}</strong>
                    <span v-if="detection.errorDetail"> — {{ detection.errorDetail }}</span>
                </p>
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

.harness-detections {
    display: grid;
    gap: 0.65rem;
    margin: 0;
    padding: 0;
    list-style: none;
}

.harness-detection {
    display: grid;
    gap: 0.4rem;
    padding: 0.7rem;
    border: 1px dashed var(--border-subtle, #d7dce2);
    border-radius: 0.6rem;
}

.harness-detection__head {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    align-items: center;
}

.harness-kind {
    border-radius: 0.35rem;
    padding: 0.1rem 0.4rem;
    background: var(--accent-surface, #eef2ff);
    color: var(--accent-text, #3347a8);
    font-size: 0.75rem;
}

.harness-detection__id {
    font-family: var(--font-mono, monospace);
    font-size: 0.8rem;
    overflow-wrap: anywhere;
}

.harness-status {
    border-radius: 999px;
    padding: 0.05rem 0.45rem;
    background: var(--surface-muted, #f1f3f6);
    font-size: 0.72rem;
    text-transform: lowercase;
}

.harness-status[data-status="failed"] {
    background: var(--danger-surface, #ffebeb);
    color: var(--danger-text, #9f1d1d);
}

.harness-detection__meta {
    display: flex;
    flex-wrap: wrap;
    gap: 0.3rem 0.8rem;
    color: var(--text-secondary, #5c6673);
    font-size: 0.78rem;
}

.harness-detection__evidence {
    margin: 0;
    color: var(--text-secondary, #5c6673);
    font-size: 0.8rem;
}

.harness-detection__error {
    margin: 0;
    color: var(--danger-text, #9f1d1d);
    font-size: 0.82rem;
}
</style>
