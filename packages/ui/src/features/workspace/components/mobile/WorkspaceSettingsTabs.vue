<script setup lang="ts">
import { nextTick, onMounted, ref, watch } from "vue";
import { Tabs, TabsList, TabsTrigger } from "../../../../components/ui/tabs";

interface SettingsTabOption {
    key: string;
    label: string;
}

const props = defineProps<{
    modelValue: string;
    tabs: readonly SettingsTabOption[];
    tabsLabel: string;
}>();

const emit = defineEmits<{ "update:modelValue": [value: string] }>();

/**
 * 390px 下页签比可用宽度宽：把当前页签滚入视野，避免“当前页在屏幕外”。
 * 桌面不触发任何滚动，保留 Tabs 自带的方向键 / roving tabindex。
 */
const root = ref<HTMLElement | null>(null);

async function revealActiveTab(): Promise<void> {
    await nextTick();
    if (
        !root.value ||
        typeof window.matchMedia !== "function" ||
        !window.matchMedia("(max-width: 767px)").matches
    ) {
        return;
    }
    const current = root.value.querySelector<HTMLElement>(
        `[data-testid="ws-settings-tab-${props.modelValue}"]`,
    );
    if (current && typeof current.scrollIntoView === "function") {
        current.scrollIntoView({ block: "nearest", inline: "nearest" });
    }
}

watch(
    () => props.modelValue,
    () => void revealActiveTab(),
    {
        flush: "post",
        immediate: true,
    },
);
onMounted(() => void revealActiveTab());
</script>

<template>
    <div ref="root" class="min-w-0 max-w-full">
        <Tabs
            :model-value="modelValue"
            class="mb-4 min-w-0 max-w-full"
            @update:model-value="(value) => emit('update:modelValue', String(value))"
        >
            <TabsList
                variant="line"
                :aria-label="tabsLabel"
                class="w-full max-w-full justify-start gap-1 overflow-x-auto border-b max-md:scroll-smooth"
            >
                <TabsTrigger
                    v-for="tab in tabs"
                    :key="tab.key"
                    :value="tab.key"
                    :data-testid="`ws-settings-tab-${tab.key}`"
                    class="min-h-7 px-4 py-2 text-sm max-md:shrink-0 max-md:flex-none"
                >
                    {{ tab.label }}
                </TabsTrigger>
            </TabsList>
        </Tabs>
    </div>
</template>
