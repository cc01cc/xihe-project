<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { completenessLabel, formatVersionLabel, harnessLabel } from "../lib/harnessHistoryLabels";

const props = withDefaults(
    defineProps<{
        completeness?: string | null;
        unverified?: boolean;
        metadataOnly?: boolean;
        formatFamily?: string | null;
        formatVersion?: number | null;
        adapterVersion?: string | null;
    }>(),
    {
        completeness: null,
        unverified: false,
        metadataOnly: false,
        formatFamily: null,
        formatVersion: null,
        adapterVersion: null,
    },
);

const { locale } = useI18n();
const completenessText = computed(() => completenessLabel(locale.value, props.completeness));
const formatText = computed(() => formatVersionLabel(props.formatFamily, props.formatVersion));
</script>

<template>
    <span class="harness-badges">
        <span class="harness-badge" data-testid="harness-format">{{ formatText }}</span>
        <span class="harness-badge" :data-completeness="completeness ?? 'unknown'">
            {{ harnessLabel(locale, "completenessLabel") }}: {{ completenessText }}
        </span>
        <span v-if="adapterVersion" class="harness-badge">
            {{ harnessLabel(locale, "adapterLabel") }}: {{ adapterVersion }}
        </span>
        <span
            v-if="metadataOnly || completeness === 'metadata_only'"
            class="harness-badge harness-badge--warn"
            data-testid="harness-metadata-only"
        >
            {{ harnessLabel(locale, "metadataOnly") }}
        </span>
        <span
            v-if="unverified"
            class="harness-badge harness-badge--warn"
            data-testid="harness-unverified"
        >
            {{ harnessLabel(locale, "unverified") }}
        </span>
    </span>
</template>

<style scoped>
.harness-badges {
    display: inline-flex;
    flex-wrap: wrap;
    gap: 0.35rem;
    align-items: center;
}

.harness-badge {
    border: 1px solid var(--border-subtle, #d7dce2);
    border-radius: 999px;
    padding: 0.1rem 0.5rem;
    font-size: 0.75rem;
    line-height: 1.4;
    color: var(--text-secondary, #4d5560);
    background: var(--surface-raised, #f7f8fa);
    white-space: nowrap;
}

.harness-badge--warn {
    border-color: var(--warning-border, #d39a2f);
    color: var(--warning-text, #7a5200);
    background: var(--warning-surface, #fff7e0);
}
</style>
