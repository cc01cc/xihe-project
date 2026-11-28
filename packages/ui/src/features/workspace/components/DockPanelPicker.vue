<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ArrowDown, ArrowUp, Ellipsis, RotateCcw, Search, SlidersHorizontal } from "@lucide/vue";
import { Switch } from "../../../components/ui/switch";
import { usePanelPickerCatalog, type PanelPickerEntry } from "../composables/usePanelPickerCatalog";
import { panelIconOf } from "./panelIcons";

/**
 * task-1534 · 空白页签内的面板选择器（Codex 新建标签页形态）。
 *
 * <p>三块面：居中搜索框（输入即过滤，↑↓ 选择 / Enter 打开 / Esc 清空）、
 * 「打开」图标磁贴网格（默认 4 块，窄容器自动折行）、网格右上 `…` 的完整列表
 * （每行 = 图标 + 名称 + 快捷键 + 钉住开关，底部「自定义」「重置为默认设置」）。</p>
 *
 * <p>目录与快捷键都来自既有注册表（`DOCK_PANEL_DEFINITIONS` +
 * `composables/usePanelShortcuts`），本组件只多持有**一份钉住偏好**（本地持久化），
 * 不再维护第二份面板清单。</p>
 */
const props = defineProps<{
    /** 现有注册表投影出来的目录（工作台给，不在这里另建清单）。 */
    choices: readonly { id: string; view: string; label: string; multiInstance: boolean }[];
}>();

const emit = defineEmits<{ select: [id: string] }>();

const { t } = useI18n();
const catalog = usePanelPickerCatalog(() => props.choices);

const query = ref("");
const activeIndex = ref(0);
/** `…` 面板：null = 收起；否则展开完整列表（可切到「自定义」排序）。 */
const listOpen = ref(false);
const customizing = ref(false);

const searchTerm = computed(() => query.value.trim().toLocaleLowerCase());
/**
 * 搜索时的候选 = 全目录按关键词过滤（无输入时 = 钉住的磁贴）。
 * 这样「↑↓ + Enter」在两态下都是同一条动作路径，不必分支。
 */
const candidates = computed<readonly PanelPickerEntry[]>(() => {
    const term = searchTerm.value;
    if (term.length === 0) return catalog.tiles.value;
    return catalog.entries.value.filter(
        (entry) =>
            entry.label.toLocaleLowerCase().includes(term) ||
            entry.view.toLocaleLowerCase().includes(term),
    );
});
const activeEntry = computed(() => candidates.value[activeIndex.value] ?? null);

function clampActive(): void {
    const max = candidates.value.length - 1;
    activeIndex.value = max < 0 ? 0 : Math.min(Math.max(activeIndex.value, 0), max);
}

watch(candidates, clampActive);

function openEntry(entry: PanelPickerEntry | null): void {
    if (entry === null) return;
    emit("select", entry.id);
}

function choose(index: number): void {
    openEntry(candidates.value[index] ?? null);
}

const searchRef = ref<HTMLInputElement | null>(null);

function onSearchKeydown(event: KeyboardEvent): void {
    if (event.key === "ArrowDown") {
        event.preventDefault();
        activeIndex.value = Math.min(activeIndex.value + 1, candidates.value.length - 1);
        return;
    }
    if (event.key === "ArrowUp") {
        event.preventDefault();
        activeIndex.value = Math.max(activeIndex.value - 1, 0);
        return;
    }
    if (event.key === "Enter") {
        event.preventDefault();
        openEntry(activeEntry.value);
        return;
    }
    if (event.key === "Escape") {
        // 有输入 ⇒ 清空并留在框里；已空 ⇒ 收起 `…` 列表（没有可收时也交回浏览器）。
        if (searchTerm.value.length > 0) {
            event.preventDefault();
            query.value = "";
            activeIndex.value = 0;
            return;
        }
        if (listOpen.value) {
            event.preventDefault();
            listOpen.value = false;
            customizing.value = false;
        }
    }
}

function toggleList(): void {
    listOpen.value = !listOpen.value;
    if (!listOpen.value) customizing.value = false;
}

function resetDefaults(): void {
    catalog.resetToDefaults();
    customizing.value = false;
    activeIndex.value = 0;
}

// 打开空白页签即聚焦搜索框：用户的下一步动作就是「找那个面板」。
onMounted(() => {
    void nextTick(() => searchRef.value?.focus());
});
onBeforeUnmount(() => {
    listOpen.value = false;
});
</script>

<template>
    <section
        class="relative flex min-h-0 flex-1 flex-col overflow-y-auto bg-card p-5"
        data-testid="dock-panel-picker"
    >
        <div class="m-auto flex w-full max-w-xl flex-col gap-4">
            <label class="relative block">
                <span class="sr-only">{{ t("workspace.panelPickerTitle") }}</span>
                <Search
                    class="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground"
                    aria-hidden="true"
                />
                <input
                    ref="searchRef"
                    v-model="query"
                    type="text"
                    role="combobox"
                    aria-expanded="false"
                    :aria-activedescendant="
                        activeEntry ? 'dock-panel-picker-item-' + activeEntry.view : undefined
                    "
                    :placeholder="t('workspace.panelPickerSearch')"
                    class="w-full rounded-lg border bg-background py-2.5 pr-3 pl-8 text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring/50"
                    data-testid="dock-panel-picker-search"
                    @keydown="onSearchKeydown"
                />
            </label>

            <p class="text-xs text-muted-foreground" data-testid="dock-panel-picker-hint">
                {{ t("workspace.panelPickerHint") }}
            </p>

            <!-- 「打开」分组：磁贴网格 + 右上 `…`。搜索态下这组换成过滤结果列表。 -->
            <div class="flex flex-col gap-2">
                <div class="flex items-center justify-between">
                    <h2 class="text-sm font-medium text-muted-foreground">
                        {{
                            searchTerm.length === 0
                                ? t("workspace.panelPickerOpenGroup")
                                : t("workspace.panelPickerResults")
                        }}
                    </h2>
                    <button
                        type="button"
                        data-testid="dock-panel-picker-more"
                        class="inline-flex min-h-7 min-w-7 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        :aria-label="t('workspace.panelPickerAllPanels')"
                        :title="t('workspace.panelPickerAllPanels')"
                        :aria-expanded="listOpen"
                        @click="toggleList"
                    >
                        <Ellipsis class="size-4" aria-hidden="true" />
                    </button>
                </div>

                <div
                    v-if="candidates.length === 0"
                    class="rounded-lg border border-dashed p-6 text-center text-sm text-muted-foreground"
                    data-testid="dock-panel-picker-empty"
                >
                    {{ t("workspace.panelPickerEmpty") }}
                </div>

                <!-- 搜索态：列表形态（键盘选中项高亮，Enter 打开）。 -->
                <ul v-else-if="searchTerm.length > 0" class="flex flex-col gap-1">
                    <li v-for="(entry, index) in candidates" :key="entry.id">
                        <button
                            type="button"
                            :id="'dock-panel-picker-item-' + entry.view"
                            :data-testid="'dock-panel-picker-option-' + entry.view"
                            :data-active="index === activeIndex ? 'true' : 'false'"
                            class="flex w-full items-center gap-2.5 rounded-lg border px-3 py-2 text-left text-sm transition-colors hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                            :class="
                                index === activeIndex
                                    ? 'border-primary/60 bg-accent'
                                    : 'border-transparent'
                            "
                            @click="choose(index)"
                            @mousemove="activeIndex = index"
                        >
                            <component
                                :is="panelIconOf(entry.view)"
                                class="size-4 shrink-0 text-muted-foreground"
                                aria-hidden="true"
                            />
                            <span class="min-w-0 flex-1 truncate">{{ entry.label }}</span>
                            <kbd
                                v-if="entry.shortcut"
                                class="shrink-0 rounded border bg-muted px-1.5 py-0.5 font-mono text-[11px] text-muted-foreground"
                            >
                                {{ entry.shortcut }}
                            </kbd>
                        </button>
                    </li>
                </ul>

                <!-- 常态：图标磁贴网格（窄容器自动折行）。 -->
                <div v-else class="flex flex-wrap gap-2" data-testid="dock-panel-picker-tiles">
                    <button
                        v-for="(entry, index) in candidates"
                        :key="entry.id"
                        type="button"
                        :id="'dock-panel-picker-item-' + entry.view"
                        :data-testid="'dock-panel-picker-tile-' + entry.view"
                        :data-active="index === activeIndex ? 'true' : 'false'"
                        class="flex w-28 shrink-0 flex-col items-start gap-2 rounded-lg border bg-background px-3 py-3 text-left transition-colors hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        :class="index === activeIndex ? 'border-primary/60' : 'border-transparent'"
                        @click="choose(index)"
                        @mousemove="activeIndex = index"
                    >
                        <component
                            :is="panelIconOf(entry.view)"
                            class="size-5 text-muted-foreground"
                            aria-hidden="true"
                        />
                        <span class="min-w-0 truncate text-sm">{{ entry.label }}</span>
                    </button>
                </div>
            </div>
        </div>

        <!--
            `…` 完整列表：每行 = 图标 + 名称 + 快捷键提示 + 钉住开关；
            底部「自定义」（调磁贴顺序）与「重置为默认设置」。
        -->
        <div
            v-if="listOpen"
            data-testid="dock-panel-picker-list"
            class="absolute top-14 right-5 z-20 w-80 rounded-lg border bg-popover p-2 text-sm shadow-md"
            role="dialog"
            :aria-label="t('workspace.panelPickerAllPanels')"
        >
            <div class="flex flex-col">
                <div
                    v-for="entry in catalog.entries.value"
                    :key="entry.id"
                    class="flex items-center gap-2 rounded px-2 py-1.5 hover:bg-accent"
                    :data-testid="'dock-panel-picker-row-' + entry.view"
                >
                    <component
                        :is="panelIconOf(entry.view)"
                        class="size-4 shrink-0 text-muted-foreground"
                        aria-hidden="true"
                    />
                    <span class="min-w-0 flex-1 truncate">{{ entry.label }}</span>
                    <kbd
                        v-if="entry.shortcut"
                        class="shrink-0 rounded border bg-muted px-1.5 py-0.5 font-mono text-[11px] text-muted-foreground"
                        :data-testid="'dock-panel-picker-key-' + entry.view"
                    >
                        {{ entry.shortcut }}
                    </kbd>
                    <div
                        class="flex shrink-0 items-center gap-0.5"
                        :data-testid="'dock-panel-picker-pin-' + entry.view"
                    >
                        <button
                            v-if="customizing && catalog.isPinned(entry.view)"
                            type="button"
                            :data-testid="'dock-panel-picker-move-up-' + entry.view"
                            :aria-label="t('workspace.panelPickerMoveUp')"
                            class="inline-flex size-6 items-center justify-center rounded text-muted-foreground hover:bg-background/60 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                            @click="catalog.movePinned(entry.view, -1)"
                        >
                            <ArrowUp class="size-3.5" aria-hidden="true" />
                        </button>
                        <button
                            v-if="customizing && catalog.isPinned(entry.view)"
                            type="button"
                            :data-testid="'dock-panel-picker-move-down-' + entry.view"
                            :aria-label="t('workspace.panelPickerMoveDown')"
                            class="inline-flex size-6 items-center justify-center rounded text-muted-foreground hover:bg-background/60 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                            @click="catalog.movePinned(entry.view, 1)"
                        >
                            <ArrowDown class="size-3.5" aria-hidden="true" />
                        </button>
                        <Switch
                            :model-value="catalog.isPinned(entry.view)"
                            size="sm"
                            :aria-label="t('workspace.panelPickerPinToggle')"
                            @update:model-value="catalog.togglePinned(entry.view)"
                        />
                    </div>
                </div>
            </div>
            <div class="mt-2 flex items-center justify-between gap-2 border-t pt-2">
                <button
                    type="button"
                    data-testid="dock-panel-picker-customize"
                    class="inline-flex items-center gap-1.5 rounded px-2 py-1 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    :aria-pressed="customizing"
                    @click="customizing = !customizing"
                >
                    <SlidersHorizontal class="size-3.5" aria-hidden="true" />
                    {{ t("workspace.panelPickerCustomize") }}
                </button>
                <button
                    type="button"
                    data-testid="dock-panel-picker-reset"
                    class="inline-flex items-center gap-1.5 rounded px-2 py-1 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    @click="resetDefaults"
                >
                    <RotateCcw class="size-3.5" aria-hidden="true" />
                    {{ t("workspace.panelPickerReset") }}
                </button>
            </div>
        </div>
    </section>
</template>
