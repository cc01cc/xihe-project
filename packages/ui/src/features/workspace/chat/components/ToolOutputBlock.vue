<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { logger } from "../../../../lib/logger";

const props = withDefaults(
    defineProps<{
        text: string;
        testid: string;
        maxChars?: number;
        maxLines?: number;
        wireTruncated?: boolean;
        wireBytes?: number;
        emptyLabel?: string;
        preClass?: string;
        truncatedTestid?: string;
        truncatedHint?: string;
    }>(),
    {
        maxChars: 2000,
        maxLines: undefined,
        wireTruncated: false,
        wireBytes: undefined,
        emptyLabel: "",
        preClass: "",
        truncatedTestid: undefined,
        truncatedHint: "",
    },
);

const { t } = useI18n();
const charLimit = ref(props.maxChars);
const lineLimit = ref(props.maxLines ?? Number.POSITIVE_INFINITY);
const copied = ref(false);
let copiedTimer: ReturnType<typeof setTimeout> | null = null;

const lineLimited = computed(() => {
    if (!Number.isFinite(lineLimit.value)) return props.text;
    return props.text.split("\n").slice(0, lineLimit.value).join("\n");
});
const visibleText = computed(() => lineLimited.value.slice(0, charLimit.value));
const hasMore = computed(() => visibleText.value !== props.text);
const truncated = computed(() => hasMore.value || props.wireTruncated);

watch(
    () => [props.text, props.maxChars, props.maxLines],
    () => {
        charLimit.value = props.maxChars;
        lineLimit.value = props.maxLines ?? Number.POSITIVE_INFINITY;
    },
);

function loadMore(): void {
    charLimit.value += props.maxChars;
    if (Number.isFinite(lineLimit.value)) lineLimit.value += props.maxLines ?? 0;
}

async function copy(): Promise<void> {
    if (!props.text) return;
    try {
        await navigator.clipboard.writeText(props.text);
        copied.value = true;
        if (copiedTimer !== null) clearTimeout(copiedTimer);
        copiedTimer = setTimeout(() => {
            copied.value = false;
        }, 2000);
    } catch (cause: unknown) {
        logger.warn("Failed to copy tool output", cause);
    }
}
</script>

<template>
    <div class="space-y-1">
        <pre
            class="rounded bg-muted/30 p-2 whitespace-pre-wrap break-all"
            :class="preClass"
            :data-testid="testid"
            >{{ visibleText || emptyLabel }}</pre>
        <div
            class="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-muted-foreground"
            :data-testid="`${testid}-actions`"
        >
            <button
                v-if="hasMore"
                type="button"
                class="rounded border px-1.5 py-0.5 hover:bg-accent"
                :data-testid="`${testid}-more`"
                @click="loadMore"
            >
                {{ t("chat.jobOutputMore") }}
            </button>
            <button
                v-if="text"
                type="button"
                class="rounded border px-1.5 py-0.5 hover:bg-accent"
                :data-testid="`${testid}-copy`"
                @click="copy"
            >
                {{ copied ? t("chat.copied") : t("chat.copy") }}
            </button>
            <p
                v-if="truncated"
                class="min-w-0"
                :data-testid="truncatedTestid ?? `${testid}-truncated`"
            >
                {{ t("chat.toolCard.truncated") }}
                <template v-if="truncatedHint"> · {{ truncatedHint }} </template>
                <template v-if="wireTruncated && wireBytes"> ({{ wireBytes }} bytes) </template>
            </p>
        </div>
    </div>
</template>
