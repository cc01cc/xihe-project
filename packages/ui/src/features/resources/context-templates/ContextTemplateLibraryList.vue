<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { ChevronRight, LibraryBig } from "@lucide/vue";
import { Badge } from "@/components/ui/badge";
import {
    CONTEXT_TEMPLATE_LAYER_LABEL_KEYS,
    CONTEXT_TEMPLATE_LAYERS,
    type ContextTemplateFamily,
} from "./contextTemplateLibrary";

const props = defineProps<{
    families: ContextTemplateFamily[];
    selectedKey: string | null;
    bindingCounts: Map<string, number>;
}>();

const emit = defineEmits<{
    select: [key: string];
}>();

const { t } = useI18n();

const groups = computed(() =>
    CONTEXT_TEMPLATE_LAYERS.map((layer) => ({
        layer,
        families: props.families.filter((family) => family.layer === layer),
    })).filter((group) => group.families.length > 0),
);
</script>

<template>
    <nav
        data-testid="context-template-list"
        class="min-w-0 space-y-3"
        :aria-label="t('resources.contextTemplates.navLabel')"
    >
        <div v-for="group in groups" :key="group.layer" class="space-y-1.5">
            <p class="px-1 text-xs font-semibold tracking-wide text-muted-foreground uppercase">
                {{ t(CONTEXT_TEMPLATE_LAYER_LABEL_KEYS[group.layer]) }}
            </p>
            <button
                v-for="family in group.families"
                :key="family.key"
                type="button"
                data-testid="context-template-row"
                :data-family-key="family.key"
                :data-layer="family.layer"
                :aria-current="selectedKey === family.key ? 'true' : undefined"
                class="flex w-full items-start gap-2 rounded-md border px-3 py-2 text-left transition-colors hover:bg-muted"
                :class="selectedKey === family.key ? 'border-primary/40 bg-muted' : 'bg-background'"
                @click="emit('select', family.key)"
            >
                <LibraryBig
                    class="mt-0.5 size-4 shrink-0 text-muted-foreground"
                    aria-hidden="true"
                />
                <span class="min-w-0 flex-1">
                    <span class="flex flex-wrap items-center gap-1.5">
                        <span class="min-w-0 truncate text-sm font-medium">{{ family.name }}</span>
                        <Badge variant="outline" class="text-[10px]">
                            {{
                                t("resources.contextTemplates.revisionVersion", {
                                    n: family.latest.version,
                                })
                            }}
                        </Badge>
                    </span>
                    <span class="mt-0.5 block truncate text-xs text-muted-foreground">
                        {{
                            family.latest.description ||
                            t("resources.contextTemplates.noDescription")
                        }}
                    </span>
                    <span
                        class="mt-1 flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-muted-foreground"
                    >
                        <span>{{
                            t("resources.contextTemplates.revisionCountValue", {
                                count: family.revisions.length,
                            })
                        }}</span>
                        <span>{{
                            t("resources.contextTemplates.componentCount", {
                                count: family.latest.components.length,
                            })
                        }}</span>
                        <span>{{
                            t("resources.contextTemplates.referenceCount", {
                                count: bindingCounts.get(family.key) ?? 0,
                            })
                        }}</span>
                    </span>
                </span>
                <ChevronRight
                    class="mt-0.5 size-3.5 shrink-0 text-muted-foreground"
                    aria-hidden="true"
                />
            </button>
        </div>
    </nav>
</template>
