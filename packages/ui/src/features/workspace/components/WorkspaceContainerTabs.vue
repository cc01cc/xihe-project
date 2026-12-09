<script setup lang="ts">
import { computed, inject, onBeforeUnmount, onMounted, ref, useId, watch } from "vue";
import { useI18n } from "vue-i18n";
import { AppWindow, ChevronDown, X } from "@lucide/vue";
import { Tabs, TabsList, TabsTrigger } from "../../../components/ui/tabs";
import type { ContainerId } from "../lib/containers";
import type { ContainerRowKeyPayload, MoveDirection } from "../lib/containerTabNav";
import {
    DOCK_TAB_DRAG_MIME,
    beginDockTabDrag,
    endDockTabDrag,
    useDockTabDrag,
} from "../composables/useDockTabDrag";
import {
    workspaceDockTabTriggerClass,
    workspaceTabCloseClass,
    workspaceTabInlineCloseClass,
    workspaceTabItemClass,
    workspaceTabTriggerClass,
} from "../lib/workTabs";
import { WORKBENCH_SCOPE_KEY } from "./workbench/workbenchScope";
import {
    beginWorkbenchTabDragScope,
    endWorkbenchTabDragScope,
    useWorkbenchTabDragScope,
} from "./workbench/workbenchTabDragScope";

/**
 * task-174（S2b）容器内页签行 —— **同一组件两实例**（左树容器 / 中内容容器）。
 *
 * 为什么是受控子件而不是自己去读布局：布局事实的唯一 writer 是 dockview 序列化那一路
 * （`useWorkspaceLayout`），容器归属由 `lib/containers.ts#containerOf` 纯派生。
 * 这个组件**不读 localStorage、不推路由、不改布局** —— 只把「这个容器承载哪些页签、
 * 当前哪个是活的」画出来，选择/关闭都 emit 给调用方。否则就会出现第二个 writer。
 *
 * 语义沿用 `WorkspaceTabBar`：reka `Tabs` 拥有 role/aria-selected/roving focus，
 * 有些不变量只在页签行内成立（判据②：**每个容器页签行内 aria-current ≤1**，不是全页 1）。
 */
const props = withDefaults(
    defineProps<{
        /** 本行属于哪个容器（同时作为 DOM 读数锚点 data-container）。 */
        containerId: ContainerId;
        tabs: readonly { id: string; label: string; closable: boolean; movable?: boolean }[];
        activeId: string | null;
        /**
         * 无页签时是否仍渲染这一行（默认 `false`）。
         *
         * <p>task-1409：右栏在没有页签时仍需要行内的「+」把面板加回来，所以它显式打开；
         * 中栏没有这种需求 —— 空就整行不渲染，不再出现「此容器暂无页签」这种占一整行的空壳。</p>
         */
        emptyRow?: boolean;
        /**
         * task-155：溢出策略上限（可见页签数），照右栏 WorkspaceDock 的既有形态（上限 + 下拉）。
         * 不传 = 全部渲染（既有行为）：右栏行在 WorkspaceDock 内自切 rowTabs/overflowTabs 不传，
         * 树行只有 1 页签不传 —— 今天只有 main 行调用方会传。
         */
        maxVisibleTabs?: number;
        /**
         * D-1777/D-1778 §8 第 1 步：右栏行页签 testid 沿用既有 dock-tab-* 契约（src+e2e 66+
         * 消费点，不得改名），故可传前缀覆盖默认的 workspace-container-tab-<container>-<id>。
         */
        testidPrefix?: string;
        /** close 按钮 testid 前缀，默认 workspace-container-tab-close-<container>-。 */
        closeTestidPrefix?: string;
        /** true = 只有 active 页签渲染 close 按钮（dock 行语义， today 只给 active 页签）。 */
        closeActiveOnly?: boolean;
        /** task-1484 / task-1491：页签等分容器宽度（所有容器行默认启用）。 */
        equalWidth?: boolean;
        /**
         * 右栏紧凑形态（task-2165 / WUI-009）：不预留 32px 关闭位、不设 72px 最小宽。
         * 只影响宽度预算；页签身份 / testid / 关闭键全部保留。
         */
        compact?: boolean;
        /** task-1484 / task-1491：非 active 页签也渲染 close 按钮并预留位置。 */
        reserveClose?: boolean;
        /** 单测可直接覆盖；产品路径由 WorkspaceWorkbench provide 的 scope 提供。 */
        scopeKey?: string;
    }>(),
    {
        equalWidth: true,
        reserveClose: true,
    },
);

// 两个事件签名完全同形 ⇒ 用联合类型一次声明（unified-signatures）。
const emit = defineEmits<{
    (event: "select" | "close", tabId: string): void;
    /** 判定不在这里做：只有调用方知道「一共有哪些行」，本组件只上报按键事实。 */
    (event: "row-key", payload: ContainerRowKeyPayload): void;
    (event: "tab-auxclick", tabId: string, event_: MouseEvent): void;
    /** task-1484：页签列表实测宽度（供调用方按宽度重算溢出）。 */
    (event: "list-resize", width: number): void;
    /** task-1527：同容器内移动一位（键盘 Alt+←/→、右键菜单）。 */
    (event: "tab-move", payload: { id: string; delta: number }): void;
    /** task-1527：送到另一个容器（键盘 Alt+Shift+←/→、右键菜单）。 */
    (event: "tab-transfer", payload: { id: string }): void;
    /** task-1527：拖拽落下（同容器重排 + 跨容器迁移共用一条载荷）。 */
    (
        event: "tab-drop",
        payload: {
            id: string;
            targetContainer: ContainerId;
            targetId: string | null;
            before: boolean;
        },
    ): void;
}>();

const MOVE_KEY_DIRECTIONS: Readonly<Record<string, MoveDirection>> = {
    ArrowLeft: "left",
    ArrowRight: "right",
    ArrowDown: "split",
};

/**
 * task-184：只在**页签行内**接管键盘（`D-1600` ①）。
 *
 * <p>为什么限定作用域而不是全局监听：`Ctrl+Alt+ArrowUp/Down` 是 CodeMirror `defaultKeymap`
 * 的 `addCursorAbove/Below`（`@codemirror/commands`），编辑器拿焦点时这些键必须归编辑器；
 * 页签行里没有编辑器 ⇒ 在行内接管既拿到了键、又不会与编辑器抢（`D-1600` ①的裁定理由）。
 * `F6` 不要求修饰键，但同样只在行内上报 —— 行外按 F6 是浏览器/OS 的事。</p>
 */
function onRowKeydown(event: KeyboardEvent): void {
    if (event.key === "F6") {
        emit("row-key", {
            container: props.containerId,
            key: event.key,
            shift: event.shiftKey,
            direction: null,
            event,
        });
        return;
    }
    if (!event.ctrlKey || !event.altKey) return;
    const direction = MOVE_KEY_DIRECTIONS[event.key];
    if (direction === undefined) return;
    emit("row-key", {
        container: props.containerId,
        key: event.key,
        shift: event.shiftKey,
        direction,
        event,
    });
}

const { t, te } = useI18n();
const domId = useId();

/**
 * 关闭键的 aria-label：优先用带标题的模板；若当前 locale 缺该键（例如局部 i18n 夹具），
 * 退回通用「关闭页签」+ 标题，避免把裸键渲染进 DOM。生产 zh/en 两份 messages 都带该键。
 */
function closeAriaLabel(label: string): string {
    return te("tabs.close") ? t("tabs.close", { label }) : `${t("workspace.tabClose")} ${label}`;
}

// D-1777/D-1778：容器集合 = {main, right}。`tree` 不再是容器（树是右栏的面板），
// 这里只认 main/right 两种值域。
const containerLabel = computed(() =>
    props.containerId === "right" ? t("workspace.containerRight") : t("workspace.containerMain"),
);

/**
 * task-38（DSD-1490「定语 + 导航」/ 命名缺口）：本行是 nav 地标，landmark 名必须是**部件名**
 * （主栏容器页签行 / 右栏容器页签行），不复用容器名（那会让地标名变成「主栏」这种容器名），
 * 也不得用疑问句。可见的容器名仍走 `containerLabel`（`workspace-container-label` 节点）。
 */
const containerTabsLabel = computed(() =>
    props.containerId === "right"
        ? t("workspace.containerTabsLabelRight")
        : t("workspace.containerTabsLabelMain"),
);

/** 页签/close 的 testid：右栏行走 dock-tab-* 前缀（见 props 注释），其余走容器形默认名。 */
function tabTestid(id: string): string {
    return props.testidPrefix
        ? props.testidPrefix + id
        : "workspace-container-tab-" + props.containerId + "-" + id;
}
function closeTestid(id: string): string {
    return props.closeTestidPrefix
        ? props.closeTestidPrefix + id
        : "workspace-container-tab-close-" + props.containerId + "-" + id;
}

/**
 * task-17 W-1（自审批01）：单 tab 且与容器标签同名 ⇒ 视觉上去掉容器标签，只留 tab。
 * 典型形态是树容器（恒单 tab「文件树」）——原先 nav 标签 + tab 画出「文件树 文件树」双标。
 * 可访问名不丢：nav 的 aria-label 仍是容器名；tab 文本照常可读。
 * 主容器单 tab（如仅一个会话）标签不同名 ⇒ 不受影响，容器标识保留。
 *
 * task-100 起容器标签本身已视觉隐藏（sr-only），视觉双标不可能再复现；本 computed 现在只决定该节点
 * 是否存在于 DOM（保持既有 DOM 契约与「同名单 tab ⇒ 节点不存在」的 spec 断言）。
 */
const singleTabRedundant = computed(
    () => props.tabs.length === 1 && props.tabs[0].label === containerLabel.value,
);

/**
 * task-155：溢出切分（照右栏 WorkspaceDock 的既有形态）。不传上限 ⇒ 全部可见、无下拉，
 * 既有调用方（右栏/树行）行为不变。溢出页签不在 DOM ⇒ 行内方向键到不了它们，
 * 与右栏行今天的限制同形（可达性由下拉补，不靠键盘遍历）。
 */
const visibleTabs = computed(() =>
    props.maxVisibleTabs === undefined ? props.tabs : props.tabs.slice(0, props.maxVisibleTabs),
);
const overflowTabs = computed(() =>
    props.maxVisibleTabs === undefined ? [] : props.tabs.slice(props.maxVisibleTabs),
);
const hasOverflow = computed(() => overflowTabs.value.length > 0);
const overflowOpen = ref(false);
const listRef = ref<HTMLElement | null>(null);
let listResizeObserver: ResizeObserver | null = null;
let lastListWidth = 0;

function observeList(element: HTMLElement | null): void {
    listResizeObserver?.disconnect();
    listResizeObserver = null;
    if (!element || typeof ResizeObserver === "undefined") return;
    listResizeObserver = new ResizeObserver((entries) => {
        const width = entries[0]?.contentRect.width ?? 0;
        if (width <= 0 || Math.abs(width - lastListWidth) < 1) return;
        lastListWidth = width;
        emit("list-resize", width);
    });
    listResizeObserver.observe(element);
}

onMounted(() => observeList(listRef.value));
watch(listRef, (element) => observeList(element), { flush: "post" });
onBeforeUnmount(() => listResizeObserver?.disconnect());

/** 溢出触发器/菜单/菜单项的 testid：带容器段，main 行 = workspace-container-overflow-main-*。 */
function overflowTestid(suffix: string): string {
    return "workspace-container-overflow-" + props.containerId + suffix;
}

/** reka 的 v-model 是「当前活页签」；没有活页签时给空串，避免它自行选第一个。 */
const activeTab = computed<string>({
    get: () => props.activeId ?? "",
    set: (next) => {
        if (next) emit("select", next);
    },
});

/* ------------------------------------------------------------------------- *
 * task-1527：页签拖拽 / 键盘移位 / 右键菜单
 *
 * 同容器重排与跨容器迁移都只上报**事实**（`tab-drop` / `tab-move` / `tab-transfer`），
 * 顺序与容器归属的写入仍归 `WorkspaceWorkbench` —— 本组件不读布局、不写持久化。
 * 两个容器行是同一文档里的兄弟实例 ⇒ 「源容器是谁」经模块级响应式状态共享。
 * ------------------------------------------------------------------------- */
const dragState = useDockTabDrag();
const dragScope = useWorkbenchTabDragScope();
const injectedScopeKey = inject(WORKBENCH_SCOPE_KEY, null);
const rowScopeKey = computed(() => props.scopeKey ?? injectedScopeKey?.value ?? "");
const navRef = ref<HTMLElement | null>(null);
/** 同容器拖拽的插入位（落点指示线）；跨容器只高亮整行。 */
const dropHint = ref<{ id: string; before: boolean } | null>(null);
const rowHover = ref(false);

const dragMatchesScope = computed(
    () => dragState.value !== null && dragScope.value === rowScopeKey.value,
);
const isForeignDrag = computed(
    () => dragMatchesScope.value && dragState.value?.container !== props.containerId,
);
const movableTabs = computed(() => props.tabs.filter((tab) => tab.movable === true));
const otherContainer = computed<ContainerId>(() =>
    props.containerId === "main" ? "right" : "main",
);
const tabShortcuts = "Alt+ArrowLeft Alt+ArrowRight Alt+Shift+ArrowLeft Alt+Shift+ArrowRight";

function onTabDragStart(event: DragEvent, tab: { id: string; label: string; movable?: boolean }) {
    if (tab.movable !== true) return;
    beginDockTabDrag({ id: tab.id, container: props.containerId, label: tab.label });
    beginWorkbenchTabDragScope(rowScopeKey.value);
    if (event.dataTransfer) {
        event.dataTransfer.effectAllowed = "move";
        event.dataTransfer.setData(DOCK_TAB_DRAG_MIME, tab.id);
    }
}

function clearDragVisuals(): void {
    dropHint.value = null;
    rowHover.value = false;
}

function onTabDragEnd(): void {
    clearDragVisuals();
    endWorkbenchTabDragScope();
    endDockTabDrag();
}

function onRowDragEnter(): void {
    if (dragMatchesScope.value) rowHover.value = true;
}

function computeDropHint(
    target: HTMLElement,
    clientX: number,
): { id: string; before: boolean } | null {
    const wrappers = Array.from(
        target.querySelectorAll<HTMLElement>('[data-dock-tab-movable="true"]'),
    );
    let hint: { id: string; before: boolean } | null = null;
    for (const wrapper of wrappers) {
        const id = wrapper.dataset.dockTabId;
        if (id === undefined) continue;
        const rect = wrapper.getBoundingClientRect();
        if (clientX <= rect.left + rect.width / 2) return { id, before: true };
        hint = { id, before: false };
    }
    return hint;
}

function onRowDragOver(event: DragEvent): void {
    if (!dragMatchesScope.value) return;
    event.preventDefault();
    if (event.dataTransfer) event.dataTransfer.dropEffect = "move";
    const target = navRef.value;
    if (target) dropHint.value = computeDropHint(target, event.clientX);
}

function onRowDragLeave(event: DragEvent): void {
    const target = navRef.value;
    if (target && event.relatedTarget instanceof Node && target.contains(event.relatedTarget)) {
        return;
    }
    clearDragVisuals();
}

function onRowDrop(event: DragEvent): void {
    const drag = dragState.value;
    if (!drag || !dragMatchesScope.value) {
        clearDragVisuals();
        endWorkbenchTabDragScope();
        endDockTabDrag();
        return;
    }
    event.preventDefault();
    event.stopPropagation();
    const foreign = isForeignDrag.value;
    const hint = dropHint.value;
    const before = hint?.before ?? false;
    const targetId = hint?.id ?? null;
    clearDragVisuals();
    endWorkbenchTabDragScope();
    endDockTabDrag();
    if (!foreign && targetId === drag.id) return;
    emit("tab-drop", {
        id: drag.id,
        targetContainer: props.containerId,
        targetId,
        before,
    });
}

function onTabKeydown(tab: { id: string; movable?: boolean }, event: KeyboardEvent): void {
    if (tab.movable !== true) return;
    if (!event.altKey || event.ctrlKey || event.metaKey) return;
    if (event.key !== "ArrowLeft" && event.key !== "ArrowRight") return;
    event.preventDefault();
    event.stopPropagation();
    if (event.shiftKey) {
        emit("tab-transfer", { id: tab.id });
        return;
    }
    emit("tab-move", { id: tab.id, delta: event.key === "ArrowLeft" ? -1 : 1 });
}

const contextMenu = ref<{ id: string; x: number; y: number } | null>(null);
const contextTab = computed(
    () => props.tabs.find((tab) => tab.id === contextMenu.value?.id) ?? null,
);
const contextIndex = computed(() =>
    contextTab.value ? movableTabs.value.indexOf(contextTab.value) : -1,
);
const contextCanMoveLeft = computed(() => contextIndex.value > 0);
const contextCanMoveRight = computed(
    () => contextIndex.value >= 0 && contextIndex.value < movableTabs.value.length - 1,
);

function openContextMenu(tab: { id: string; movable?: boolean }, event: MouseEvent): void {
    if (tab.movable !== true) return;
    event.preventDefault();
    contextMenu.value = {
        id: tab.id,
        x: Math.min(event.clientX, window.innerWidth - 180),
        y: Math.min(event.clientY, window.innerHeight - 140),
    };
}

function onWindowClick(): void {
    contextMenu.value = null;
}

watch(contextMenu, (value) => {
    if (value) window.addEventListener("click", onWindowClick);
    else window.removeEventListener("click", onWindowClick);
});

onBeforeUnmount(() => window.removeEventListener("click", onWindowClick));

function chooseMenuMove(delta: number): void {
    const tab = contextTab.value;
    contextMenu.value = null;
    if (tab) emit("tab-move", { id: tab.id, delta });
}

function chooseMenuTransfer(): void {
    const tab = contextTab.value;
    contextMenu.value = null;
    if (tab) emit("tab-transfer", { id: tab.id });
}
</script>

<template>
    <nav
        ref="navRef"
        v-if="tabs.length > 0 || emptyRow"
        class="relative flex h-8 shrink-0 items-center gap-1 border-b bg-card px-2 transition-colors"
        :class="{ 'bg-primary/5 ring-2 ring-inset ring-primary/60': isForeignDrag && rowHover }"
        data-testid="workspace-container-tabs"
        :data-container="containerId"
        data-scope="session"
        :data-dock-drop-target="isForeignDrag && rowHover ? 'true' : 'false'"
        :aria-label="containerTabsLabel"
        @keydown="onRowKeydown"
        @dragenter="onRowDragEnter"
        @dragover="onRowDragOver"
        @dragleave="onRowDragLeave"
        @drop="onRowDrop"
    >
        <!--
            task-100（用户 2026-11-19）：容器名对用户没有信息量，改视觉隐藏。
            DOM 与 data-testid 保留（灰盒读数与既有 spec 依赖），可访问名也不丢：nav 的 aria-label 仍是容器名。
            `w-0!` 不是冗余：Tailwind v4 的 `sr-only` 自身是 width:1px，而本卡判据要求 offsetWidth === 0。
            隐藏后该节点 absolute（不在 flex 流里）⇒ 不会多出 nav 的 gap-1 间距，行高仍由 nav 的 h-8 = 32px 决定。
        -->
        <span
            v-if="!singleTabRedundant"
            data-testid="workspace-container-label"
            class="sr-only w-0!"
        >
            {{ containerLabel }}
        </span>
        <Tabs :id="domId" :model-value="activeTab" class="min-w-0 flex-1 items-stretch">
            <!--
                task-26（可用性缺陷）：页签条必须是**真的可收缩区**，不得再让芯片画到行尾 actions（含「+」）上面。
                改前 `TabsList` 是 `inline-flex w-fit`（components/ui/tabs/index.ts:12-24）且无裁剪：
                右栏 3 芯片 + active 芯片的关闭键（+28px）时条带 intrinsic 宽 232px > 可用 200px，
                芯片直接盖住 `+`（实测命中 `dock-tab-code`，鼠标点击撞 intercepts pointer events）。
                这里三件事一起做：① `max-w-full` 把条带上限钉在 Tabs 盒宽；② 芯片可收缩（见下方
                `min-w-0` + trigger `flex-1 min-w-0`）⇒ 正常态不再溢出；③ `overflow-x-clip` 作为兜底
                （`clip` 不建滚动容器，且不裁纵轴 ⇒ active 下划线的 `after:bottom-[-5px]` 仍在）。
            -->
            <div ref="listRef" class="w-full min-w-0">
                <TabsList
                    variant="line"
                    class="w-full max-w-full min-w-0 justify-start overflow-x-clip p-0"
                >
                    <div
                        v-for="tab in visibleTabs"
                        :key="tab.id"
                        :data-dock-tab-id="tab.id"
                        :data-dock-tab-movable="tab.movable === true ? 'true' : 'false'"
                        :class="
                            workspaceTabItemClass(
                                equalWidth
                                    ? props.compact
                                        ? 'min-w-0 max-w-52 flex-1 basis-0'
                                        : 'min-w-[72px] max-w-52 flex-1 basis-0'
                                    : '',
                            )
                        "
                    >
                        <span
                            v-if="dropHint?.id === tab.id"
                            aria-hidden="true"
                            class="pointer-events-none absolute inset-y-0 z-10 w-0.5 bg-primary"
                            :class="dropHint.before ? 'left-0' : 'right-0'"
                        />
                        <TabsTrigger
                            :value="tab.id"
                            :data-testid="tabTestid(tab.id)"
                            @auxclick="emit('tab-auxclick', tab.id, $event)"
                            @contextmenu="openContextMenu(tab, $event)"
                            @keydown="onTabKeydown(tab, $event)"
                            :draggable="tab.movable === true"
                            @dragstart="onTabDragStart($event, tab)"
                            @dragend="onTabDragEnd"
                            :data-tab-id="tab.id"
                            :data-dock-tab-movable="tab.movable === true ? 'true' : 'false'"
                            :title="tab.label"
                            :aria-keyshortcuts="tab.movable === true ? tabShortcuts : undefined"
                            :class="
                                props.compact
                                    ? workspaceDockTabTriggerClass(
                                          equalWidth ? 'w-full max-w-none' : '',
                                      )
                                    : workspaceTabTriggerClass(
                                          containerId === 'right' ? 'session' : 'workbench',
                                          equalWidth ? 'w-full max-w-none' : '',
                                      )
                            "
                            @click="emit('select', tab.id)"
                        >
                            <!--
                            task-52 / batch-02 ②（P1-3，`D-1703`）：**同名不同物**要能在视觉上分开。
                            侧栏会话行与本页签行渲染的是**同一个 title**，原先两者外观要素几乎一致
                            ⇒ 用户分不清「这一行是会话（点进去换会话）」还是「这是页签（换容器内视图）」。
                            这里加一个「窗口」图标（`AppWindow`）作为**页签身份**：
                            与侧栏会话行的对话气泡（`MessageSquareText`）语义相对 —— 页签=窗口、
                            会话=对话。图标走 `aria-hidden`，读屏靠 `role="tab"` 区分，不依赖图标。
                        -->
                            <AppWindow
                                data-testid="workspace-tab-identity"
                                class="mr-1 size-3 shrink-0 opacity-60"
                                aria-hidden="true"
                            />
                            <span class="min-w-0 truncate">{{ tab.label }}</span>
                        </TabsTrigger>
                        <!--
                        task-89（触控目标，WCAG 2.2 SC 2.5.8 ≥24×24）：`p-0.5` + `size-3`
                        ⇒ 14×14，与左邻 `workspace-container-tab-` 本体矩形距 7 ⇒ 是真缺陷。
                        `min-h-7 min-w-7` = 7 步 × `--spacing`；D-1842 起 4px 栅格 ⇒ **28px**
                        命中盒（3.5px 栅格时代是 24.5px）；`X` 图标仍 size-3 不放大。
                    -->
                        <button
                            v-if="
                                tab.closable &&
                                (!closeActiveOnly || tab.id === activeId || reserveClose)
                            "
                            type="button"
                            :data-testid="closeTestid(tab.id)"
                            :aria-label="closeAriaLabel(tab.label)"
                            :class="
                                workspaceTabCloseClass(
                                    reserveClose && tab.id !== activeId
                                        ? 'opacity-0 group-hover:opacity-100 group-focus-within:opacity-100 focus-visible:opacity-100'
                                        : '',
                                )
                            "
                            @click.stop="emit('close', tab.id)"
                        >
                            <X class="size-3" aria-hidden="true" />
                        </button>
                    </div>
                </TabsList>
            </div>
        </Tabs>
        <!--
            task-155：溢出下拉（照右栏 WorkspaceDock 的既有形态：上限 + 下拉 + 计数）。
            挂在 Tabs 之后、actions 槽（task-97「+」与窗口控件）之前 —— 它是页签条控件，
            与右栏 dock-overflow-trigger 同语义；不传 maxVisibleTabs 时整块不渲染（既有行为）。
        -->
        <div v-if="hasOverflow" class="relative shrink-0">
            <button
                type="button"
                :data-testid="overflowTestid('')"
                class="inline-flex items-center gap-0.5 rounded px-1.5 py-1 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                :aria-label="t('workspace.containerOverflow')"
                :title="t('workspace.containerOverflow')"
                :aria-expanded="overflowOpen"
                @click="overflowOpen = !overflowOpen"
            >
                <ChevronDown class="size-3.5" aria-hidden="true" />
                <span class="tabular-nums">{{ overflowTabs.length }}</span>
            </button>
            <div
                v-if="overflowOpen"
                :data-testid="overflowTestid('-menu')"
                class="absolute right-0 top-full z-50 mt-1 w-44 rounded-md border bg-popover p-1 text-sm shadow-md"
            >
                <div
                    v-for="tab in overflowTabs"
                    :key="tab.id"
                    class="flex w-full items-center justify-between gap-1 rounded hover:bg-accent"
                >
                    <button
                        type="button"
                        :data-testid="overflowTestid('-item-' + tab.id)"
                        class="min-w-0 flex-1 truncate rounded px-2 py-1.5 text-left text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        @click="emit('select', tab.id)"
                    >
                        {{ tab.label }}
                    </button>
                    <!-- 与行内页签的 close 同门槛：closable 且（非 closeActiveOnly 或当前活页签）。 -->
                    <button
                        v-if="tab.closable && (!closeActiveOnly || tab.id === activeId)"
                        type="button"
                        :data-testid="overflowTestid('-close-' + tab.id)"
                        :aria-label="closeAriaLabel(tab.label)"
                        :class="workspaceTabInlineCloseClass()"
                        @click.stop="emit('close', tab.id)"
                    >
                        <X class="size-3" aria-hidden="true" />
                    </button>
                </div>
            </div>
        </div>
        <!--
            task-65 A 段（§8 第 1 步）：右栏行复用既有 WorkspaceContainerTabs，行尾 actions 插槽放
            mode/focus/close 三键（替代原 WorkspaceDock 自造 tablist 条内那三个按钮）。插槽必须挂在
            nav 内、Tabs 之后，否则三键会被看成容器页签（行内 role=tab 计数与 aria-current 都要干净）。
        -->
        <div class="ml-auto flex shrink-0 items-center gap-1">
            <slot name="actions" />
        </div>
        <div
            v-if="contextTab"
            role="menu"
            data-testid="dock-tab-context-menu"
            :aria-label="t('workspace.tabMoveMenuLabel')"
            class="fixed z-50 w-44 rounded-md border bg-popover p-1 text-sm shadow-md"
            :style="{ left: `${contextMenu?.x ?? 0}px`, top: `${contextMenu?.y ?? 0}px` }"
        >
            <button
                type="button"
                role="menuitem"
                data-testid="dock-tab-context-move-left"
                :disabled="!contextCanMoveLeft"
                class="w-full rounded px-2 py-1.5 text-left hover:bg-accent disabled:cursor-not-allowed disabled:opacity-50"
                @click="chooseMenuMove(-1)"
            >
                {{ t("workspace.tabMoveLeft") }}
            </button>
            <button
                type="button"
                role="menuitem"
                data-testid="dock-tab-context-move-right"
                :disabled="!contextCanMoveRight"
                class="w-full rounded px-2 py-1.5 text-left hover:bg-accent disabled:cursor-not-allowed disabled:opacity-50"
                @click="chooseMenuMove(1)"
            >
                {{ t("workspace.tabMoveRight") }}
            </button>
            <div class="my-1 h-px bg-border" />
            <button
                type="button"
                role="menuitem"
                data-testid="dock-tab-context-transfer"
                class="w-full rounded px-2 py-1.5 text-left hover:bg-accent"
                @click="chooseMenuTransfer"
            >
                {{
                    otherContainer === "right"
                        ? t("workspace.tabMoveToRight")
                        : t("workspace.tabMoveToMain")
                }}
            </button>
        </div>
    </nav>
</template>
