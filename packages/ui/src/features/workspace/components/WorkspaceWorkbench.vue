<script setup lang="ts">
import { computed, onMounted, provide, watch, type ComponentPublicInstance } from "vue";
import { useI18n } from "vue-i18n";
import { FolderTree, History, PanelRightClose, PanelRightOpen } from "@lucide/vue";
import { DOCK_WIDTH_DEFAULT, TREE_COLLAPSED_WIDTH } from "../../../composables/useWorkspaceLayout";
import WorkspaceContainerAddButton from "./WorkspaceContainerAddButton.vue";
import DockPanelPicker from "./DockPanelPicker.vue";
import { useWorkspaceStore } from "../stores/workspace";
import WorkspaceToolbar from "./WorkspaceToolbar.vue";
import WorkspaceDock from "./WorkspaceDock.vue";
import WorkspaceContainerTabs from "./WorkspaceContainerTabs.vue";
import WorkspaceContainerSwitcher from "./WorkspaceContainerSwitcher.vue";
import { paneTabView } from "../lib/panelTabs";
import WorkspaceDockPanelContent from "./WorkspaceDockPanelContent.vue";
import FileEditor from "./FileEditor.vue";
import { useWorkbenchLayoutState } from "./workbench/useWorkbenchLayoutState";
import { useWorkbenchTabModel } from "./workbench/useWorkbenchTabModel";
import { useWorkbenchTabDrag } from "./workbench/useWorkbenchTabDrag";
import { useWorkbenchDeepLinks } from "./workbench/useWorkbenchDeepLinks";
import { WORKBENCH_SCOPE_KEY } from "./workbench/workbenchScope";
import { workbenchScopeKey } from "../lib/workTabs";
import { consumeNotesPanelRequest } from "../../scratchpad/lib/panelPreference";
import { requestedAuditRun } from "../../../components/audit/auditNavigation";

const props = defineProps<{
    workspaceId: string;
    sessionId: string | null;
    isMobile: boolean;
    mobileChangesOpen?: boolean;
    mobileAuxTab?: "monitor" | "changes" | "members" | "notes";
    useDockview?: boolean;
}>();

const emit = defineEmits<{
    agents: [];
    files: [];
    "mobile-toggle-changes": [];
    "mobile-toggle-notes": [];
    "mobile-toggle-monitor": [];
    "mobile-toggle-members": [];
    mention: [name: string];
}>();

const { t } = useI18n();
const ws = useWorkspaceStore();
const tabScopeKey = computed(() => workbenchScopeKey(props.workspaceId, props.sessionId));
provide(WORKBENCH_SCOPE_KEY, tabScopeKey);

const layoutState = useWorkbenchLayoutState({
    workspaceId: () => props.workspaceId,
    isMobile: () => props.isMobile,
    // task-1645 / D-1978：dockview 实验路径没有会话作用域模型；与 legacy dock 并行会成为
    // 第二套页签语义。保留依赖与组件源码供后续重做，但产品入口在此冻结，不再读 flag。
    useDockview: () => false,
    ws,
    t,
});

const tabModel = useWorkbenchTabModel({
    workspaceId: () => props.workspaceId,
    sessionId: () => props.sessionId,
    isMobile: () => props.isMobile,
    activeFileName: () => ws.activeFile?.name ?? null,
    t,
    layout: layoutState.layout,
    blankTabs: layoutState.blankTabs,
    activeBlankId: layoutState.activeBlankId,
    dockOpen: layoutState.dockOpen,
    activeDockTab: layoutState.activeDockTab,
    containerMode: layoutState.containerMode,
    mainVisible: layoutState.mainVisible,
    rightVisible: layoutState.rightVisible,
    revealRightColumn: layoutState.revealRightColumn,
    collapseDock: layoutState.collapseDock,
    clearBlankTab: layoutState.clearBlankTab,
    flushLayout: layoutState.flushLayout,
});

const tabDrag = useWorkbenchTabDrag({
    workspaceId: () => props.workspaceId,
    scopeKey: () => tabScopeKey.value,
    isMobile: () => props.isMobile,
    t,
    layout: layoutState.layout,
    blankTabs: layoutState.blankTabs,
    activeBlankId: layoutState.activeBlankId,
    revealRightColumn: layoutState.revealRightColumn,
    flushLayout: layoutState.flushLayout,
    commitDockTabs: tabModel.commitDockTabs,
    persistActiveDockTabs: tabModel.persistActiveDockTabs,
});

const deepLinks = useWorkbenchDeepLinks({
    workspaceId: () => props.workspaceId,
    sessionId: () => props.sessionId,
    isMobile: () => props.isMobile,
    openSessionConfigTab: tabModel.openSessionConfigTab,
    exitDockFocus: layoutState.exitDockFocus,
    dockFocus: layoutState.dockFocus,
});

function emitMobileToggle(
    event:
        | "mobile-toggle-changes"
        | "mobile-toggle-notes"
        | "mobile-toggle-monitor"
        | "mobile-toggle-members",
): void {
    if (event === "mobile-toggle-changes") emit("mobile-toggle-changes");
    else if (event === "mobile-toggle-notes") emit("mobile-toggle-notes");
    else if (event === "mobile-toggle-monitor") emit("mobile-toggle-monitor");
    else emit("mobile-toggle-members");
}

function handleToggleCode(): void {
    if (props.isMobile) return;
    toggleDockTab("code");
}

function handleToggleChanges(): void {
    if (props.isMobile) {
        emitMobileToggle("mobile-toggle-changes");
        return;
    }
    toggleDockTab("changes");
}

function handleToggleNotes(): void {
    if (props.isMobile) {
        emitMobileToggle("mobile-toggle-notes");
        return;
    }
    toggleDockTab("notes");
}

function handleToggleMonitor(): void {
    if (props.isMobile) {
        emitMobileToggle("mobile-toggle-monitor");
        return;
    }
    toggleDockTab("monitor");
}

function handleToggleMembers(): void {
    if (props.isMobile) {
        emitMobileToggle("mobile-toggle-members");
        return;
    }
    toggleDockTab("members");
}

const {
    layout,
    blankTabs,
    workspaceLayoutReady,
    createBlankTab,
    dockOpen,
    activeDockTab,
    codeOpen,
    changesOpen,
    monitorOpen,
    membersOpen,
    delegationOpen,
    containerMode,
    effectiveActiveColumn,
    setActiveColumn,
    effectiveTreeCollapsed,
    toggleTree,
    workbenchRootRef,
    dockFocus,
    dockWidthMax,
    effectiveDockWidth,
    collapseDock,
    toggleDockFocus,
    setDockWidth,
    mainVisible,
    rightVisible,
} = layoutState;

function setWorkbenchRoot(el: Element | ComponentPublicInstance | null): void {
    workbenchRootRef.value = el instanceof HTMLElement ? el : null;
}

const {
    mainRowTabs,
    mainContainerActiveId,
    activeMainBlank,
    activeMainDockTab,
    containerNavStatus,
    onContainerRowKey,
    paneDockTabs,
    rightTabsForDock,
    filesPanelOpen,
    panelChoices,
    choosePanel,
    selectMainTab,
    closeMainTab,
    toggleDockTab,
    setActiveDockTab,
    closeDockTab,
    openDockTab,
    openSessionConfigTab,
} = tabModel;

const {
    mainDropHover,
    moveDockTabWithin,
    dropDockTab,
    transferDockTab,
    onMainDragEnter,
    onMainDragOver,
    onMainDragLeave,
    onMainDrop,
} = tabDrag;
const { membersUnread, onSessionRoute } = deepLinks;
const mainRowTabsForDisplay = computed(() => {
    const tabs = mainRowTabs.value;
    if (tabs.length !== 1 || !tabs[0]?.id.startsWith("session:")) return tabs;
    return [{ ...tabs[0], label: t("workspace.tabChatFallback") }];
});

function openPreferredNotesForSession(): void {
    if (!consumeNotesPanelRequest()) return;
    if (props.isMobile) {
        emit("mobile-toggle-notes");
        return;
    }
    openDockTab("notes");
}

onMounted(openPreferredNotesForSession);

watch(
    requestedAuditRun,
    (request) => {
        if (!request) return;
        if (request.sessionId && props.sessionId && request.sessionId !== props.sessionId) {
            return;
        }
        openDockTab("audit");
    },
    { immediate: true },
);

watch(
    () => props.sessionId,
    (next, previous) => {
        if (next && next !== previous) openPreferredNotesForSession();
    },
);

watch(
    () => ws.activeFilePath,
    (path) => {
        if (!path || props.isMobile) return;
        openDockTab("code");
    },
);

function toggleDock(): void {
    if (dockOpen.value) {
        collapseDock();
        return;
    }
    layout.value.dockCollapsed = false;
    layoutState.revealRightColumn();
}

defineExpose({
    openDockTab,
    openSessionConfigTab,
    dockOpen,
    toggleDock,
});
</script>

<template>
    <div class="flex h-full min-w-0 flex-1 flex-col">
        <!--
            task-184（D-1600 ③）：键盘命令的无障碍播报出口。
            「按了没反应」与「合理 no-op」在屏幕阅读器里必须可区分 ⇒ 动作做不了时也要有一句话。
        -->
        <p
            role="status"
            aria-live="polite"
            data-testid="workspace-container-nav-status"
            class="sr-only"
        >
            {{ containerNavStatus }}
        </p>
        <WorkspaceToolbar
            :workspace-id="workspaceId"
            :code-open="isMobile ? false : codeOpen"
            :changes-open="
                isMobile ? (mobileChangesOpen ?? false) && mobileAuxTab === 'changes' : changesOpen
            "
            :monitor-open="
                isMobile ? (mobileChangesOpen ?? false) && mobileAuxTab === 'monitor' : monitorOpen
            "
            :members-open="isMobile ? false : membersOpen"
            :members-unread="membersUnread"
            :delegation-open="isMobile ? false : delegationOpen"
            @agents="emit('agents')"
            @files="emit('files')"
            :files-open="isMobile ? false : dockOpen && filesPanelOpen"
            @toggle-files="toggleDockTab('files')"
            @toggle-code="handleToggleCode"
            @toggle-changes="handleToggleChanges"
            @toggle-notes="handleToggleNotes"
            @toggle-monitor="handleToggleMonitor"
            @toggle-members="handleToggleMembers"
            @toggle-delegation="toggleDockTab('delegation')"
            @toggle-audit="toggleDockTab('audit')"
        />

        <!--
            Mobile primary surface = the routed conversation. Files/editor stay a drill-down:
            clearing the file/directory selection returns to the chat instead of a blank editor.
        -->
        <div
            v-if="isMobile"
            data-testid="workspace-workbench-mobile"
            class="flex min-h-0 min-w-0 flex-1 flex-col"
        >
            <div
                v-if="ws.activeFilePath || ws.activeDirPath"
                data-testid="workspace-file-editor-mobile"
                class="flex min-h-0 min-w-0 flex-1 flex-col"
            >
                <FileEditor />
            </div>
            <slot v-else name="center" />
        </div>

        <!--
        D-1777/D-1778（task-65 A 段）：两栏各自是一个容器 —— 中栏（main，会话页签 + 路由内容）
        与右栏（right，dock 页签行 + 面板身体）。**目录树是右栏的 files 面板**（不占独立容器行、
        不参与容器级页签之外的特殊通道）；树宽 = 右栏 dock 宽（splitter 语义已退场，第 10 行 (a) 的已接受代价）。
    -->
        <div
            v-else
            :ref="setWorkbenchRoot"
            class="relative flex min-h-0 min-w-0 flex-1"
            data-testid="workspace-workbench"
            :data-layout-ready="workspaceLayoutReady"
        >
            <!--
                task-1867: widths come from CP. Until the first GET resolves, keep the
                default geometry out of sight instead of rendering it and jumping when
                the stored row arrives. The containers stay mounted so task-1868's tab
                state and the existing test selectors keep working.
            -->
            <div
                v-if="!workspaceLayoutReady"
                data-testid="workspace-layout-loading"
                class="absolute inset-0 z-10 flex items-center justify-center bg-card/80 text-sm text-muted-foreground"
                role="status"
                aria-live="polite"
            >
                {{ t("common.loading") }}
            </div>
            <!--
                task-81（D-1796 同族）：focus 时**中栏整列退场**，不只是把里面那一列藏起来。

                原来的写法只给 `workspace-main` 加了 `v-show="!dockFocus"`，而
                `workspace-center`（它的祖父，两个 `flex-1` 包装层之一）**照样 `flex-grow:1`**
                ⇒ 一个内容全空的盒子仍跟右栏各拿 50%。实测（1920×1080，focus 态）：
                `center 758.30 + dock 759.31 = workbench 1517.61`，即 `dock/workbench = 0.5003`
                —— 用户看到的就是「放大面板只占半页」的 758px 空白。
                把中栏设成 `display:none`（只改 DOM 的对照实验）⇒ 右栏立刻吃满 100.0%（三档视口全中）。

                **必须是 v-show 不能是 v-if**：D26-04 要求 ChatPanel 保持挂载 —— 卸载它会丢掉
                SSE 订阅与流式状态（`useSSE.ts:555-557`）。这里只是让整列不参与布局。
                `workspace-main` 自己那条 `v-show` 保留：单测与 e2e 断的就是它的 `style.display`。
            -->
            <div
                v-show="!dockFocus"
                data-testid="workspace-center"
                class="flex min-h-0 min-w-0 flex-1 flex-col"
            >
                <!--
                    task-174 / D-1545：窄屏「两栏仍然是两栏，同时只显示单栏、可以切换」的切换控件。
                    只在 single 形态渲染（今天即移动壳）；桌面形态不出现，不影响现有布局。
                -->
                <WorkspaceContainerSwitcher
                    v-if="containerMode === 'single'"
                    :active-column="effectiveActiveColumn"
                    @update:active-column="setActiveColumn"
                />
                <!--
                D-1777/D-1778：中栏容器 = 会话页签行 + 路由内容。**树列已搬走**（右栏 files 面板）。
            -->
                <div class="flex min-h-0 min-w-0 flex-1">
                    <!--
                    D26-04: focus hides this column with v-show (never v-if) — unmounting
                    ChatPanel would drop its SSE subscription and the streaming state mid-run,
                    so the column stays mounted and merely stops taking layout space.
                -->
                    <div
                        v-show="!dockFocus && mainVisible"
                        data-testid="workspace-main"
                        :class="[
                            'flex min-w-0 flex-1 flex-col bg-card transition-colors',
                            { 'ring-2 ring-inset ring-primary/60': mainDropHover },
                        ]"
                        :data-main-hidden="dockFocus ? 'true' : 'false'"
                        :data-main-column-visible="mainVisible ? 'true' : 'false'"
                        :data-dock-drop-target="mainDropHover ? 'true' : 'false'"
                        @dragenter="onMainDragEnter"
                        @dragover="onMainDragOver"
                        @dragleave="onMainDragLeave"
                        @drop="onMainDrop"
                    >
                        <!--
                            task-174（S2b）：内容容器页签行（页面/会话页签归这里）。
                            task-155：maxVisibleTabs=8 —— 溢出策略上限（照右栏 WorkspaceDock 形态）。
                            依据：1920 视口约 11 页签溢出 ⇒ 8 留余量；窄视口溢出由下拉兜
                            （固定上限、不做动态测量）；不传 = 旧行为（右栏/树行不传）。
                        -->
                        <WorkspaceContainerTabs
                            container-id="main"
                            :tabs="mainRowTabsForDisplay"
                            :active-id="mainContainerActiveId"
                            empty-row
                            :max-visible-tabs="8"
                            @select="selectMainTab"
                            @close="closeMainTab"
                            @row-key="onContainerRowKey"
                            @tab-move="moveDockTabWithin"
                            @tab-transfer="transferDockTab"
                            @tab-drop="dropDockTab"
                        >
                            <!--
                                task-140（D-1907 rev7）：main 行「+」= **组件选择器**，与右栏「+」
                                同一个组件、同一组选项（`WorkspaceContainerAddButton`）。仍落在行尾
                                    actions 槽的簇内首项（紧贴页签右侧）。task-1409：0 页签时这一行
                                收成**只承载行尾动作的窄条**（不再有「此容器暂无页签」占位文案）——
                                行尾的面板簇与右栏开合图标必须活在这里，不能随空态一起退场。
                            -->
                            <template #actions>
                                <WorkspaceContainerAddButton
                                    container-id="main"
                                    @create="createBlankTab('main')"
                                />
                                <!--
                                    task-118（D-1907 rev7）：**面板开关簇的宿主挂载点**。
                                    它原来在 `WorkspaceSecondaryNav` 的 `#workspace-nav-actions`
                                    （task-38 C1 把六簇从工具带投进那条带的右端）；会话页摘掉导航带后
                                    那条带不存在，宿主必须跟着走，否则六簇退回原地分支（桌面 md:hidden）
                                    ⇒ 桌面会话页六个面板开关整体消失。
                                    为什么落这里：这是**主列的一级列头**，正是 D-1907 §4.1 给右栏开合图标
                                    钉的位置（簇右侧接 `workspace-dock-toggle`），且右栏折叠后本行仍在。
                                    顺序：`+` 紧贴页签右侧（task-97）→ 面板簇 → 将来的开合图标。
                                    `id` / `data-testid` **保持原样不改名**：`WorkspaceToolbar` 用
                                    `getElementById("workspace-nav-actions")` 定位，改名只是无收益漂移。
                                -->
                                <div
                                    id="workspace-nav-actions"
                                    data-testid="workspace-secondary-nav-actions"
                                    class="flex shrink-0 items-center gap-1"
                                />
                                <!--
                                    task-88 ④（D-1907 §4.1 钉的位置）：右栏开合图标，簇右侧。
                                    aria-pressed = 右栏当前是否展开；折叠/展开两态图标互换。
                                    testid 是 canonical workspace-dock-toggle（Lead 2026-11-20 裁定：
                                    不留第二写法）。它不属于右栏内部 —— 折叠态右栏不渲染，控件必须
                                    活在这行才可能「折叠后还能打开」。
                                -->
                                <button
                                    v-if="!onSessionRoute"
                                    type="button"
                                    data-testid="workspace-dock-toggle"
                                    class="inline-flex min-h-7 min-w-7 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                    :aria-pressed="dockOpen"
                                    :aria-label="
                                        dockOpen
                                            ? t('workspace.dockToggleClose')
                                            : t('workspace.dockToggleOpen')
                                    "
                                    :title="
                                        dockOpen
                                            ? t('workspace.dockToggleClose')
                                            : t('workspace.dockToggleOpen')
                                    "
                                    @click="toggleDock"
                                >
                                    <PanelRightClose
                                        v-if="dockOpen"
                                        class="size-3.5"
                                        aria-hidden="true"
                                    />
                                    <PanelRightOpen v-else class="size-3.5" aria-hidden="true" />
                                </button>
                                <!--
                                    task-2257：会话审计的桌面入口。
                                    审计面板本身已按「当前会话」收窄；这里只把打开动作放到主列行尾，
                                    与右栏开合图标并列，不再新增一整行工具栏，也不改变 dock 的写入方。
                                -->
                                <button
                                    type="button"
                                    data-testid="workspace-audit-entry"
                                    class="hidden md:inline-flex min-h-7 min-w-7 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                    :aria-label="t('auditPanels.sessionTitle')"
                                    :title="t('auditPanels.sessionTitle')"
                                    @click="toggleDockTab('audit')"
                                >
                                    <History class="size-3.5" aria-hidden="true" />
                                </button>
                            </template>
                        </WorkspaceContainerTabs>
                        <DockPanelPicker
                            v-if="activeMainBlank"
                            :choices="panelChoices"
                            @select="choosePanel('main', $event)"
                        />
                        <div
                            v-else-if="activeMainDockTab"
                            data-testid="workspace-main-active-panel"
                            class="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden"
                        >
                            <WorkspaceDockPanelContent
                                :id="paneTabView(activeMainDockTab) ?? activeMainDockTab"
                                :session-id="sessionId"
                                :workspace-id="workspaceId"
                                @collapse-tree="toggleTree"
                                @close="collapseDock"
                                @mention="emit('mention', $event)"
                            />
                        </div>
                        <slot v-else name="center" />
                    </div>
                </div>
            </div>
            <!--
                D-1777/D-1778 第 5 行：折叠 ≠ 关闭。折叠 = `treeCollapsed` ⇒ **`files` 面板体**收成
                TREE_COLLAPSED_WIDTH 的 rail（`workspace-file-rail` 仍在、`workspace-tree-expand` 一键展开，
                见下方 `#files` slot）；关闭 = files 页签从右栏行关掉（或 dockCollapsed 整列收起），
                重开走主列行尾的开合图标 `workspace-dock-toggle` → 右栏「+」→ 选 `files`
                （task-137：工具栏那六颗图标已整体退役）。

                task-144 ③：**rail 不再与整个右栏二选一** —— 那一版把「折叠树」变成「右栏消失」，
                monitor/code/changes 一并不可达（实测读数见 `rightRowRendered` 上方注释）。

                task-1645 / D-1978：dockview 实验路径已冻结。它没有会话级右栏模型，
                与下面这条手写 dock 并行就会形成两套页签语义；产品入口只保留手写路径，
                组件源码留待单独立卡重做。
            -->
            <WorkspaceDock
                v-if="dockOpen && rightVisible"
                :tabs="rightTabsForDock"
                :active-tab="activeDockTab ?? ''"
                :width="effectiveDockWidth"
                :max-width="dockWidthMax"
                :fill="containerMode === 'single'"
                :default-width="DOCK_WIDTH_DEFAULT"
                :focus="dockFocus"
                @update:active-tab="setActiveDockTab"
                @close-tab="closeDockTab"
                @close="collapseDock"
                @update:width="setDockWidth"
                @toggle-focus="toggleDockFocus"
                @row-key="onContainerRowKey"
                @create-blank-tab="createBlankTab('right')"
                @tab-move="moveDockTabWithin"
                @tab-transfer="transferDockTab"
                @tab-drop="dropDockTab"
            >
                <!--
                    D-1777/D-1778：files = 目录树的面板身份（右栏容器）。树宽 = 右栏 dock 宽；
                    折叠走 treeCollapsed（**面板体收成 rail**，见下面本 slot 的 v-if，task-144 ③），
                    关闭 = 关掉 files 页签。
                -->
                <!--
                    task-144 ②：`files` 面板内容**不再在这里另写一份**，改走
                    `WorkspaceDockPanelContent`（dockview 路径同一个组件、同一个分支）。
                    这就是该组件头注释「两条渲染路径共用同一份、避免各写一遍而漂移」的本意 ——
                    此前 dockview 路径恰恰漏了 `files`，正是因为内容只在这个 slot 里。
                -->
                <template #files>
                    <!--
                        task-144 ③（Lead 2026-11-17 批）：**折叠 = 这个面板收起来**，所以 rail 收在
                        `files` 的**面板体**里，右栏行与其余页签（monitor/code/changes/…）照常渲染。
                        折叠不回收列宽（右栏仍 = dockWidth），这是裁定接受的取舍。
                    -->
                    <div
                        v-if="effectiveTreeCollapsed"
                        data-testid="workspace-file-rail"
                        class="flex h-full flex-col items-center gap-1 border-r border-border bg-surface-canvas py-2"
                        :style="{ width: TREE_COLLAPSED_WIDTH + 'px' }"
                    >
                        <button
                            type="button"
                            data-testid="workspace-tree-expand"
                            class="rounded p-1.5 text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                            :title="t('workspace.expandFiles')"
                            :aria-label="t('workspace.expandFiles')"
                            :aria-pressed="false"
                            @click="toggleTree"
                        >
                            <FolderTree class="size-4" aria-hidden="true" />
                        </button>
                    </div>
                    <WorkspaceDockPanelContent
                        v-else
                        id="files"
                        :session-id="sessionId"
                        :workspace-id="workspaceId"
                        @collapse-tree="toggleTree"
                        @close="collapseDock"
                        @mention="emit('mention', $event)"
                    />
                </template>
                <template #code>
                    <WorkspaceDockPanelContent
                        id="code"
                        :session-id="sessionId"
                        :workspace-id="workspaceId"
                        @close="collapseDock"
                        @mention="emit('mention', $event)"
                    />
                </template>
                <template #changes>
                    <WorkspaceDockPanelContent
                        id="changes"
                        :session-id="sessionId"
                        :workspace-id="workspaceId"
                        @close="collapseDock"
                        @mention="emit('mention', $event)"
                    />
                </template>
                <template #monitor>
                    <WorkspaceDockPanelContent
                        id="monitor"
                        :session-id="sessionId"
                        :workspace-id="workspaceId"
                        @close="collapseDock"
                        @mention="emit('mention', $event)"
                    />
                </template>
                <template #members>
                    <WorkspaceDockPanelContent
                        id="members"
                        :session-id="sessionId"
                        :workspace-id="workspaceId"
                        @close="collapseDock"
                        @mention="emit('mention', $event)"
                    />
                </template>
                <template #delegation>
                    <WorkspaceDockPanelContent
                        id="delegation"
                        :session-id="sessionId"
                        :workspace-id="workspaceId"
                        @close="collapseDock"
                        @mention="emit('mention', $event)"
                    />
                </template>
                <!-- task-2183：审计固定落在右栏；既认 pane id，也认旧的裸 id（读侧兼容）。 -->
                <template #audit>
                    <WorkspaceDockPanelContent
                        id="audit"
                        :session-id="sessionId"
                        :workspace-id="workspaceId"
                        @close="collapseDock"
                        @mention="emit('mention', $event)"
                    />
                </template>
                <!--
                    task-129：pane 形态页签（今天只有 `pane:right:session-config:<sid>`）的面板体。
                    `WorkspaceDock` 的面板体来自父级具名 slot（`<slot :name="activeTab">`），静态 7 值
                    各自写了一份；pane id 是动态的 ⇒ 只能在这里按当前页签集合 v-for 生成。
                    内容仍走 `WorkspaceDockPanelContent`（138 已实现 session-config 分支），两条渲染
                    路径（手写 dock / dockview 壳）共用同一份，不在这里另写一遍。
                -->
                <template v-for="tab in paneDockTabs" :key="tab.id" #[tab.id]>
                    <WorkspaceDockPanelContent
                        :id="tab.id"
                        :session-id="sessionId"
                        :workspace-id="workspaceId"
                        @close="collapseDock"
                        @mention="emit('mention', $event)"
                    />
                </template>
                <template v-if="blankTabs.right" #[blankTabs.right.id]>
                    <DockPanelPicker
                        :choices="panelChoices"
                        @select="choosePanel('right', $event)"
                    />
                </template>
            </WorkspaceDock>
        </div>
    </div>
</template>

<style scoped>
/*
 * Resize-follow fix for the file rail: same contract as the dock/sidebar — the rail
 * follows the pointer via a direct width write and its content stops hit-testing.
 * The dock separator is the exception: the drag starts on it, so it must stay
 * hit-testable for the same gesture's mouseup/click/dblclick.
 */
.is-resizing {
    will-change: width;
}

.is-resizing :deep(*:not([data-testid="dock-resizer"])) {
    pointer-events: none;
}
</style>
