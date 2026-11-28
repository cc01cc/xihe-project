<script setup lang="ts">
import { computed, ref } from "vue";
import { useI18n } from "vue-i18n";
import { Search } from "@lucide/vue";
import { Button } from "../../../components/ui/button";

export interface DockPanelChoice {
    id: string;
    label: string;
    multiInstance: boolean;
}

const props = defineProps<{
    choices: readonly DockPanelChoice[];
}>();

const emit = defineEmits<{
    select: [id: string];
}>();

const { t } = useI18n();
const query = ref("");

const filteredChoices = computed(() => {
    const term = query.value.trim().toLocaleLowerCase();
    if (!term) return props.choices;
    return props.choices.filter((choice) => choice.label.toLocaleLowerCase().includes(term));
});
</script>

<template>
    <section
        class="flex min-h-0 flex-1 flex-col overflow-y-auto bg-card p-5"
        data-testid="dock-panel-picker"
    >
        <div class="mx-auto flex w-full max-w-2xl flex-col gap-4">
            <div>
                <h2 class="text-base font-semibold">{{ t("workspace.panelPickerTitle") }}</h2>
                <p class="mt-1 text-sm text-muted-foreground">
                    {{ t("workspace.panelPickerHint") }}
                </p>
            </div>
            <label class="relative block">
                <Search
                    class="pointer-events-none absolute top-1/2 left-2 size-4 -translate-y-1/2 text-muted-foreground"
                    aria-hidden="true"
                />
                <input
                    v-model="query"
                    type="search"
                    class="w-full rounded-md border bg-background py-2 pr-3 pl-8 text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring/50"
                    :placeholder="t('workspace.panelPickerSearch')"
                    data-testid="dock-panel-picker-search"
                />
            </label>
            <div
                v-if="filteredChoices.length === 0"
                class="rounded-lg border border-dashed p-6 text-center text-sm text-muted-foreground"
                data-testid="dock-panel-picker-empty"
            >
                {{ t("workspace.panelPickerEmpty") }}
            </div>
            <div v-else class="grid gap-2 sm:grid-cols-2">
                <Button
                    v-for="choice in filteredChoices"
                    :key="choice.id"
                    type="button"
                    variant="outline"
                    class="h-auto justify-start px-3 py-3 text-left"
                    :data-testid="'dock-panel-picker-option-' + choice.id"
                    @click="emit('select', choice.id)"
                >
                    <span class="min-w-0">
                        <span class="block truncate text-sm font-medium">{{ choice.label }}</span>
                        <span class="mt-0.5 block text-xs font-normal text-muted-foreground">
                            {{
                                choice.multiInstance
                                    ? t("workspace.panelPickerMulti")
                                    : t("workspace.panelPickerSingleton")
                            }}
                        </span>
                    </span>
                </Button>
            </div>
        </div>
    </section>
</template>
