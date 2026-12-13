<script setup lang="ts">
import { computed } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { ChevronRight, LibraryBig } from "@lucide/vue";
import { Badge } from "@/components/ui/badge";
import { formatApiType } from "@/lib/apiTypeLabels";
import { familyGroupKey, type TemplateFamily } from "./templateLibrary";

const props = defineProps<{
    families: TemplateFamily[];
    selectedKey: string | null;
    referenceCounts: Map<string, number>;
}>();

const emit = defineEmits<{
    select: [key: string];
}>();

const t = useT();
const runtimeT = useRuntimeT();

const groups = computed(() => {
    const order = [
        { id: "builtin" as const, labelKey: "resources.modelTemplates.groupBuiltin" },
        {
            id: "workspaceDefault" as const,
            labelKey: "resources.modelTemplates.groupWorkspaceDefault",
        },
        { id: "mine" as const, labelKey: "resources.modelTemplates.groupMine" },
        { id: "workspace" as const, labelKey: "resources.modelTemplates.groupWorkspace" },
    ];
    return order
        .map((group) => {
            const families = props.families.filter(
                (family) => familyGroupKey(family.layer) === group.id,
            );
            return { id: group.id, labelKey: group.labelKey, families };
        })
        .filter((group) => group.families.length > 0);
});

function statusLabel(status: TemplateFamily["latest"]["status"]): string {
    return status === "published"
        ? t("resources.modelTemplates.statusPublished")
        : t("resources.modelTemplates.statusDraft");
}
function referenceCount(family: TemplateFamily): number {
    return props.referenceCounts.get(family.key) ?? 0;
}
</script>

<template>
    <nav
        data-testid="model-template-list"
        class="min-w-0 space-y-3"
        :aria-label="t('resources.modelTemplates.navLabel')"
    >
        <div v-for="group in groups" :key="group.id" class="space-y-1.5">
            <p class="px-1 text-xs font-semibold tracking-wide text-muted-foreground uppercase">
                {{ runtimeT(group.labelKey) }}
            </p>
            <button
                v-for="family in group.families"
                :key="family.key"
                type="button"
                data-testid="model-template-row"
                :data-family-key="family.key"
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
                        <Badge v-if="family.builtin" variant="secondary" class="text-[10px]">
                            {{ t("resources.modelTemplates.builtinBadge") }}
                        </Badge>
                        <Badge v-else variant="outline" class="text-[10px]">
                            {{ t("resources.modelTemplates.customBadge") }}
                        </Badge>
                    </span>
                    <span class="mt-0.5 block truncate text-xs text-muted-foreground">
                        {{
                            formatApiType(
                                family.apiTypeId,
                                family.apiTypeVersion,
                                widenTranslate(t),
                            )
                        }}
                    </span>
                    <span
                        class="mt-1 flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-muted-foreground"
                    >
                        <span>{{
                            t("resources.modelTemplates.revisionVersion", {
                                n: family.latest.version,
                            })
                        }}</span>
                        <span>{{ statusLabel(family.latest.status) }}</span>
                        <span>{{
                            t("resources.modelTemplates.revisionRefs", {
                                count: referenceCount(family),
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
