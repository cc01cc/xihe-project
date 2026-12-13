<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { useT } from "@/i18n/useT";
import { validateField } from "../../../lib/formValidation";
import {
    ArrowDown,
    ArrowUp,
    Check,
    LayoutGrid,
    RotateCcw,
    Search,
    SlidersHorizontal,
    X,
} from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import {
    Empty,
    EmptyContent,
    EmptyDescription,
    EmptyHeader,
    EmptyMedia,
    EmptyTitle,
} from "../../../components/ui/empty";
import { Switch } from "../../../components/ui/switch";
import { usePanelPickerCatalog, type PanelPickerEntry } from "../composables/usePanelPickerCatalog";
import { panelIconOf } from "./panelIcons";

/**
 * 空白页签内的面板选择器（Codex 新建标签页形态）。
 *
 * <p>两块面：居中搜索框（输入即过滤，↑↓ 选择 / Enter 打开 / Esc 清空）、
 * 「打开」图标磁贴网格（默认 4 块，窄容器自动折行）；网格标题行尾的「面板设置」
 * 开关把 `…` 那个**钉住/排序设置**展开成**下方内联区**（每行 = 图标 + 名称 +
 * 快捷键 + 钉住开关，底部「自定义」「重置为默认设置」）。</p>
 *
 * <p>为什么设置走**内联**而不是右上浮层：浮层固定在 section 角，
 * ≤1024 时覆盖搜索框（实测重叠约 177×41px）；内联区在流里，任何宽度都不遮挡主输入，
 * 也不再需要 outside-click / 焦点困住在浮层里。它也不是第二套「打开」入口 ——
 * 行本身不可点，唯一的写操作是钉住开关。</p>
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

const t = useT();
const catalog = usePanelPickerCatalog(() => props.choices);

const query = ref("");
const activeIndex = ref(0);
/**
 * 键盘「选中」索引：-1 = 没有键盘选中。鼠标 hover **不改写**它 —— hover 是独立视觉态，
 * 与 ↑↓ 的 active 分离（鼠标 hover 不改写键盘索引）。
 */
const keyboardActive = ref(-1);
/** 「面板设置」内联区：展开时显示钉住开关 / 排序 / 重置。 */
const listOpen = ref(false);
const customizing = ref(false);

/**
 * 搜索词是可选自由文本：接通用 `text.optional.long`（禁控制字符 + ≤2000 码点）。
 * 本组件没有提交动作（输入即过滤，Enter 直接开面板），所以只接「标记 + 错误行」，
 * 不参与任何提交门控 —— 没有按钮可用作门控承载点。
 */
const tried = ref(false);
const queryValidation = computed(() =>
    validateField("text.optional.long", query.value, { touched: tried.value }),
);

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
/** 是否显示键盘选中环：只有键盘动过才画，鼠标 hover 不再点亮某一项。 */
const keyboardOn = computed(() => keyboardActive.value >= 0);
function isKeyboardActive(index: number): boolean {
    return keyboardOn.value && index === activeIndex.value;
}

function clampActive(): void {
    const max = candidates.value.length - 1;
    activeIndex.value = max < 0 ? 0 : Math.min(Math.max(activeIndex.value, 0), max);
    if (keyboardActive.value > max) keyboardActive.value = max;
}

// 过滤改变了候选：重置到第一项，并继续用键盘态（若已进入键盘模式）。
watch(candidates, () => {
    clampActive();
    if (keyboardOn.value) keyboardActive.value = 0;
    activeIndex.value = 0;
});

function openEntry(entry: PanelPickerEntry | null): void {
    if (entry === null) return;
    emit("select", entry.id);
}

function choose(index: number): void {
    keyboardActive.value = index;
    openEntry(candidates.value[index] ?? null);
}

const searchRef = ref<HTMLInputElement | null>(null);

function onSearchKeydown(event: KeyboardEvent): void {
    if (event.key === "ArrowDown") {
        event.preventDefault();
        // 第一次 ↓ 落到第一项，之后才逐项下移（不跳过 index 0）。
        activeIndex.value =
            keyboardActive.value < 0
                ? 0
                : Math.min(activeIndex.value + 1, candidates.value.length - 1);
        keyboardActive.value = activeIndex.value;
        return;
    }
    if (event.key === "ArrowUp") {
        event.preventDefault();
        activeIndex.value = keyboardActive.value < 0 ? 0 : Math.max(activeIndex.value - 1, 0);
        keyboardActive.value = activeIndex.value;
        return;
    }
    if (event.key === "Enter") {
        event.preventDefault();
        // 没有键盘选中项时（例如从没按过 ↑↓），Enter 不动作（不拿鼠标 hover 误开）。
        if (keyboardOn.value) openEntry(activeEntry.value);
        return;
    }
    if (event.key === "Escape") {
        // 有输入 ⇒ 清空并留在框里；已空 ⇒ 收起「面板设置」区（没有可收时也交回浏览器）。
        if (searchTerm.value.length > 0) {
            event.preventDefault();
            query.value = "";
            activeIndex.value = 0;
            keyboardActive.value = -1;
            return;
        }
        if (listOpen.value) {
            event.preventDefault();
            event.stopPropagation();
            listOpen.value = false;
            customizing.value = false;
            keyboardActive.value = -1;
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
    keyboardActive.value = -1;
}

function clearSearch(): void {
    query.value = "";
    activeIndex.value = 0;
    keyboardActive.value = -1;
    void nextTick(() => searchRef.value?.focus());
}

/** 钉住开关：直接走目录的 toggle。断开时禁用（至少留一块磁贴），避免「打开」被清空。 */
const pinnedCount = computed(() => catalog.pinnedViews.value.length);
function toggleEntryPin(entry: PanelPickerEntry): void {
    if (catalog.isPinned(entry.view) && pinnedCount.value <= 1) return;
    catalog.togglePinned(entry.view);
}

/**
 * 触发器聚焦时的 Esc：搜索框的 keydown 只在框内生效，焦点停在「面板设置」按钮上时
 * 按 Esc 关不掉（实测 `settingsClosedAfterEscOnTrigger:false`）。
 * 这里补一条 window 级监听，但**避开搜索框**：框内仍由 `onSearchKeydown` 负责
 * （有输入先清空、空再收区），不重复处理。
 */
function onWindowKeydown(event: KeyboardEvent): void {
    if (event.key !== "Escape" || !listOpen.value) return;
    const target = event.target;
    if (target instanceof Node && searchRef.value?.contains(target)) return;
    listOpen.value = false;
    customizing.value = false;
}

// 打开空白页签即聚焦搜索框：用户的下一步动作就是「找那个面板」。
onMounted(() => {
    void nextTick(() => searchRef.value?.focus());
    window.addEventListener("keydown", onWindowKeydown);
});
onBeforeUnmount(() => {
    listOpen.value = false;
    window.removeEventListener("keydown", onWindowKeydown);
});
</script>

<template>
    <section
        class="flex min-h-0 flex-1 flex-col overflow-y-auto bg-card px-5 pb-8"
        data-testid="dock-panel-picker"
    >
        <!--
            顶部对齐 + 既有间距档位（间距走 2 档：pt-16 起手位 / gap-4 组间距 / gap-2 组内），
            不再用 `m-auto` 把 202px 内容居中到 775px 面里（居中不等于填满）。
        -->
        <div class="mx-auto flex w-full max-w-xl flex-col gap-4 pt-10">
            <label class="relative block">
                <span class="sr-only">{{ t("workspace.panelPickerTitle") }}</span>
                <Search
                    class="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground"
                    aria-hidden="true"
                />
                <input
                    ref="searchRef"
                    v-model="query"
                    data-form-field="text.optional.long"
                    type="text"
                    autocomplete="off"
                    role="combobox"
                    :aria-expanded="searchTerm.length > 0 ? 'true' : 'false'"
                    :aria-controls="searchTerm.length > 0 ? 'dock-panel-picker-results' : undefined"
                    :aria-activedescendant="
                        keyboardOn && activeEntry
                            ? 'dock-panel-picker-item-' + activeEntry.view
                            : undefined
                    "
                    :placeholder="t('workspace.panelPickerSearch')"
                    class="w-full rounded-lg border bg-background py-3 pr-3 pl-8 text-base outline-none focus-visible:ring-2 focus-visible:ring-ring/50"
                    data-testid="dock-panel-picker-search"
                    @keydown="onSearchKeydown"
                />
            </label>
            <p
                v-if="queryValidation.showError"
                class="text-xs text-destructive"
                data-testid="dock-panel-picker-search-error"
            >
                {{ t(queryValidation.primaryIssue!.messageKey) }}
            </p>

            <!-- 后果说明压缩成一行，紧跟搜索框（不再是独立成段的两件事）。 -->
            <p class="text-sm text-muted-foreground" data-testid="dock-panel-picker-hint">
                {{ t("workspace.panelPickerHint") }}
            </p>

            <!-- 「打开」分组：磁贴网格 + 行尾「面板设置」开关。搜索态下换成过滤结果列表。 -->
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
                        v-if="searchTerm.length === 0"
                        type="button"
                        data-testid="dock-panel-picker-more"
                        class="inline-flex min-h-7 min-w-7 items-center justify-center gap-1 rounded px-1.5 text-sm text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        :aria-label="t('workspace.panelPickerSettingsTitle')"
                        :title="t('workspace.panelPickerSettingsTitle')"
                        :aria-expanded="listOpen"
                        :aria-controls="listOpen ? 'dock-panel-picker-settings' : undefined"
                        @click="toggleList"
                    >
                        <SlidersHorizontal class="size-3.5" aria-hidden="true" />
                        {{ t("workspace.panelPickerSettingsGroup") }}
                    </button>
                </div>

                <Empty
                    v-if="candidates.length === 0"
                    data-testid="dock-panel-picker-empty"
                    class="border border-dashed border-border bg-muted/20 py-8"
                    role="status"
                >
                    <EmptyHeader class="gap-1">
                        <EmptyMedia variant="icon">
                            <Search
                                v-if="searchTerm.length > 0"
                                class="size-4"
                                aria-hidden="true"
                            />
                            <LayoutGrid v-else class="size-4" aria-hidden="true" />
                        </EmptyMedia>
                        <EmptyTitle>
                            {{
                                searchTerm.length > 0
                                    ? t("workspace.panelPickerSearchEmptyTitle")
                                    : t("workspace.panelPickerUnavailableTitle")
                            }}
                        </EmptyTitle>
                        <EmptyDescription>
                            {{
                                searchTerm.length > 0
                                    ? t("workspace.panelPickerSearchEmptyBody")
                                    : t("workspace.panelPickerUnavailableBody")
                            }}
                        </EmptyDescription>
                    </EmptyHeader>
                    <EmptyContent>
                        <Button
                            v-if="searchTerm.length > 0"
                            type="button"
                            size="sm"
                            variant="outline"
                            data-testid="dock-panel-picker-clear-search"
                            @click="clearSearch"
                        >
                            <X class="size-3.5" aria-hidden="true" />
                            {{ t("workspace.panelPickerClearSearch") }}
                        </Button>
                        <Button
                            v-else
                            type="button"
                            size="sm"
                            variant="outline"
                            data-testid="dock-panel-picker-reset-empty"
                            @click="resetDefaults"
                        >
                            <RotateCcw class="size-3.5" aria-hidden="true" />
                            {{ t("workspace.panelPickerReset") }}
                        </Button>
                    </EmptyContent>
                </Empty>

                <!-- 搜索态：结果列表；role=listbox + option，键盘选中项由 aria-activedescendant 指向。 -->
                <ul
                    v-else-if="searchTerm.length > 0"
                    id="dock-panel-picker-results"
                    role="listbox"
                    :aria-label="t('workspace.panelPickerResults')"
                    class="flex flex-col gap-1"
                >
                    <li v-for="(entry, index) in candidates" :key="entry.id">
                        <button
                            type="button"
                            role="option"
                            :id="'dock-panel-picker-item-' + entry.view"
                            :data-testid="'dock-panel-picker-option-' + entry.view"
                            :data-active="isKeyboardActive(index) ? 'true' : 'false'"
                            :aria-selected="isKeyboardActive(index) ? 'true' : 'false'"
                            class="flex w-full items-center gap-2.5 rounded-lg border px-3 py-2.5 text-left text-sm transition-colors hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                            :class="
                                isKeyboardActive(index)
                                    ? 'border-primary/60 bg-accent'
                                    : 'border-transparent'
                            "
                            @click="choose(index)"
                        >
                            <component
                                :is="panelIconOf(entry.view)"
                                class="size-4 shrink-0 text-muted-foreground"
                                aria-hidden="true"
                            />
                            <span class="min-w-0 flex-1 truncate">{{ entry.label }}</span>
                            <kbd
                                v-if="entry.shortcut"
                                class="shrink-0 rounded border bg-muted px-1.5 py-0.5 font-mono text-xs text-foreground/80"
                            >
                                {{ entry.shortcut }}
                            </kbd>
                        </button>
                    </li>
                </ul>

                <!-- 常态：图标磁贴网格（窄容器自动折行；每块带快捷键 chip，对齐结果行/设置行）。 -->
                <div v-else class="flex flex-wrap gap-2" data-testid="dock-panel-picker-tiles">
                    <button
                        v-for="(entry, index) in candidates"
                        :key="entry.id"
                        type="button"
                        role="option"
                        :id="'dock-panel-picker-item-' + entry.view"
                        :data-testid="'dock-panel-picker-tile-' + entry.view"
                        :data-active="isKeyboardActive(index) ? 'true' : 'false'"
                        :aria-selected="isKeyboardActive(index) ? 'true' : 'false'"
                        class="flex min-h-20 w-32 shrink-0 flex-col items-start gap-1.5 rounded-lg border border-border bg-background px-3 py-3 text-left transition-colors hover:border-primary/40 hover:bg-accent/60 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        :class="isKeyboardActive(index) ? 'border-primary/60' : 'border-border'"
                        @click="choose(index)"
                    >
                        <span class="flex w-full items-center justify-between gap-2">
                            <component
                                :is="panelIconOf(entry.view)"
                                class="size-5 shrink-0 text-muted-foreground"
                                aria-hidden="true"
                            />
                            <kbd
                                v-if="entry.shortcut"
                                class="shrink-0 rounded border bg-muted px-1.5 py-0.5 font-mono text-xs text-foreground/80"
                            >
                                {{ entry.shortcut }}
                            </kbd>
                        </span>
                        <span class="flex w-full items-center gap-1.5 text-sm">
                            <Check
                                v-if="isKeyboardActive(index)"
                                class="size-3.5 shrink-0 text-primary"
                                aria-hidden="true"
                            />
                            <span class="min-w-0 truncate">{{ entry.label }}</span>
                        </span>
                    </button>
                </div>
            </div>

            <!--
                面板设置（内联区，不是浮层）：每行 = 图标 + 名称 + 快捷键 + 钉住开关；
                底部「自定义」（调顺序）与「重置为默认设置」。行本身不可点 —— 唯一写操作是开关。
            -->
            <section
                v-if="listOpen"
                id="dock-panel-picker-settings"
                data-testid="dock-panel-picker-list"
                class="flex flex-col gap-2 border-t pt-4"
                :aria-label="t('workspace.panelPickerSettingsGroup')"
            >
                <div class="flex items-center justify-between gap-2">
                    <h3 class="text-sm font-medium text-foreground">
                        {{ t("workspace.panelPickerSettingsTitle") }}
                    </h3>
                    <span class="text-xs text-muted-foreground">
                        {{ t("workspace.panelPickerSettingsHint") }}
                    </span>
                </div>
                <div class="flex flex-col">
                    <div
                        v-for="entry in catalog.entries.value"
                        :key="entry.id"
                        class="flex items-center gap-2 rounded px-2 py-1.5"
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
                            class="shrink-0 rounded border bg-muted px-1.5 py-0.5 font-mono text-xs text-foreground/80"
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
                                :aria-label="t('workspace.panelPickerMoveUp') + ' · ' + entry.label"
                                class="inline-flex size-6 items-center justify-center rounded text-muted-foreground hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                @click="catalog.movePinned(entry.view, -1)"
                            >
                                <ArrowUp class="size-3.5" aria-hidden="true" />
                            </button>
                            <button
                                v-if="customizing && catalog.isPinned(entry.view)"
                                type="button"
                                :data-testid="'dock-panel-picker-move-down-' + entry.view"
                                :aria-label="
                                    t('workspace.panelPickerMoveDown') + ' · ' + entry.label
                                "
                                class="inline-flex size-6 items-center justify-center rounded text-muted-foreground hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                @click="catalog.movePinned(entry.view, 1)"
                            >
                                <ArrowDown class="size-3.5" aria-hidden="true" />
                            </button>
                            <Switch
                                :model-value="catalog.isPinned(entry.view)"
                                class="min-h-6 w-8"
                                :aria-label="
                                    t('workspace.panelPickerPinToggle') + ' · ' + entry.label
                                "
                                @update:model-value="toggleEntryPin(entry)"
                            />
                        </div>
                    </div>
                </div>
                <div class="flex items-center justify-between gap-2">
                    <button
                        type="button"
                        data-testid="dock-panel-picker-customize"
                        class="inline-flex items-center gap-1.5 rounded px-2 py-1 text-sm text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        :aria-pressed="customizing"
                        @click="customizing = !customizing"
                    >
                        <SlidersHorizontal class="size-3.5" aria-hidden="true" />
                        {{ t("workspace.panelPickerCustomize") }}
                    </button>
                    <button
                        type="button"
                        data-testid="dock-panel-picker-reset"
                        class="inline-flex items-center gap-1.5 rounded px-2 py-1 text-sm text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        @click="resetDefaults"
                    >
                        <RotateCcw class="size-3.5" aria-hidden="true" />
                        {{ t("workspace.panelPickerReset") }}
                    </button>
                </div>
            </section>
        </div>
    </section>
</template>
