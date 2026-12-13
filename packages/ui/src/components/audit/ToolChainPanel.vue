<script setup lang="ts">
import { computed } from "vue";
import { useT } from "@/i18n/useT";
import type { I18nKey } from "@/i18n/generated/I18nKey";
import { ChevronRight } from "@lucide/vue";
import { StatusBadge } from "@/components/ui/badge";
import { formatDateTime } from "@/lib/dateFormat";
import type { AuditEntry } from "@/types";
import {
    buildToolChain,
    countToolChainSteps,
    type ToolChainStep,
    type ToolChainStepKind,
} from "./toolChainPresentation";

/**
 * read-only rendering of the `tool_search → tool_call` chain.
 *
 * <p>Uses the audit rows the caller already loaded (`mcp_invocation`); this panel never issues
 * its own request and never invents a second audit surface. Search/load/call/reject are
 * presentation classes on the existing row (see `toolChainPresentation`).</p>
 */
const props = withDefaults(
    defineProps<{
        entries: readonly AuditEntry[];
        loading?: boolean;
    }>(),
    { loading: false },
);

const t = useT();

const steps = computed<ToolChainStep[]>(() => buildToolChain(props.entries));
const counts = computed(() => countToolChainSteps(steps.value));

const STEP_LABEL_KEYS: Record<ToolChainStepKind, I18nKey> = {
    search: "auditPanels.toolChainStepSearch",
    load: "auditPanels.toolChainStepLoad",
    call: "auditPanels.toolChainStepCall",
    reject: "auditPanels.toolChainStepReject",
    unknown: "auditPanels.toolChainStepUnknown",
};

const STEP_TONES = {
    search: "info",
    load: "accent",
    call: "neutral",
    reject: "danger",
    unknown: "neutral",
} as const;

const SUMMARY_STEPS: readonly ToolChainStepKind[] = ["search", "load", "call", "reject"];

function time(value: string | null): string {
    return formatDateTime(value, t("settings.auditNotAvailable"));
}
</script>

<template>
    <section data-testid="tool-chain-panel" class="space-y-3">
        <header class="space-y-1">
            <h2 class="text-base font-medium">{{ t("auditPanels.toolChainTitle") }}</h2>
            <p class="text-xs leading-5 text-muted-foreground">
                {{ t("auditPanels.toolChainSubtitle") }}
            </p>
        </header>

        <p v-if="loading" data-testid="tool-chain-loading" class="text-sm text-muted-foreground">
            {{ t("auditPanels.toolChainLoading") }}
        </p>
        <div
            v-else-if="steps.length === 0"
            data-testid="tool-chain-empty"
            class="rounded-md border border-dashed px-3 py-4 text-sm text-muted-foreground"
        >
            {{ t("auditPanels.toolChainEmpty") }}
        </div>
        <template v-else>
            <div
                data-testid="tool-chain-counts"
                class="flex flex-wrap gap-2 text-xs text-muted-foreground"
            >
                <span
                    v-for="kind in SUMMARY_STEPS"
                    :key="kind"
                    class="rounded-full border px-2 py-0.5"
                    :data-testid="`tool-chain-count-${kind}`"
                >
                    {{ t(STEP_LABEL_KEYS[kind]) }} · {{ counts[kind] }}
                </span>
            </div>

            <ol class="space-y-1" data-testid="tool-chain-steps">
                <li
                    v-for="(step, index) in steps"
                    :key="step.id"
                    class="flex items-start gap-2 rounded-md border px-3 py-2 text-sm"
                    :data-testid="`tool-chain-step-${step.id}`"
                    :data-step-kind="step.kind"
                >
                    <span
                        class="mt-0.5 shrink-0 font-mono text-[11px] text-muted-foreground"
                        aria-hidden="true"
                    >
                        {{ index + 1 }}
                    </span>
                    <ChevronRight
                        v-if="index < steps.length - 1"
                        class="mt-0.5 size-3 shrink-0 text-muted-foreground"
                        aria-hidden="true"
                    />
                    <div class="min-w-0 flex-1 space-y-1">
                        <div class="flex flex-wrap items-center gap-2">
                            <StatusBadge
                                :tone="STEP_TONES[step.kind]"
                                :label="t(STEP_LABEL_KEYS[step.kind])"
                            />
                            <span v-if="step.name" class="min-w-0 break-all font-medium">
                                {{ step.name }}
                            </span>
                            <span
                                v-if="step.provenance === 'derived'"
                                class="text-[11px] text-muted-foreground"
                                :title="t('auditPanels.toolChainDerivedHint')"
                            >
                                {{ t("auditPanels.toolChainDerived") }}
                            </span>
                            <span class="ml-auto shrink-0 text-xs text-muted-foreground">
                                {{ time(step.createdAt) }}
                            </span>
                        </div>
                        <p v-if="step.kind === 'search'" class="text-xs text-muted-foreground">
                            {{
                                step.query
                                    ? t(
                                          step.provenance === "structured"
                                              ? "auditPanels.toolChainSearchQueryHash"
                                              : "auditPanels.toolChainSearchQuery",
                                          { query: step.query },
                                      )
                                    : t("auditPanels.toolChainSearchNoQuery")
                            }}
                        </p>
                        <p
                            v-if="step.fingerprint"
                            class="break-all font-mono text-[11px] text-muted-foreground"
                        >
                            {{
                                t("auditPanels.toolChainSchema", {
                                    fingerprint: step.fingerprint,
                                })
                            }}
                        </p>
                        <p
                            v-else-if="step.kind === 'load' || step.kind === 'call'"
                            class="text-xs text-muted-foreground"
                        >
                            {{ t("auditPanels.toolChainSchemaMissing") }}
                        </p>
                        <p
                            v-if="step.kind === 'reject' && step.reason"
                            class="break-all text-xs text-destructive"
                        >
                            {{ t("auditPanels.toolChainReason", { reason: step.reason }) }}
                        </p>
                    </div>
                </li>
            </ol>
        </template>
    </section>
</template>
