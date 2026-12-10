<script setup lang="ts">
import { onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { EditorView, keymap, lineNumbers } from "@codemirror/view";
import { foldGutter, foldKeymap } from "@codemirror/language";
import { json } from "@codemirror/lang-json";
import { Copy } from "@lucide/vue";
import { toast } from "vue-sonner";
import { Button } from "@/components/ui/button";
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
const { t } = useI18n();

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

async function copySource(): Promise<void> {
    try {
        await navigator.clipboard.writeText(formatted.value);
        toast.success(t("resources.modelTemplates.copyJsonSuccess"));
    } catch {
        toast.error(t("resources.modelTemplates.copyJsonFailed"));
    }
}

onMounted(() => {
    mount(host.value);
});
</script>

<template>
    <div class="overflow-hidden rounded-md border bg-background">
        <div class="flex items-center justify-end border-b bg-muted/20 px-2 py-1">
            <Button
                type="button"
                variant="ghost"
                size="sm"
                :aria-label="t('resources.modelTemplates.copyJson')"
                :title="t('resources.modelTemplates.copyJson')"
                :data-testid="`${testId}-copy`"
                @click="copySource"
            >
                <Copy class="mr-1 size-3.5" aria-hidden="true" />
                {{ t("resources.modelTemplates.copyJson") }}
            </Button>
        </div>
        <div
            ref="host"
            :data-testid="testId"
            class="max-h-[70vh] min-h-24 overflow-auto font-mono text-xs"
        ></div>
    </div>
</template>
