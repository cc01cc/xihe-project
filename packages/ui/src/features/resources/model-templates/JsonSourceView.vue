<script setup lang="ts">
import { onMounted, ref, watch } from "vue";
import { EditorView, keymap, lineNumbers } from "@codemirror/view";
import { foldGutter, foldKeymap } from "@codemirror/language";
import { json } from "@codemirror/lang-json";
import { useCodeMirror } from "../../../composables/useCodeMirror";
import { buildJsonHighlighting } from "../../../components/settings/jsonFieldHighlight";
import { prettyBody } from "./templateLibrary";

/**
 * Read-only JSON source with line numbers, syntax highlighting and fold gutters.
 *
 * <p>This is deliberately separate from `JsonFieldEditor`: the detail page must not expose
 * format/reset/insert-variable controls, and the raw document is formatted once for display.</p>
 */
const props = defineProps<{
    value: string;
    testId: string;
}>();

const formatted = ref(prettyBody(props.value));
const readonly = ref(true);

watch(
    () => props.value,
    (next) => {
        formatted.value = prettyBody(next);
    },
);

const host = ref<HTMLElement | null>(null);
const { mount } = useCodeMirror({
    modelValue: formatted,
    readonly,
    extensions: [
        lineNumbers(),
        foldGutter(),
        keymap.of(foldKeymap),
        json(),
        ...buildJsonHighlighting(),
        EditorView.lineWrapping,
    ],
});

onMounted(() => {
    mount(host.value);
});
</script>

<template>
    <div
        ref="host"
        :data-testid="testId"
        class="max-h-80 min-h-24 overflow-auto rounded-md border bg-background font-mono text-xs"
    ></div>
</template>
