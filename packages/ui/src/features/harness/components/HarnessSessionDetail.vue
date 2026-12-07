<script setup lang="ts">
import { useI18n } from "vue-i18n";
import HarnessCompletenessBadges from "./HarnessCompletenessBadges.vue";
import HarnessDshDetail from "./HarnessDshDetail.vue";
import { formatTimestamp, harnessLabel, type HarnessLocale } from "../lib/harnessHistoryLabels";
import type { HarnessAttachmentView, HarnessSessionDetailView } from "../lib/harnessHistoryWire";

defineProps<{ detail: HarnessSessionDetailView }>();
const emit = defineEmits<{ back: [] }>();
const { locale } = useI18n();

function attachmentStatusLabel(value: string): string {
    switch (value) {
        case "metadata_only":
            return harnessLabel(locale.value, "attachmentMetadataOnly");
        case "missing":
            return harnessLabel(locale.value, "attachmentMissing");
        case "rejected":
            return harnessLabel(locale.value, "attachmentRejected");
        default:
            return value;
    }
}

function attachmentName(attachment: HarnessAttachmentView): string {
    return attachment.originalName || attachment.sourceRef;
}

function typedLocale(): HarnessLocale {
    return locale.value === "en" ? "en" : "zh";
}
</script>

<template>
    <section class="harness-detail" data-testid="harness-session-detail">
        <div class="harness-detail__bar">
            <button type="button" class="harness-link" @click="emit('back')">
                {{ harnessLabel(locale, "backToList") }}
            </button>
            <span class="harness-kind">{{ detail.session.sourceKind }}</span>
        </div>
        <header class="harness-detail__header">
            <h2>{{ detail.session.title || detail.session.sourceSessionId }}</h2>
            <HarnessCompletenessBadges
                :completeness="detail.session.completeness"
                :unverified="detail.session.unverified"
                :metadata-only="detail.session.metadataOnly"
                :format-family="detail.session.formatFamily"
                :format-version="detail.session.formatVersion"
                :adapter-version="detail.session.adapterVersion"
            />
        </header>
        <dl class="harness-facts">
            <div>
                <dt>{{ harnessLabel(locale, "sourceSession") }}</dt>
                <dd class="harness-mono">{{ detail.session.sourceSessionId }}</dd>
            </div>
            <div>
                <dt>{{ harnessLabel(locale, "startedAt") }}</dt>
                <dd>{{ formatTimestamp(detail.session.startedAt, typedLocale()) }}</dd>
            </div>
            <div>
                <dt>{{ harnessLabel(locale, "endedAt") }}</dt>
                <dd>{{ formatTimestamp(detail.session.endedAt, typedLocale()) }}</dd>
            </div>
            <div>
                <dt>{{ harnessLabel(locale, "cwd") }}</dt>
                <dd class="harness-mono">{{ detail.session.cwdLabel || "—" }}</dd>
            </div>
            <div>
                <dt>{{ harnessLabel(locale, "visibility") }}</dt>
                <dd>{{ detail.session.visibility }}</dd>
            </div>
            <div>
                <dt>{{ harnessLabel(locale, "lastImported") }}</dt>
                <dd>{{ formatTimestamp(detail.session.lastImportedAt, typedLocale()) }}</dd>
            </div>
        </dl>

        <section class="harness-panel">
            <h3 class="harness-panel__title">
                {{ harnessLabel(locale, "eventsTitle") }}
                <span class="harness-count">{{ detail.events.length }}</span>
            </h3>
            <p v-if="detail.events.length === 0" class="harness-muted">
                {{ harnessLabel(locale, "noEvents") }}
            </p>
            <ol v-else class="harness-events">
                <li v-for="event in detail.events" :key="event.eventId" class="harness-event">
                    <div class="harness-event__meta">
                        <span class="harness-event__seq">#{{ event.sequence }}</span>
                        <span v-if="event.role" class="harness-badge">{{ event.role }}</span>
                        <span v-if="event.eventType" class="harness-muted">{{
                            event.eventType
                        }}</span>
                        <span v-if="event.toolName" class="harness-mono">{{ event.toolName }}</span>
                        <span class="harness-muted">
                            {{ formatTimestamp(event.occurredAt, typedLocale()) }}
                        </span>
                    </div>
                    <pre class="harness-event__body">{{ event.contentText }}</pre>
                    <div v-if="event.attachments.length" class="harness-attachments">
                        <span class="harness-muted">{{ harnessLabel(locale, "attachments") }}</span>
                        <span
                            v-for="attachment in event.attachments"
                            :key="attachment.linkId"
                            class="harness-attachment"
                        >
                            <a
                                v-if="attachment.href"
                                :href="attachment.href"
                                target="_blank"
                                rel="noopener noreferrer"
                            >
                                {{ attachmentName(attachment) }}
                            </a>
                            <span v-else>{{ attachmentName(attachment) }}</span>
                            <span class="harness-badge">
                                {{ attachmentStatusLabel(attachment.status) }}
                            </span>
                        </span>
                    </div>
                </li>
            </ol>
        </section>

        <HarnessDshDetail
            v-if="detail.session.sourceKind === 'dsh'"
            :dsh="detail.dsh ?? ({} as never)"
            :unavailable-reason="detail.dshUnavailableReason"
        />
    </section>
</template>

<style scoped>
.harness-detail {
    display: grid;
    gap: 1rem;
}

.harness-detail__bar {
    display: flex;
    gap: 0.75rem;
    align-items: center;
}

.harness-link {
    padding: 0;
    border: 0;
    background: none;
    color: var(--accent-text, #3347a8);
    cursor: pointer;
    font: inherit;
}

.harness-kind {
    border-radius: 0.35rem;
    padding: 0.1rem 0.4rem;
    background: var(--accent-surface, #eef2ff);
    color: var(--accent-text, #3347a8);
    font-size: 0.75rem;
}

.harness-detail__header {
    display: grid;
    gap: 0.5rem;
}

.harness-detail__header h2 {
    margin: 0;
    font-size: 1.25rem;
    overflow-wrap: anywhere;
}

.harness-facts {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(13rem, 1fr));
    gap: 0.65rem;
    margin: 0;
}

.harness-facts div {
    display: grid;
    gap: 0.15rem;
}

.harness-facts dt {
    color: var(--text-secondary, #5c6673);
    font-size: 0.75rem;
}

.harness-facts dd {
    margin: 0;
    font-size: 0.85rem;
    overflow-wrap: anywhere;
}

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

.harness-count,
.harness-muted {
    color: var(--text-secondary, #5c6673);
    font-size: 0.8rem;
}

.harness-events {
    display: grid;
    gap: 0.6rem;
    margin: 0;
    padding: 0;
    list-style: none;
}

.harness-event {
    display: grid;
    gap: 0.4rem;
    padding: 0.65rem;
    border: 1px solid var(--border-subtle, #e4e7ec);
    border-radius: 0.55rem;
}

.harness-event__meta {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem 0.7rem;
    align-items: baseline;
}

.harness-event__seq {
    font-weight: 600;
    font-size: 0.8rem;
}

.harness-event__body {
    margin: 0;
    max-height: 28rem;
    overflow: auto;
    white-space: pre-wrap;
    overflow-wrap: anywhere;
    font-family: var(--font-mono, monospace);
    font-size: 0.78rem;
    line-height: 1.5;
}

.harness-attachments {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem 0.8rem;
    align-items: center;
}

.harness-attachment {
    display: inline-flex;
    gap: 0.35rem;
    align-items: center;
    font-size: 0.8rem;
}

.harness-attachment a {
    color: var(--accent-text, #3347a8);
}

.harness-badge {
    border: 1px solid var(--border-subtle, #d7dce2);
    border-radius: 999px;
    padding: 0.05rem 0.45rem;
    font-size: 0.72rem;
}

.harness-mono {
    font-family: var(--font-mono, monospace);
    font-size: 0.78rem;
}
</style>
