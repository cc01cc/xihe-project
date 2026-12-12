<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { escapeHtml } from "@/lib/escapeHtml";
import { highlightCodeBlock } from "@/composables/useShiki";
import CodeBlock from "../CodeBlock.vue";

export interface CodeToken {
    lang: string;
    text: string;
}

const props = defineProps<{
    token: CodeToken;
}>();

const lang = computed(() => props.token.lang ?? "text"),
    code = computed(() => props.token.text ?? "");
const highlightedHtml = ref("");

// One highlight path serves streaming and settled states alike: the shiki singleton handles
// both, so there is no mid-stream engine switch and no second highlighter lifecycle. The request
// guard keeps a slow in-flight highlight from painting over a newer token state; a failure falls
// back to escaped plain text.
let requestSeq = 0;
watch(
    [code, lang],
    async ([nextCode, nextLang]) => {
        const seq = ++requestSeq;
        const html = await highlightCodeBlock(nextCode, nextLang);
        if (seq !== requestSeq) return;
        highlightedHtml.value = html ?? escapeHtml(nextCode);
    },
    { immediate: true },
);
</script>

<template>
    <CodeBlock :code="code" :lang="lang" :highlighted-html="highlightedHtml" />
</template>
