<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { harnessLabel } from "../lib/harnessHistoryLabels";
import type { HarnessImportReport, HarnessSourceOption } from "../lib/harnessHistoryWire";

const props = defineProps<{
    sources: HarnessSourceOption[];
    sourceKind: string;
    report: HarnessImportReport | null;
    busy: "detect" | "preview" | "import" | null;
    error: string;
}>();
const emit = defineEmits<{
    "update:sourceKind": [value: string];
    preview: [];
    import: [];
}>();
const { locale } = useI18n();

const needsSource = computed(() => props.sources.length > 1 && !props.sourceKind);
const noKnownAdapter = computed(() => props.sources.length === 0);
const previewDisabled = computed(() => props.busy !== null || needsSource.value);
function sourceOptionLabel(source: HarnessSourceOption): string {
    const suffix = source.configured ? "" : ` (${harnessLabel(locale.value, "detectedOnly")})`;
    return `${source.sourceKind} — ${source.label}${suffix}`;
}
const busyLabel = computed(() => {
    if (props.busy === "detect") return harnessLabel(locale.value, "detecting");
    if (props.busy === "preview") return harnessLabel(locale.value, "previewing");
    if (props.busy === "import") return harnessLabel(locale.value, "importing");
    return "";
});
</script>

<template>
    <section class="harness-import" data-testid="harness-import-wizard">
        <h2 class="harness-import__title">{{ harnessLabel(locale, "pageTitle") }}</h2>
        <p class="harness-muted">{{ harnessLabel(locale, "importHint") }}</p>
        <div class="harness-import__controls">
            <label class="harness-field">
                <span>{{ harnessLabel(locale, "sourceKind") }}</span>
                <select
                    :value="sourceKind"
                    :disabled="busy !== null"
                    @change="emit('update:sourceKind', ($event.target as HTMLSelectElement).value)"
                >
                    <option value="">
                        {{
                            harnessLabel(locale, sources.length > 1 ? "chooseSource" : "allSources")
                        }}
                    </option>
                    <option
                        v-for="source in sources"
                        :key="source.sourceKind"
                        :value="source.sourceKind"
                    >
                        {{ sourceOptionLabel(source) }}
                    </option>
                </select>
            </label>
            <button
                type="button"
                class="harness-button"
                :disabled="previewDisabled"
                data-testid="harness-preview"
                @click="emit('preview')"
            >
                {{ busy === "preview" ? busyLabel : harnessLabel(locale, "preview") }}
            </button>
            <button
                type="button"
                class="harness-button harness-button--primary"
                :disabled="busy !== null || !report || report.dryRun !== true"
                data-testid="harness-import"
                @click="emit('import')"
            >
                {{ busy === "import" ? busyLabel : harnessLabel(locale, "import") }}
            </button>
        </div>
        <p class="harness-muted">{{ harnessLabel(locale, "detectHint") }}</p>
        <p v-if="needsSource" class="harness-warning">
            {{ harnessLabel(locale, "importNeedsSource") }}
        </p>
        <p v-if="noKnownAdapter" class="harness-muted" data-testid="harness-no-adapter">
            {{ harnessLabel(locale, "noAdapterKnown") }}
        </p>
        <p v-if="error" class="harness-error">{{ error }}</p>
        <div v-if="report" class="harness-report" data-testid="harness-import-report">
            <h3>{{ harnessLabel(locale, "importResult") }}</h3>
            <dl class="harness-report__counts">
                <div>
                    <dt>{{ harnessLabel(locale, "listed") }}</dt>
                    <dd>{{ report.listed }}</dd>
                </div>
                <div>
                    <dt>{{ harnessLabel(locale, "imported") }}</dt>
                    <dd>{{ report.imported }}</dd>
                </div>
                <div>
                    <dt>{{ harnessLabel(locale, "skipped") }}</dt>
                    <dd>{{ report.skipped }}</dd>
                </div>
                <div>
                    <dt>{{ harnessLabel(locale, "failed") }}</dt>
                    <dd>{{ report.failed }}</dd>
                </div>
            </dl>
            <ul v-if="report.outcomes.length" class="harness-report__outcomes">
                <li v-for="outcome in report.outcomes" :key="outcome.sourceSessionId">
                    <span class="harness-mono">{{ outcome.sourceSessionId }}</span>
                    <span class="harness-badge">{{ outcome.status }}</span>
                    <span v-if="outcome.errorCode" class="harness-error">{{
                        outcome.errorCode
                    }}</span>
                </li>
            </ul>
            <div v-if="report.issues.length" class="harness-report__issues">
                <h4>{{ harnessLabel(locale, "issues") }}</h4>
                <ul>
                    <li
                        v-for="issue in report.issues"
                        :key="`${issue.sourceSessionId}:${issue.code}`"
                    >
                        <span class="harness-mono">{{ issue.code }}</span>
                        <span>{{ issue.detail }}</span>
                    </li>
                </ul>
            </div>
        </div>
    </section>
</template>

<style scoped>
.harness-import {
    display: grid;
    gap: 0.65rem;
    padding: 1rem;
    border: 1px solid var(--border-subtle, #d7dce2);
    border-radius: 0.75rem;
    background: var(--surface-raised, #fff);
}

.harness-import__title {
    margin: 0;
    font-size: 1.1rem;
}

.harness-muted {
    margin: 0;
    color: var(--text-secondary, #5c6673);
    font-size: 0.82rem;
}

.harness-import__controls {
    display: flex;
    flex-wrap: wrap;
    gap: 0.6rem;
    align-items: end;
}

.harness-field {
    display: grid;
    gap: 0.25rem;
    font-size: 0.8rem;
}

.harness-field select {
    min-width: 14rem;
    padding: 0.4rem 0.5rem;
    border: 1px solid var(--border-subtle, #cbd2db);
    border-radius: 0.45rem;
    background: var(--surface-base, #fff);
    color: inherit;
}

.harness-button {
    padding: 0.45rem 0.85rem;
    border: 1px solid var(--border-subtle, #cbd2db);
    border-radius: 0.45rem;
    background: var(--surface-base, #fff);
    color: inherit;
    cursor: pointer;
}

.harness-button--primary {
    border-color: var(--accent-border, #5b7cfa);
    background: var(--accent-surface, #eef2ff);
    color: var(--accent-text, #3347a8);
}

.harness-button:disabled {
    cursor: not-allowed;
    opacity: 0.55;
}

.harness-warning {
    margin: 0;
    color: var(--warning-text, #7a5200);
    font-size: 0.82rem;
}

.harness-error {
    margin: 0;
    color: var(--danger-text, #9f1d1d);
    font-size: 0.82rem;
}

.harness-report {
    display: grid;
    gap: 0.5rem;
    padding-top: 0.5rem;
    border-top: 1px solid var(--border-subtle, #e4e7ec);
}

.harness-report h3,
.harness-report h4 {
    margin: 0;
    font-size: 0.9rem;
}

.harness-report__counts {
    display: flex;
    flex-wrap: wrap;
    gap: 0.75rem 1.25rem;
    margin: 0;
}

.harness-report__counts div {
    display: grid;
    gap: 0.1rem;
}

.harness-report__counts dt {
    color: var(--text-secondary, #5c6673);
    font-size: 0.72rem;
}

.harness-report__counts dd {
    margin: 0;
    font-weight: 600;
}

.harness-report__outcomes,
.harness-report__issues ul {
    display: grid;
    gap: 0.3rem;
    margin: 0;
    padding: 0;
    list-style: none;
    font-size: 0.8rem;
}

.harness-report__outcomes li,
.harness-report__issues li {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem 0.75rem;
    align-items: baseline;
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
