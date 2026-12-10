<script setup lang="ts">
/**
 * PLAN-0688 T1.3: shared raw Arguments/Result block for the dedicated cards.
 *
 * Expansion and the 2000-character result preview live here, so each card passes
 * only the raw strings. The generic ToolCallCard keeps its diagnostics-coupled
 * raw block because its visibility rule is different.
 */
import { computed } from "vue";
import { ChevronDown } from "@lucide/vue";
import { useI18n } from "vue-i18n";
import ToolOutputBlock from "./ToolOutputBlock.vue";

const props = defineProps<{
    argumentsText: string;
    resultText: string | null;
    showResult: boolean;
}>();

const rawExpanded = defineModel<boolean>("expanded", { default: false });
const { t } = useI18n();
const rawResultText = computed(() => props.resultText ?? "");
</script>

<template>
    <div class="border-t border-border/60 pt-1.5">
        <button
            type="button"
            class="flex items-center gap-1 text-xs text-muted-foreground hover:text-foreground"
            :aria-expanded="rawExpanded"
            data-testid="raw-output-toggle"
            @click="rawExpanded = !rawExpanded"
        >
            <ChevronDown
                class="size-3 transition-transform"
                :class="rawExpanded ? 'rotate-180' : ''"
                aria-hidden="true"
            />
            {{ t("chat.toolRawOutput") }}
        </button>
        <div v-if="rawExpanded" class="mt-1.5 space-y-2 font-mono text-muted-foreground">
            <div>
                <div class="mb-1 font-medium text-foreground">Arguments</div>
                <ToolOutputBlock :text="argumentsText" testid="raw-arguments" />
            </div>
            <div v-if="showResult">
                <div class="mb-1 font-medium text-foreground">Result</div>
                <ToolOutputBlock :text="rawResultText" testid="raw-result" />
            </div>
        </div>
    </div>
</template>
