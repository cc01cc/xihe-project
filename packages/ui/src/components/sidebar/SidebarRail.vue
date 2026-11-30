<script setup lang="ts">
import { computed, nextTick, ref } from "vue";
import { useI18n } from "vue-i18n";
import { PanelLeftOpen, Search } from "@lucide/vue";
import { Popover, PopoverContent, PopoverTrigger } from "../ui/popover";
import { useSessionStore } from "../../stores/session";

/**
 * task-1469：桌面 rail 排版（折叠条）。收起态与展开态共用底栏位置：
 * 检索在顶部，展开按钮在底栏；自动让位（canExpand=false）只隐藏展开按钮。
 */
const props = withDefaults(defineProps<{ canExpand?: boolean; globalRailCollapsed?: boolean }>(), {
    canExpand: true,
    globalRailCollapsed: false,
});
const emit = defineEmits<{ expand: [] }>();

const { t, te } = useI18n();
const sessionStore = useSessionStore();
const railSearchOpen = ref(false);
const railSearchTriggerRef = ref<HTMLButtonElement | null>(null);
const railSearchInputRef = ref<HTMLInputElement | null>(null);

/**
 * task-1681：全局 rail 折叠时，工作台面板不可能单独展开（有效展开态 = 存储偏好 ∧
 * 全局 rail 展开）。此时按钮**禁用**并明确点名「全局导航」这个前置条件，而不是
 * 代用户打开全局 rail（那会把两个折叠状态重新绑在同一击里）。
 *
 * <p>`te` 守卫只为局部测试夹具：产品 locale 一定有 `common.globalNav`；没有该分支
 * 的夹具退回工作台展开文案，避免渲染裸键。产品文案形如「展开导航面板 · 全局导航」。</p>
 */
const expandLabel = computed(() => {
    if (!props.globalRailCollapsed) return t("sidebar.expand");
    if (!te("common.globalNav")) return t("sidebar.expand");
    return `${t("common.globalNav")} · ${t("sidebar.expand")}`;
});

function onExpandClick() {
    if (props.globalRailCollapsed) return;
    emit("expand");
}

async function onRailSearchOpenChange(open: boolean) {
    railSearchOpen.value = open;
    if (!open) return;
    await nextTick();
    railSearchInputRef.value?.focus();
}

function closeRailSearch() {
    railSearchOpen.value = false;
    railSearchTriggerRef.value?.focus();
}
</script>

<template>
    <div data-testid="sidebar-collapsed-strip" class="flex h-full w-full flex-col items-center">
        <div class="flex w-full flex-col items-center gap-2 py-3">
            <Popover :open="railSearchOpen" @update:open="onRailSearchOpenChange">
                <PopoverTrigger as-child>
                    <button
                        ref="railSearchTriggerRef"
                        type="button"
                        data-testid="sidebar-session-search"
                        :aria-label="t('sidebar.search')"
                        :title="t('sidebar.search')"
                        class="rounded-md p-1.5 text-sidebar-foreground transition-colors hover:bg-sidebar-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    >
                        <Search class="size-4" aria-hidden="true" />
                    </button>
                </PopoverTrigger>
                <PopoverContent side="right" align="start" :side-offset="8" class="w-64">
                    <div class="relative min-w-0">
                        <Search
                            class="pointer-events-none absolute left-2 top-1/2 size-3.5 -translate-y-1/2 text-muted-foreground"
                            aria-hidden="true"
                        />
                        <input
                            ref="railSearchInputRef"
                            v-model="sessionStore.searchQuery"
                            data-testid="sidebar-session-search-input"
                            type="text"
                            autocomplete="off"
                            class="w-full rounded-md border border-sidebar-border bg-background py-1.5 pl-7 pr-2 text-sm text-sidebar-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                            :placeholder="t('sidebar.search')"
                            :aria-label="t('sidebar.search')"
                            @keydown.esc.prevent.stop="closeRailSearch"
                        />
                    </div>
                </PopoverContent>
            </Popover>
        </div>
        <div
            v-if="props.canExpand"
            class="mt-auto flex w-full justify-center border-t border-sidebar-border px-2 py-2"
        >
            <button
                type="button"
                data-testid="sidebar-expand"
                :aria-label="expandLabel"
                :title="expandLabel"
                :aria-expanded="false"
                :aria-disabled="globalRailCollapsed ? 'true' : undefined"
                :data-global-rail-collapsed="globalRailCollapsed ? 'true' : 'false'"
                class="flex h-9 w-9 items-center justify-center rounded-md text-sidebar-foreground transition-colors hover:bg-sidebar-accent aria-disabled:cursor-not-allowed aria-disabled:opacity-50 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                @click="onExpandClick"
            >
                <PanelLeftOpen class="size-4" aria-hidden="true" />
            </button>
        </div>
    </div>
</template>
