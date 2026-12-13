<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import HarnessDetectionPanel from "../components/HarnessDetectionPanel.vue";
import HarnessImportWizard from "../components/HarnessImportWizard.vue";
import HarnessSessionDetail from "../components/HarnessSessionDetail.vue";
import HarnessSessionList from "../components/HarnessSessionList.vue";
import { harnessLabel } from "../lib/harnessHistoryLabels";
import {
    browseHarnessHistory,
    readHarnessSession,
    runHarnessImport,
    type BrowseParams,
    type HarnessCatalogView,
    type HarnessImportReport,
    type HarnessSessionDetailView,
} from "../lib/harnessHistoryWire";

const { locale } = useI18n();
const catalog = ref<HarnessCatalogView | null>(null);
const loading = ref(false);
const loadError = ref("");
const filters = ref<BrowseParams>({});
const selectedSessionId = ref<string | null>(null);
const detail = ref<HarnessSessionDetailView | null>(null);
const detailLoading = ref(false);
const detailError = ref("");
const importSourceKind = ref("");
const importReport = ref<HarnessImportReport | null>(null);
const importBusy = ref<"detect" | "preview" | "import" | null>(null);
const importError = ref("");

const isEmpty = computed(
    () =>
        catalog.value !== null &&
        catalog.value.sessions.length === 0 &&
        catalog.value.sources.length === 0 &&
        catalog.value.detections.length === 0,
);
const sourceKinds = computed(() => {
    const kinds = new Map<string, { sourceKind: string; label: string; configured: boolean }>();
    for (const source of catalog.value?.sources ?? []) {
        kinds.set(source.sourceKind, {
            sourceKind: source.sourceKind,
            label: source.label,
            configured: true,
        });
    }
    for (const detection of catalog.value?.detections ?? []) {
        if (!detection.sourceKind || kinds.has(detection.sourceKind)) continue;
        kinds.set(detection.sourceKind, {
            sourceKind: detection.sourceKind,
            label: detection.sourceKind,
            configured: false,
        });
    }
    return [...kinds.values()];
});

function problemMessage(cause: unknown, fallback: string): string {
    const code = (cause as { problem?: { code?: string; detail?: string } } | null)?.problem;
    if (
        code?.code === "HARNESS_ADAPTER_UNAVAILABLE" ||
        code?.code === "HARNESS_SOURCE_UNAVAILABLE"
    ) {
        return harnessLabel(locale.value, "errorUnavailable");
    }
    if (code?.code === "HARNESS_SOURCE_KIND_REQUIRED") {
        return harnessLabel(locale.value, "importNeedsSource");
    }
    return code?.detail || fallback;
}

watch(sourceKinds, (options) => {
    if (!importSourceKind.value) {
        if (options.length === 1) importSourceKind.value = options[0].sourceKind;
        return;
    }
    if (!options.some((option) => option.sourceKind === importSourceKind.value)) {
        importSourceKind.value = options.length === 1 ? options[0].sourceKind : "";
    }
});

watch(importSourceKind, () => {
    importReport.value = null;
    importError.value = "";
});

async function load(): Promise<void> {
    loading.value = true;
    loadError.value = "";
    try {
        catalog.value = await browseHarnessHistory(filters.value);
        if (
            selectedSessionId.value &&
            !catalog.value.sessions.some((session) => session.sessionId === selectedSessionId.value)
        ) {
            selectedSessionId.value = null;
            detail.value = null;
        }
    } catch (cause) {
        loadError.value = problemMessage(cause, harnessLabel(locale.value, "loadFailed"));
    } finally {
        loading.value = false;
    }
}

async function openSession(sessionId: string): Promise<void> {
    selectedSessionId.value = sessionId;
    detailLoading.value = true;
    detailError.value = "";
    try {
        detail.value = await readHarnessSession(sessionId, true);
    } catch (cause) {
        detail.value = null;
        detailError.value = problemMessage(cause, harnessLabel(locale.value, "loadFailed"));
    } finally {
        detailLoading.value = false;
    }
}

function backToList(): void {
    selectedSessionId.value = null;
    detail.value = null;
    detailError.value = "";
}

function applyFilters(): void {
    void load();
}

function resetFilters(): void {
    filters.value = {};
    void load();
}

async function previewImport(): Promise<void> {
    if (sourceKinds.value.length > 1 && !importSourceKind.value) {
        importError.value = harnessLabel(locale.value, "importNeedsSource");
        return;
    }
    importBusy.value = "preview";
    importError.value = "";
    try {
        importReport.value = await runHarnessImport(importSourceKind.value || undefined, true);
    } catch (cause) {
        importReport.value = null;
        importError.value = problemMessage(cause, harnessLabel(locale.value, "errorFallback"));
    } finally {
        importBusy.value = null;
    }
}

async function runImport(): Promise<void> {
    if (importReport.value?.dryRun !== true) return;
    importBusy.value = "import";
    importError.value = "";
    try {
        importReport.value = await runHarnessImport(importSourceKind.value || undefined, false);
        await load();
    } catch (cause) {
        importError.value = problemMessage(cause, harnessLabel(locale.value, "errorFallback"));
    } finally {
        importBusy.value = null;
    }
}

onMounted(() => {
    void load();
});
</script>

<template>
    <div class="harness-page" data-testid="harness-history-view">
        <header class="harness-page__head">
            <div>
                <h1>{{ harnessLabel(locale, "pageTitle") }}</h1>
                <p>{{ harnessLabel(locale, "pageSubtitle") }}</p>
            </div>
            <button type="button" class="harness-button" :disabled="loading" @click="load">
                {{ loading ? harnessLabel(locale, "loading") : harnessLabel(locale, "refresh") }}
            </button>
        </header>

        <HarnessImportWizard
            v-model:source-kind="importSourceKind"
            :sources="sourceKinds"
            :report="importReport"
            :busy="importBusy"
            :error="importError"
            @preview="previewImport"
            @import="runImport"
        />

        <p v-if="loadError" class="harness-error">
            {{ loadError }}
            <button type="button" class="harness-link" @click="load">
                {{ harnessLabel(locale, "retry") }}
            </button>
        </p>

        <section v-if="isEmpty" class="harness-empty" data-testid="harness-empty">
            <h2>{{ harnessLabel(locale, "emptyTitle") }}</h2>
            <p>{{ harnessLabel(locale, "emptyBody") }}</p>
        </section>

        <template v-else>
            <!--
                查询过滤表单：三个控件的值只拼 `browseHarnessHistory` 的检索参数，没有逐字段校验规则，
                非法值由查询构造忽略/报错，故按 `check-form-validation.mjs` 的判据显式标 `data-form-kind="filter"`。
            -->
            <form class="harness-filters" data-form-kind="filter" @submit.prevent="applyFilters">
                <label class="harness-field">
                    <span>{{ harnessLabel(locale, "sourceKind") }}</span>
                    <select v-model="filters.sourceKind">
                        <option value="">{{ harnessLabel(locale, "allSources") }}</option>
                        <option
                            v-for="source in sourceKinds"
                            :key="source.sourceKind"
                            :value="source.sourceKind"
                        >
                            {{ source.sourceKind }}
                        </option>
                    </select>
                </label>
                <label class="harness-field">
                    <span>{{ harnessLabel(locale, "project") }}</span>
                    <input v-model="filters.project" type="search" />
                </label>
                <label class="harness-field">
                    <span>{{ harnessLabel(locale, "role") }}</span>
                    <select v-model="filters.role">
                        <option value="">—</option>
                        <option value="user">user</option>
                        <option value="assistant">assistant</option>
                        <option value="tool">tool</option>
                        <option value="system">system</option>
                    </select>
                </label>
                <button type="submit" class="harness-button">
                    {{ harnessLabel(locale, "filter") }}
                </button>
                <button type="button" class="harness-button" @click="resetFilters">
                    {{ harnessLabel(locale, "resetFilters") }}
                </button>
            </form>

            <dl v-if="catalog" class="harness-stats">
                <div>
                    <dt>{{ harnessLabel(locale, "statsSources") }}</dt>
                    <dd>{{ catalog.stats.sourceCount }}</dd>
                </div>
                <div>
                    <dt>{{ harnessLabel(locale, "statsSessions") }}</dt>
                    <dd>{{ catalog.stats.sessionCount }}</dd>
                </div>
                <div>
                    <dt>{{ harnessLabel(locale, "statsMetadata") }}</dt>
                    <dd>{{ catalog.stats.metadataOnlyCount }}</dd>
                </div>
                <div>
                    <dt>{{ harnessLabel(locale, "statsUnverified") }}</dt>
                    <dd>{{ catalog.stats.unverifiedCount }}</dd>
                </div>
            </dl>

            <p v-if="loading" class="harness-muted">
                {{ harnessLabel(locale, "loading") }}
            </p>

            <div v-else-if="selectedSessionId" class="harness-detail-shell">
                <p v-if="detailLoading" class="harness-muted">
                    {{ harnessLabel(locale, "loading") }}
                </p>
                <p v-else-if="detailError" class="harness-error">{{ detailError }}</p>
                <HarnessSessionDetail v-else-if="detail" :detail="detail" @back="backToList" />
            </div>

            <div v-else class="harness-columns">
                <HarnessSessionList :sessions="catalog?.sessions ?? []" @select="openSession" />
                <HarnessDetectionPanel :detections="catalog?.detections ?? []" />
            </div>
        </template>
    </div>
</template>

<style scoped>
.harness-page {
    display: grid;
    gap: 1rem;
    padding: 1rem;
    color: var(--text-primary, #1c2430);
}

.harness-page__head {
    display: flex;
    flex-wrap: wrap;
    gap: 0.75rem;
    align-items: start;
    justify-content: space-between;
}

.harness-page__head h1 {
    margin: 0 0 0.25rem;
    font-size: 1.4rem;
}

.harness-page__head p {
    margin: 0;
    color: var(--text-secondary, #5c6673);
    font-size: 0.86rem;
}

.harness-button {
    padding: 0.45rem 0.85rem;
    border: 1px solid var(--border-subtle, #cbd2db);
    border-radius: 0.45rem;
    background: var(--surface-base, #fff);
    color: inherit;
    cursor: pointer;
}

.harness-button:disabled {
    cursor: not-allowed;
    opacity: 0.55;
}

.harness-link {
    padding: 0;
    border: 0;
    background: none;
    color: var(--accent-text, #3347a8);
    cursor: pointer;
    font: inherit;
}

.harness-error {
    margin: 0;
    color: var(--danger-text, #9f1d1d);
    font-size: 0.84rem;
}

.harness-muted {
    margin: 0;
    color: var(--text-secondary, #5c6673);
    font-size: 0.84rem;
}

.harness-empty {
    display: grid;
    gap: 0.4rem;
    padding: 2rem 1rem;
    text-align: center;
    border: 1px dashed var(--border-subtle, #cbd2db);
    border-radius: 0.75rem;
}

.harness-empty h2 {
    margin: 0;
    font-size: 1.1rem;
}

.harness-empty p {
    margin: 0;
    color: var(--text-secondary, #5c6673);
}

.harness-filters {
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

.harness-field select,
.harness-field input {
    min-width: 10rem;
    padding: 0.4rem 0.5rem;
    border: 1px solid var(--border-subtle, #cbd2db);
    border-radius: 0.45rem;
    background: var(--surface-base, #fff);
    color: inherit;
}

.harness-stats {
    display: flex;
    flex-wrap: wrap;
    gap: 0.75rem 1.5rem;
    margin: 0;
}

.harness-stats div {
    display: grid;
    gap: 0.1rem;
}

.harness-stats dt {
    color: var(--text-secondary, #5c6673);
    font-size: 0.72rem;
}

.harness-stats dd {
    margin: 0;
    font-size: 1.1rem;
    font-weight: 600;
}

.harness-columns {
    display: grid;
    grid-template-columns: minmax(0, 1.35fr) minmax(0, 0.65fr);
    gap: 1rem;
    align-items: start;
}

.harness-detail-shell {
    display: grid;
    gap: 0.5rem;
}

@media (max-width: 900px) {
    .harness-columns {
        grid-template-columns: 1fr;
    }
}
</style>
