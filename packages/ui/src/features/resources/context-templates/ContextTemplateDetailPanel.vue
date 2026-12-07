<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { Blocks, BookOpen, History, Link2, ShieldCheck } from "@lucide/vue";
import { Badge } from "@/components/ui/badge";
import {
    CONTEXT_TEMPLATE_BINDING_LABEL_KEYS,
    CONTEXT_TEMPLATE_LAYER_LABEL_KEYS,
    bindingsForRevision,
    prettyContextTemplateRevision,
    type ContextTemplateBinding,
    type ContextTemplateFamily,
    type ContextTemplateRow,
} from "./contextTemplateLibrary";

const props = defineProps<{
    family: ContextTemplateFamily;
    selectedRevision: ContextTemplateRow;
    familyBindings: ContextTemplateBinding[];
    revisionBindingCounts: Map<number, number>;
}>();

const emit = defineEmits<{
    selectRevision: [version: number];
}>();

const { t } = useI18n();

const layerLabel = computed(() => t(CONTEXT_TEMPLATE_LAYER_LABEL_KEYS[props.family.layer]));
const revisionBindings = computed(() =>
    bindingsForRevision(props.familyBindings, props.selectedRevision),
);
const rawRevision = computed(() => prettyContextTemplateRevision(props.selectedRevision));

function configText(config: Record<string, unknown>): string {
    return JSON.stringify(config, null, 2);
}
</script>

<template>
    <article
        data-testid="context-template-detail"
        class="min-w-0 space-y-4 rounded-lg border bg-background p-4"
    >
        <header class="min-w-0">
            <div class="flex flex-wrap items-center gap-2">
                <h2 class="min-w-0 truncate text-base font-semibold">{{ family.name }}</h2>
                <Badge variant="outline" class="text-[10px]">{{ layerLabel }}</Badge>
                <Badge variant="secondary" class="text-[10px]">
                    {{
                        t("resources.contextTemplates.revisionVersion", {
                            n: selectedRevision.version,
                        })
                    }}
                </Badge>
            </div>
            <p v-if="selectedRevision.description" class="mt-1 text-xs text-muted-foreground">
                {{ selectedRevision.description }}
            </p>
            <p class="mt-1 font-mono text-[11px] break-all text-muted-foreground">
                {{ selectedRevision.id }}
            </p>
        </header>

        <dl class="grid gap-2 rounded-md border bg-muted/20 p-3 text-xs sm:grid-cols-3">
            <div>
                <dt class="text-muted-foreground">
                    {{ t("resources.contextTemplates.revisionCount") }}
                </dt>
                <dd class="mt-0.5 font-medium">{{ family.revisions.length }}</dd>
            </div>
            <div>
                <dt class="text-muted-foreground">
                    {{ t("resources.contextTemplates.componentCountLabel") }}
                </dt>
                <dd class="mt-0.5 font-medium">{{ selectedRevision.components.length }}</dd>
            </div>
            <div>
                <dt class="text-muted-foreground">
                    {{ t("resources.contextTemplates.referenceCountLabel") }}
                </dt>
                <dd class="mt-0.5 font-medium">
                    {{
                        t("resources.contextTemplates.revisionSummary", {
                            selected: revisionBindings.length,
                            total: familyBindings.length,
                        })
                    }}
                </dd>
            </div>
        </dl>

        <section class="space-y-2" :aria-label="t('resources.contextTemplates.revisions')">
            <h3 class="flex items-center gap-1.5 text-sm font-medium">
                <History class="size-4" aria-hidden="true" />
                {{ t("resources.contextTemplates.revisions") }}
            </h3>
            <div class="flex flex-wrap gap-2">
                <button
                    v-for="revision in family.revisions"
                    :key="revision.version"
                    type="button"
                    :data-testid="`context-template-revision-${revision.version}`"
                    :aria-pressed="revision.version === selectedRevision.version"
                    class="rounded-md border px-3 py-2 text-left text-xs transition-colors hover:bg-muted"
                    :class="
                        revision.version === selectedRevision.version
                            ? 'border-primary/40 bg-muted'
                            : 'bg-background'
                    "
                    @click="emit('selectRevision', revision.version)"
                >
                    <span class="block font-medium">{{
                        t("resources.contextTemplates.revisionVersion", { n: revision.version })
                    }}</span>
                    <span class="mt-0.5 block text-muted-foreground">
                        {{
                            t("resources.contextTemplates.referenceCount", {
                                count: revisionBindingCounts.get(revision.version) ?? 0,
                            })
                        }}
                    </span>
                </button>
            </div>
        </section>

        <section class="space-y-2" :aria-label="t('resources.contextTemplates.components')">
            <h3 class="flex items-center gap-1.5 text-sm font-medium">
                <Blocks class="size-4" aria-hidden="true" />
                {{ t("resources.contextTemplates.components") }}
            </h3>
            <div class="space-y-2">
                <details
                    v-for="component in selectedRevision.components"
                    :key="component.instanceId"
                    data-testid="context-template-component"
                    class="rounded-md border px-3 py-2 text-xs"
                >
                    <summary class="cursor-pointer select-none">
                        <span class="font-medium">{{ component.type }}</span>
                        <Badge
                            :variant="component.enabled ? 'secondary' : 'outline'"
                            class="ml-2 text-[10px]"
                        >
                            {{
                                component.enabled
                                    ? t("resources.contextTemplates.componentEnabled")
                                    : t("resources.contextTemplates.componentDisabled")
                            }}
                        </Badge>
                        <span
                            class="mt-0.5 block font-mono text-[10px] break-all text-muted-foreground"
                        >
                            {{ component.instanceId }}
                        </span>
                    </summary>
                    <pre
                        class="mt-2 max-h-48 overflow-auto rounded bg-muted p-2 font-mono text-[11px] whitespace-pre-wrap break-all"
                        >{{ configText(component.config) }}</pre>
                </details>
                <p
                    v-if="selectedRevision.components.length === 0"
                    class="text-xs text-muted-foreground"
                >
                    {{ t("resources.contextTemplates.componentsEmpty") }}
                </p>
            </div>
        </section>

        <section class="space-y-2" :aria-label="t('resources.contextTemplates.document')">
            <h3 class="flex items-center gap-1.5 text-sm font-medium">
                <BookOpen class="size-4" aria-hidden="true" />
                {{ t("resources.contextTemplates.document") }}
            </h3>
            <p class="text-xs text-muted-foreground">
                {{ t("resources.contextTemplates.documentHint") }}
            </p>
            <pre
                data-testid="context-template-document"
                class="max-h-64 overflow-auto rounded-md border bg-muted/20 p-3 font-mono text-[11px] whitespace-pre-wrap break-all"
                >{{ selectedRevision.document }}</pre>
        </section>

        <section class="space-y-2" :aria-label="t('resources.contextTemplates.bindings')">
            <h3 class="flex items-center gap-1.5 text-sm font-medium">
                <Link2 class="size-4" aria-hidden="true" />
                {{ t("resources.contextTemplates.bindings") }}
            </h3>
            <p class="text-xs text-muted-foreground">
                {{ t("resources.contextTemplates.bindingsHint") }}
            </p>
            <ul v-if="revisionBindings.length > 0" class="space-y-1.5">
                <li
                    v-for="(binding, index) in revisionBindings"
                    :key="`${binding.kind}-${binding.sessionId ?? binding.provider ?? ''}-${index}`"
                    data-testid="context-template-binding"
                    class="rounded-md border px-3 py-2 text-xs"
                >
                    <div class="flex flex-wrap items-center gap-1.5">
                        <Badge variant="outline" class="text-[10px]">
                            {{ t(CONTEXT_TEMPLATE_BINDING_LABEL_KEYS[binding.kind]) }}
                        </Badge>
                        <span>{{
                            t("resources.contextTemplates.revisionVersion", {
                                n: binding.version,
                            })
                        }}</span>
                    </div>
                    <p v-if="binding.provider || binding.model" class="mt-1 text-muted-foreground">
                        {{
                            t("resources.contextTemplates.providerModel", {
                                provider: binding.provider ?? "",
                                model: binding.model ?? "",
                            })
                        }}
                    </p>
                    <p v-if="binding.sessionId" class="mt-1 text-muted-foreground">
                        {{
                            t("resources.contextTemplates.sessionReference", {
                                title: binding.sessionTitle ?? binding.sessionId,
                            })
                        }}
                    </p>
                </li>
            </ul>
            <p v-else class="text-xs text-muted-foreground">
                {{ t("resources.contextTemplates.bindingsEmpty") }}
            </p>
        </section>

        <section class="rounded-md border bg-muted/30 p-3 text-xs">
            <h3 class="flex items-center gap-1.5 font-medium">
                <ShieldCheck class="size-4" aria-hidden="true" />
                {{ t("resources.contextTemplates.ownerTitle") }}
            </h3>
            <p class="mt-1 leading-relaxed text-muted-foreground">
                {{ t("resources.contextTemplates.ownerBody") }}
            </p>
        </section>

        <details
            data-testid="context-template-raw-json"
            class="rounded-md border px-3 py-2 text-xs"
        >
            <summary class="cursor-pointer select-none font-medium">
                {{ t("resources.contextTemplates.rawJson") }}
            </summary>
            <pre
                class="mt-2 max-h-72 overflow-auto rounded bg-muted p-2 font-mono text-[11px] whitespace-pre-wrap break-all"
                >{{ rawRevision }}</pre>
        </details>
    </article>
</template>
