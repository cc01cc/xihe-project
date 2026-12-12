<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ChevronDown, Maximize2, Minimize2, X } from "@lucide/vue";
import {
    DOCK_MAX_TABS,
    DOCK_WIDTH_ABSOLUTE_MAX,
    DOCK_WIDTH_DEFAULT,
    DOCK_WIDTH_KEYBOARD_STEP,
    DOCK_WIDTH_MIN,
    clampDockWidth,
} from "../../../composables/useWorkspaceLayout";
import { useLiveResize } from "../../../composables/useLiveResize";
import SashGrip from "../../../components/shared/SashGrip.vue";
// ─────────────────────────────────────────────────────────────────────────────
// dockview 停用（保留依赖、不在 MVP 使用）
// 停用范围：模板里的 dockview 渲染分支整段注释；文件与依赖都保留
// （`WorkspaceDockviewDock.vue` / `lib/dockview.ts` / `styles/dockview-theme.css` /
// `dockview-vue` + `dockview-core` 依赖 / 对应 e2e spec）。
// `useDockview` prop 与 `globalThis.__xhUseDockview` 注入**当前均无效**：
// `dockviewEnabled` 已固定为 false，产品路径只有手写 dock 一条。
// 重新启用三步：
//   ① 恢复模板中 dockview 渲染分支及其 import；
//   ② 接上 dockview 样式表 `import "dockview-vue/dist/styles/dockview.css"`
//      （产品侧至今未引，翻旗后布局会无样式，且须排在
//      `styles/dockview-theme.css` 之前）；
//   ③ 先定键盘语义（dock 整体宽度 vs dockview 组边界两套语义）。
// ─────────────────────────────────────────────────────────────────────────────
import { type DockTab } from "./workspaceDockTabs";
import WorkspaceContainerTabs from "./WorkspaceContainerTabs.vue";
import WorkspaceContainerAddButton from "./WorkspaceContainerAddButton.vue";
import type { ContainerRowKeyPayload } from "../lib/containerTabNav";
import type { ContainerId } from "../lib/containers";
import { endDockTabDrag, useDockTabDrag } from "../composables/useDockTabDrag";

/**
 * The right dock. Presentation only — the open tab set, the active
 * tab, the width and the collapsed flag are owned by `WorkspaceWorkbench`
 * (single writer), so this component never persists anything itself.
 *
 * 右栏**只有一个形态** —— 行内列；模板里的 `data-dock-mode`
 * 只是投影 `focus ? 'focus' : 'pinned'`（focus = 铺满整行，主列由 workbench 隐藏）。
 * 不存在浮动态（absolute 定位 + 阴影 + 断点派生 + 手选 override）：
 * 本组件没有 mode/断点入参，只渲染投影；
 * 「不得回到浮窗」的判据见 `panelClass` 上方那段形态契约说明与 `WorkspaceDock.spec.ts`。
 *
 * Every tab chip is a wrapper holding two sibling controls (the
 * `role=tab` button and its close button). Nothing interactive is nested inside a
 * tab any more, so Enter/Space work through native button semantics instead of
 * hand-rolled keydown handlers (a11y spec §基线 1, `spec/ui/accessibility.md:11-15`).
 */
const props = withDefaults(
    defineProps<{
        tabs: DockTab[];
        activeTab: string;
        width: number;
        /**
         * 单栏形态下右栏独占整行，
         * 宽度由行决定（`flex-1`），`width`/分隔条/宽度浮标一并退场 —— 整行就是宽度，没有第二栏可拖。
         */
        fill?: boolean;
        /** Width restored by the resizer double-click (P2-1). */
        defaultWidth?: number;
        /** Tabs rendered in the strip before they move into the overflow menu. */
        maxVisibleTabs?: number;
        /** 容器上限；缺省只用绝对兜底，产品路径由 Workbench 传 `dockWidthMax`。 */
        maxWidth?: number;
        /**
         * Focus mode renders the dock as the whole workbench row
         * (the main column is hidden by the workbench). It is a rendering projection
         * only: `mode`/`width` keep their user values and reappear on restore.
         */
        focus?: boolean;
        /**
         * Render the dock area through dockview. Default false keeps the
         * hand-written dock (jsdom integration tests never mount dockview — it needs a
         * real layout engine); e2e turns it on via `globalThis.__xhUseDockview`.
         */
        useDockview?: boolean;
    }>(),
    {
        maxVisibleTabs: DOCK_MAX_TABS,
        maxWidth: DOCK_WIDTH_ABSOLUTE_MAX,
        defaultWidth: DOCK_WIDTH_DEFAULT,
        focus: false,
        fill: false,
    },
);

const emit = defineEmits<{
    "update:activeTab": [id: string];
    "close-tab": [id: string];
    close: [];
    "update:width": [width: number];
    "toggle-focus": [];
    "row-key": [payload: ContainerRowKeyPayload];
    /** 「+」新建空白页签；面板选择在页签体内完成。 */
    "create-blank-tab": [];
    /** 容器页签移动/迁移事实（顺序与归属的写入仍归 Workbench）。 */
    "tab-move": [payload: { id: string; delta: number }];
    "tab-transfer": [payload: { id: string }];
    "tab-drop": [
        payload: {
            id: string;
            targetContainer: ContainerId;
            targetId: string | null;
            before: boolean;
        },
    ];
}>();

const { t } = useI18n();
const overflowOpen = ref(false);
const panelRef = ref<HTMLElement | null>(null);
const bubbleRef = ref<HTMLElement | null>(null);
const effectiveWidth = computed(() => clampDockWidth(props.width, props.maxWidth));
/**
 * Drag the width without touching Vue: the element width and the bubble text are
 * written imperatively, and `update:width` is emitted once on release
 * (coalescing still owns persistence; it no longer owns the visual update).
 */
const { resizingWidth, start: handleResizeStart } = useLiveResize({
    clamp: (width) => clampDockWidth(width, props.maxWidth),
    currentWidth: () => effectiveWidth.value,
    grow: "left",
    commit: (width) => emit("update:width", width),
    panel: panelRef,
    bubble: bubbleRef,
});

// dockview 停用（用户 2026-11-10 裁定）：固定 false —— `useDockview` prop 与
// `globalThis.__xhUseDockview` 注入当前均无效，见文件顶部「dockview 停用」说明。
const dockviewEnabled = computed(() => false),
    focusLabel = computed(() =>
        props.focus ? t("workspace.dockFocusRestore") : t("workspace.dockFocusExpand"),
    );

/* 右栏整体作为「主栏 → 右栏」的投放区（页签行由 WorkspaceContainerTabs 处理，行外落到面板体）。 */
const dockDragState = useDockTabDrag();
const bodyDropHover = ref(false);
const isForeignDockDrag = computed(
    () => dockDragState.value !== null && dockDragState.value.container !== "right",
);

function onDockDragEnter(): void {
    if (isForeignDockDrag.value) bodyDropHover.value = true;
}

function onDockDragOver(event: DragEvent): void {
    if (!isForeignDockDrag.value) return;
    event.preventDefault();
    if (event.dataTransfer) event.dataTransfer.dropEffect = "move";
}

function onDockDragLeave(event: DragEvent): void {
    if (
        panelRef.value &&
        event.relatedTarget instanceof Node &&
        panelRef.value.contains(event.relatedTarget)
    ) {
        return;
    }
    bodyDropHover.value = false;
}

function onDockDrop(event: DragEvent): void {
    if (!isForeignDockDrag.value) return;
    event.preventDefault();
    const drag = dockDragState.value;
    bodyDropHover.value = false;
    endDockTabDrag();
    if (drag) emit("tab-transfer", { id: drag.id });
}

/**
 * **右栏只有一种形态 —— 行内列**。
 *
 * <p>不存在浮窗分支（`absolute top-0 right-0 z-20 shadow-xl` + `--xh-composer-h` 底部让位 +
 * pin 切换按钮）：主列**允许破 640**、两栏恒同行、首次破线给一次性提示；桌面也不切单栏
 * （`fill` prop 只服务 focus 面）。
 * 判据是「不得是浮窗/overlay」⇒ 不是「默认 pinned、兜底浮窗」，而是**没有那个兜底**。</p>
 *
 * <p>two-axis 只剩一根：focus 仍在，pin/overlay 那根不存在。</p>
 */
const panelClass = computed(() => {
    if (props.fill) {
        return [
            "flex h-full min-w-0 flex-1 flex-col border-l border-border bg-surface-canvas",
            "relative z-auto shadow-none",
        ];
    }
    // Focus outranks the width: the row has no main column left, so it becomes the only
    // flex child that grows.
    if (props.focus) {
        return [
            "flex h-full min-w-0 flex-1 flex-col border-l border-border bg-surface-canvas",
            "relative z-auto shadow-none",
        ];
    }
    return [
        "flex shrink-0 flex-col border-l border-border bg-surface-canvas",
        "relative z-auto h-full shadow-none",
    ];
});
/**
 * 宽度：单栏（`fill`）与 focus 都由行决定，没有可拖的宽度 ⇒ 不写内联 `width`。
 * 没有浮窗态，也就没有 `--xh-composer-h` 底部让位。
 */
const panelStyle = computed(() => {
    if (props.focus || props.fill) return undefined;
    return { width: `${effectiveWidth.value}px` } as Record<string, string>;
});

/** 按实测宽度均分页签；右栏 compact 预算 52px，避免 1366 下第三页签误入溢出桶。 */
const DOCK_TAB_MIN_WIDTH_COMPACT = 52;
const tabListWidth = ref(0);
const visibleCount = computed(() => {
    const cap = Math.min(props.tabs.length, props.maxVisibleTabs);
    if (tabListWidth.value <= 0) return cap;
    return Math.max(1, Math.min(cap, Math.floor(tabListWidth.value / DOCK_TAB_MIN_WIDTH_COMPACT)));
});
const visibleTabs = computed(() => props.tabs.slice(0, visibleCount.value));

/**
 * 右栏容器行的页签数据 = 可见 dock 页签（overflow 之外的前
 * maxVisibleTabs 个），与下方 chips 渲染的始终是同一份。
 */
const withClosable = (tab: DockTab) => ({ ...tab, closable: true, movable: tab.movable === true });
const rowTabs = computed(() => visibleTabs.value.map(withClosable));
const overflowTabs = computed(() => props.tabs.slice(visibleCount.value));
const hasOverflow = computed(() => overflowTabs.value.length > 0);

/**
 * Sticky panels mount on first activation and are then only
 * hidden, so form state survives a tab switch. The dock still renders the parent's
 * `<template #id>` slots — the validation for "dynamic slot name + v-show" is the
 * `WorkspaceDock` spec, so no component map / registry is introduced.
 * The mount policy lives here rather than in the layout composable: it is a rendering
 * concern of this component, not persisted layout state.
 *
 * `agents` is a sticky panel — it owns a create form, so switching to
 * another tab must not discard it.
 *
 * `context` 不是 sticky 面板：会话设置走 `pane:*:session-config:*`（`pane:` 页签按设计非 sticky、
 * 切走即卸载）。
 */
const stickyPanels = ref<string[]>([]),
    stickyTabIds: ReadonlySet<string> = new Set(["agents"]),
    activeIsSticky = computed(() => stickyTabIds.has(props.activeTab));

function rememberStickyPanel(id: string): void {
    if (!stickyTabIds.has(id) || stickyPanels.value.includes(id)) return;
    stickyPanels.value = [...stickyPanels.value, id];
}

watch(
    () => props.activeTab,
    (id) => rememberStickyPanel(id),
    { immediate: true },
);
// A closed tab must not keep a hidden panel (and its watchers) alive.
watch(
    () => props.tabs.map((tab) => tab.id),
    (ids) => {
        const alive = stickyPanels.value.filter((id) => ids.includes(id));
        if (alive.length !== stickyPanels.value.length) stickyPanels.value = alive;
    },
);

function selectTab(id: string) {
    overflowOpen.value = false;
    emit("update:activeTab", id);
}

function closeTab(id: string) {
    overflowOpen.value = false;
    emit("close-tab", id);
}

/**
 * Middle click closes a tab (ruling from the S2 brief). `auxclick` covers mouse
 * middle button; `button === 1` guards against right-click click events.
 */
function handleTabAuxClick(event: MouseEvent, id: string) {
    if (event.button !== 1) return;
    event.preventDefault();
    closeTab(id);
}

/** P2-1: double-clicking the handle restores the default width. */
function resetWidth() {
    emit("update:width", clampDockWidth(props.defaultWidth, props.maxWidth));
}

function handleResizeKeydown(event: KeyboardEvent) {
    let next: number | null = null;
    if (event.key === "ArrowLeft") next = effectiveWidth.value + DOCK_WIDTH_KEYBOARD_STEP;
    else if (event.key === "ArrowRight") next = effectiveWidth.value - DOCK_WIDTH_KEYBOARD_STEP;
    else if (event.key === "Home") next = DOCK_WIDTH_MIN;
    else if (event.key === "End") next = props.maxWidth;
    if (next === null) return;
    event.preventDefault();
    emit("update:width", clampDockWidth(next, props.maxWidth));
}
</script>

<template>
    <aside
        ref="panelRef"
        data-testid="workspace-aux-panel"
        :data-dock-mode="focus ? 'focus' : 'pinned'"
        :data-dock-focus="focus ? 'true' : 'false'"
        :data-dock-drop-target="bodyDropHover ? 'true' : 'false'"
        :aria-label="t('workspace.dockTabs')"
        :class="[
            panelClass,
            {
                'is-resizing': resizingWidth !== null,
                'ring-2 ring-inset ring-primary/60': bodyDropHover,
            },
        ]"
        :style="panelStyle"
        @dragenter="onDockDragEnter"
        @dragover="onDockDragOver"
        @dragleave="onDockDragLeave"
        @drop="onDockDrop"
    >
        <!-- Focus fills the row, so a resize handle (and its width) has no meaning. -->
        <!--
            ⋮ 抓手走 SashGrip（与 reka 两处同一定义）。本 handle 是手写的，
            所以 `data-state` 得自己给 —— 取值与 reka `SplitterResizeHandle` 同口径
            （`inactive | drag`，悬停由 CSS `group-hover` 覆盖），抓手的显示规则因此三处一致。
            热区仍是 `w-1`（4px），改宽度会让"拖不动"变成新 bug，禁止。
        -->
        <div
            v-if="!focus && !fill"
            role="separator"
            aria-orientation="vertical"
            :aria-label="t('workspace.dockResize')"
            :aria-valuenow="effectiveWidth"
            :aria-valuemin="DOCK_WIDTH_MIN"
            :aria-valuemax="maxWidth"
            tabindex="0"
            data-testid="dock-resizer"
            :data-state="resizingWidth !== null ? 'drag' : 'inactive'"
            class="group/sash absolute left-0 top-0 bottom-0 w-1 -translate-x-1/2 cursor-col-resize transition-colors hover:bg-primary/20 focus-visible:bg-primary/30 focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:outline-none"
            @dblclick="resetWidth"
            @mousedown="handleResizeStart"
            @keydown="handleResizeKeydown"
        >
            <SashGrip testid="dock-resizer-grip" />
        </div>

        <!-- P2-2: the live width bubble; display-only, never persisted. -->
        <span
            v-if="resizingWidth !== null"
            ref="bubbleRef"
            data-testid="dock-resize-bubble"
            aria-hidden="true"
            class="pointer-events-none absolute left-0 top-1/2 z-30 -translate-x-full -translate-y-1/2 rounded bg-foreground/85 px-1.5 py-0.5 text-xs tabular-nums text-background"
        >
            {{ resizingWidth }}px
        </span>

        <!--
            右栏容器的页签行 = WorkspaceContainerTabs
            container-id="right"。页签数据 = 本组件既有的 visibleTabs（dock tab 数据，不新造 IA）；
            页签/close 的 testid 沿用 dock-tab-* / dock-tab-close-* 既有契约（66+ 消费点不得改名），
            close 位由 WorkspaceContainerTabs 的 reserveClose 常驻（宽度稳定）。
            overflow 触发器与 mode/focus/close 三个动作收进行的 #actions 槽（行尾）。
        -->
        <WorkspaceContainerTabs
            v-if="!dockviewEnabled"
            container-id="right"
            :tabs="rowTabs"
            :active-id="activeTab || null"
            empty-row
            testid-prefix="dock-tab-"
            close-testid-prefix="dock-tab-close-"
            equal-width
            compact
            reserve-close
            @list-resize="tabListWidth = $event"
            @select="selectTab"
            @close="closeTab"
            @row-key="(payload) => emit('row-key', payload)"
            @tab-auxclick="(id, event) => handleTabAuxClick(event, id)"
            @tab-move="emit('tab-move', $event)"
            @tab-transfer="emit('tab-transfer', $event)"
            @tab-drop="emit('tab-drop', $event)"
        >
            <template #actions>
                <div v-if="hasOverflow" class="relative shrink-0">
                    <button
                        type="button"
                        data-testid="dock-overflow-trigger"
                        class="inline-flex items-center gap-0.5 rounded px-1.5 py-1 text-muted-foreground transition-colors hover:bg-accent"
                        :aria-label="t('workspace.dockOverflow')"
                        :title="t('workspace.dockOverflow')"
                        :aria-expanded="overflowOpen"
                        @click="overflowOpen = !overflowOpen"
                    >
                        <ChevronDown class="size-3.5" aria-hidden="true" />
                    </button>
                    <div
                        v-if="overflowOpen"
                        data-testid="dock-overflow-menu"
                        class="absolute right-0 top-full z-50 mt-1 w-44 rounded-md border bg-popover p-1 text-sm shadow-md"
                    >
                        <div
                            v-for="tab in overflowTabs"
                            :key="tab.id"
                            class="flex w-full items-center justify-between gap-1 rounded hover:bg-accent"
                        >
                            <button
                                type="button"
                                :data-testid="`dock-overflow-item-${tab.id}`"
                                class="min-w-0 flex-1 truncate rounded px-2 py-1.5 text-left text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                @click="selectTab(tab.id)"
                            >
                                {{ tab.label }}
                            </button>
                            <button
                                type="button"
                                :data-testid="`dock-overflow-close-${tab.id}`"
                                :aria-label="t('workspace.dockCloseTab')"
                                :title="t('workspace.dockCloseTab')"
                                class="mr-1 inline-flex min-h-7 min-w-7 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-background/60 hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                @click.stop="closeTab(tab.id)"
                            >
                                <X class="size-3" aria-hidden="true" />
                            </button>
                        </div>
                    </div>
                </div>

                <!--
                    右栏「+」只新建空白页签；面板选择在页签体内完成，
                    布局写入仍归 workbench（单一 writer）。溢出「更多面板」
                    按钮留在「+」左侧，`+` 保持最右。
                -->
                <WorkspaceContainerAddButton
                    container-id="right"
                    @create="emit('create-blank-tab')"
                />

                <!-- 没有 pin/浮窗切换按钮：右栏没有第二种形态可切。 -->
                <!--
                    Expand/restore. 只剩「宽度」这一根轴
                    focus 仍与宽度独立。
                -->
                <button
                    type="button"
                    data-testid="dock-focus-toggle"
                    class="inline-flex min-h-7 min-w-7 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    :class="focus ? 'text-primary' : ''"
                    :aria-pressed="focus"
                    :aria-label="focusLabel"
                    :title="`${focusLabel} · ${t('workspace.dockFocusHint')}`"
                    @click="emit('toggle-focus')"
                >
                    <Minimize2 v-if="focus" class="size-3.5" aria-hidden="true" />
                    <Maximize2 v-else class="size-3.5" aria-hidden="true" />
                </button>
                <button
                    type="button"
                    data-testid="workspace-aux-close"
                    class="inline-flex min-h-7 min-w-7 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    :aria-label="t('workspace.closePanel')"
                    :title="t('workspace.closePanel')"
                    @click="emit('close')"
                >
                    <X class="size-3.5" aria-hidden="true" />
                </button>
            </template>
        </WorkspaceContainerTabs>

        <!--
            dockview 渲染分支 —— 停用（保留依赖、
            MVP 不使用）。恢复见 `<script setup>` 顶部「dockview 停用」三步；当前
            `dockviewEnabled` 恒 false，产品路径只有下面这条手写 dock 分支。

        <div class="dockview-host min-h-0 flex-1 overflow-hidden">
            <WorkspaceDockviewDock
                :tabs="tabs"
                :active-tab="activeTab"
                :mode="mode"
                @update:active-tab="selectTab"
                @close-tab="closeTab"
            >
                <template v-for="tab in tabs" :key="tab.id" #[tab.id]>
                    <slot :name="tab.id" />
                </template>
            </WorkspaceDockviewDock>
        </div>
        -->
        <div class="flex min-h-0 flex-1 flex-col overflow-hidden">
            <!--
                0 页签是**可达态**（折叠再展开、或上一次会话把页签全关掉），
                此时右栏要有空态而不是一片空白：告诉用户去哪儿新建，行尾「+」就紧挨着它。
            -->
            <div
                v-if="tabs.length === 0"
                data-testid="dock-empty-state"
                class="flex min-h-0 flex-1 flex-col items-center justify-center gap-2 p-6 text-center text-sm text-muted-foreground"
            >
                <p class="max-w-64">{{ t("workspace.dockEmptyHint") }}</p>
            </div>
            <template v-else>
                <!-- Sticky panels: mounted on first activation, then hidden but alive. -->
                <div
                    v-for="id in stickyPanels"
                    :key="id"
                    v-show="id === activeTab"
                    :data-testid="`dock-sticky-panel-${id}`"
                    class="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden"
                >
                    <slot :name="id" />
                </div>
                <!-- Single active panel, unmounted while inactive. -->
                <div
                    v-if="!activeIsSticky"
                    data-testid="dock-active-panel"
                    class="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden"
                >
                    <slot :name="activeTab" />
                </div>
            </template>
        </div>
    </aside>
</template>

<style scoped>
/*
 * Resize-follow: while the pointer owns the width,
 * promote the panel to its own compositing layer and stop the children from
 * hit-testing, so the tab strip / agent panels cannot force reflow per mousemove.
 */
.is-resizing {
    will-change: width;
}

/*
 * Keep the separator itself hit-testable while its contents stop hit-testing.
 * Otherwise the mousedown that starts the drag also disables the handle, and the
 * following mouseup/click/dblclick never reaches it (breaking double-click reset).
 */
.is-resizing :deep(*:not([data-testid="dock-resizer"])) {
    pointer-events: none;
}
</style>
