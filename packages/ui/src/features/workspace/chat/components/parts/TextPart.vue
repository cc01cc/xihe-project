<script setup lang="ts">
import { computed } from "vue";
import MarkdownRender from "markstream-vue";

const props = defineProps<{
    content: string;
    isStreaming?: boolean;
}>();

/**
 * Markdown 标题标记后必须有一个空格，否则 `##标题` 会按普通文本渲染。只归一化围栏代码
 * 之外的 1–6 级标题，且 4 空格缩进是代码块，不碰。
 */
function normalizeMarkdownHeadings(source: string): string {
    if (!/^ {0,3}#{1,6}(?!#)\S/m.test(source)) return source;

    let fence: { marker: string; size: number } | null = null;
    return source
        .split("\n")
        .map((line) => {
            const fenceMatch = /^ {0,3}(`{3,}|~{3,})(.*)$/.exec(line);
            if (fence) {
                const marker = fenceMatch?.[1] ?? "";
                if (
                    marker &&
                    marker[0] === fence.marker &&
                    marker.length >= fence.size &&
                    !(fenceMatch?.[2] ?? "").trim()
                ) {
                    fence = null;
                }
                return line;
            }
            if (fenceMatch) {
                const marker = fenceMatch[1] ?? "";
                fence = { marker: marker[0] ?? "", size: marker.length };
                return line;
            }
            return line.replace(/^( {0,3})(#{1,6})(?!#)(?=\S)/, "$1$2 ");
        })
        .join("\n");
}

const normalizedContent = computed(() => normalizeMarkdownHeadings(props.content));
</script>

<template>
    <MarkdownRender
        class="xihe-chat-markdown"
        mode="chat"
        :content="normalizedContent"
        :final="!isStreaming"
        custom-id="xihe"
    />
</template>
