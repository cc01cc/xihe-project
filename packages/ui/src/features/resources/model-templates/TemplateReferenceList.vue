<script setup lang="ts">
import { computed } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { Link2 } from "@lucide/vue";
import { Badge } from "@/components/ui/badge";
import {
    TEMPLATE_LAYER_LABEL_KEYS,
    TEMPLATE_REFERENCE_LABEL_KEYS,
    type TemplateBindingLayer,
    type TemplateReference,
    type TemplateReferenceKind,
    type TemplateSourceLayer,
} from "./templateLibrary";

const props = withDefaults(
    defineProps<{
        references: TemplateReference[];
        emptyKey?: string;
        noteKey?: string | null;
    }>(),
    {
        emptyKey: "resources.modelTemplates.referencesEmpty",
        noteKey: "resources.modelTemplates.referencesScopeNote",
    },
);

const t = useT();
const runtimeT = useRuntimeT();

const groups = computed(() => {
    const order: TemplateReferenceKind[] = ["connection-default", "model-binding", "session-pin"];
    return order
        .map((kind) => ({
            kind,
            rows: props.references.filter((reference) => reference.kind === kind),
        }))
        .filter((group) => group.rows.length > 0);
});

function bindingLayerLabel(layer: TemplateBindingLayer): string {
    if (layer === "session") return t("resources.modelTemplates.refBindingSession");
    return runtimeT(TEMPLATE_LAYER_LABEL_KEYS[layer]);
}

function templateLayerLabel(layer: TemplateSourceLayer): string {
    return runtimeT(TEMPLATE_LAYER_LABEL_KEYS[layer]);
}

function referenceTitle(reference: TemplateReference): string {
    if (reference.kind === "session-pin") {
        return reference.sessionTitle || reference.sessionId || "—";
    }
    const connection =
        reference.connectionLabel ||
        t("resources.modelTemplates.refConnectionUnknown", {
            id: reference.connectionId ?? "—",
        });
    return reference.model
        ? `${connection} · ${t("resources.modelTemplates.refModel", { model: reference.model })}`
        : connection;
}
</script>

<template>
    <div data-testid="model-template-references" class="space-y-2">
        <p v-if="references.length === 0" class="text-xs text-muted-foreground">
            {{ runtimeT(emptyKey) }}
        </p>
        <div v-for="group in groups" :key="group.kind" class="space-y-1.5">
            <div class="flex items-center gap-1.5 text-xs font-medium text-muted-foreground">
                <Link2 class="size-3.5" aria-hidden="true" />
                {{ runtimeT(TEMPLATE_REFERENCE_LABEL_KEYS[group.kind]) }}
                <Badge variant="outline" class="ml-auto text-[10px]">{{ group.rows.length }}</Badge>
            </div>
            <ul class="space-y-1">
                <li
                    v-for="(reference, index) in group.rows"
                    :key="`${group.kind}-${reference.templateLayer}-${reference.templateId}-${reference.version}-${index}`"
                    data-testid="model-template-reference"
                    class="rounded-md border bg-muted/20 px-3 py-2 text-xs"
                >
                    <div class="flex flex-wrap items-center gap-2">
                        <span class="min-w-0 font-medium">{{ referenceTitle(reference) }}</span>
                        <Badge variant="secondary" class="text-[10px]">
                            {{
                                t("resources.modelTemplates.refVersion", {
                                    version: reference.version,
                                })
                            }}
                        </Badge>
                    </div>
                    <div class="mt-1 flex flex-wrap gap-x-3 gap-y-1 text-muted-foreground">
                        <span>{{
                            t("resources.modelTemplates.refBindingLayer", {
                                layer: bindingLayerLabel(reference.bindingLayer),
                            })
                        }}</span>
                        <span>{{
                            t("resources.modelTemplates.refTemplateLayer", {
                                layer: templateLayerLabel(reference.templateLayer),
                            })
                        }}</span>
                    </div>
                </li>
            </ul>
        </div>
        <p v-if="noteKey" class="text-xs leading-relaxed text-muted-foreground">
            {{ runtimeT(noteKey) }}
        </p>
    </div>
</template>
