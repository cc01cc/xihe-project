<script setup lang="ts">
import { computed, ref } from "vue";
import { useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import {
    CalendarDays,
    CircleUser,
    FolderOpen,
    Inbox,
    LayoutGrid,
    ListChecks,
    LogOut,
    MessageSquare,
    MoreHorizontal,
    PanelLeftClose,
    Plus,
    Search,
    Settings,
    X,
} from "@lucide/vue";
import {
    DropdownMenu,
    DropdownMenuContent,
    DropdownMenuItem,
    DropdownMenuTrigger,
} from "../ui/dropdown-menu";
import {
    AlertDialog,
    AlertDialogAction,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../ui/alert-dialog";
import StandaloneSessionDialog from "./StandaloneSessionDialog.vue";
import SidebarRail from "./SidebarRail.vue";
import { useSidebarRail } from "./useSidebarRail";
import { useAuthStore } from "../../stores/auth";
import { toast } from "vue-sonner";
import WorkspaceSessionGroups from "../../features/workspace/chat/components/WorkspaceSessionGroups.vue";
import UserQuestionsEntry from "../../features/workspace/components/UserQuestionsEntry.vue";
import WorkspaceCreateDialog from "../../features/workspace/components/WorkspaceCreateDialog.vue";
import WorkspaceSourceImportDialog from "../../features/workspace/components/WorkspaceSourceImportDialog.vue";
import { useWorkspaceStore } from "../../features/workspace/stores/workspace";
import { useGlobalRailState } from "./globalRailState";
// PLAN-0762 T2.1：NavRail 已提升到全局层（App.vue 常驻），本组件只管工作区导航面板。
import {
    standaloneChatPath,
    WORKSPACE_PICKER_PATH,
    workspacePath,
    workspaceSessionsPath,
} from "../../lib/routes";
import { useSessionStore } from "../../stores/session";
import { defaultLayerPath } from "../../lib/settingsIa";
import { CALENDAR_PATH, NOTIFICATIONS_PATH, SCHEDULED_TASKS_PATH } from "../../lib/globalModules";

const props = defineProps<{
    /**
     * S5-W2: the shell yielded the navigation panel to protect the workspace main
     * column. Render-only — the stored `open` state is untouched, so widening the
     * window restores the panel exactly as the user left it.
     */
    forceCollapsed?: boolean;
    open: boolean;
    width: number;
    isMobile: boolean;
    /**
     * 移动抽屉的显式宽度。抽屉在 AppLayout 中 Teleport 到 body，不再由
     * SplitterPanel 提供宽度；不传时保持旧的 `width: 100%` 契约。
     */
    mobileWidth?: number;
    /**
     * PLAN-0753 T3: the shell's splitter bridge owns the pointer/keyboard resize;
     * this is render-only state for transition suppression, layer promotion and the
     * live width bubble. Never a width channel of its own.
     */
    resizing?: boolean;
}>();

const emit = defineEmits<{
    "update:open": [value: boolean];
    /** task-1469：rail 里的展开请求（半塌陷时 `open` 已是 true，需要壳层显式回到 min）。 */
    expand: [];
}>();

const router = useRouter();
const { t } = useI18n();
const auth = useAuthStore();
const sessionStore = useSessionStore();
const globalRail = useGlobalRailState();
const isOpen = computed(() => Boolean(props.open) && !props.forceCollapsed);
/**
 * task-1681：工作台导航是否被全局 rail 折叠压住。它是**渲染前提**，不是工作台自己的
 * 展开状态 —— 工作台只写 `storedNavOpen`，从不回写全局 rail。
 */
const railCollapsed = computed(() => !globalRail.value.open);

/**
 * task-1469：只看 `open` 不够 —— reka 会把面板塌到 `collapsed-size` 而不改 `open`
 * （拖到 rail / 视口把面板压到 min 以下）。实际宽度必须参与排版判定，否则 56px 面板
 * 仍走展开态（每行一个字竖排）。观测的是 aside 自身宽度，与 reka 的 flex 几何同源。
 */
const asideRef = ref<HTMLElement | null>(null);
const { railByWidth, beginExpand } = useSidebarRail({
    asideRef,
    isMobile: () => props.isMobile,
    open: () => isOpen.value,
    width: () => props.width,
    resizing: () => Boolean(props.resizing),
    onCollapse: () => emit("update:open", false),
});

/**
 * PLAN-0762 T2.1：全局条移到 App.vue 之后，桌面折叠态不再靠 rail 的展开按钮回归 ——
 * 折叠后本组件渲染一条 56px 的"折叠条"（只含展开控件），宽度由 AppLayout 的
 * SplitterPanel `collapsed-size=RAIL_WIDTH` 决定，语义与原 P-class 修复一致：
 * 面板关闭时仍然有可见、可点的重新打开入口。task-1469：自动让位（forceCollapsed）
 * 也走 rail 排版（只隐藏展开按钮），不再把展开正文塞进 56px。
 */
const showCollapsedStrip = computed(
    () => !props.isMobile && (props.forceCollapsed || !isOpen.value || railByWidth.value),
);

function expandSidebar() {
    // 折叠条的「展开导航面板」恢复整套导航：先打开全局 rail，再打开工作台面板。
    // 全局 rail 上自己的控件仍可独立收起，不会反向改变工作台存储态。
    if (railCollapsed.value) {
        globalRail.value = { ...globalRail.value, open: true };
    }
    beginExpand();
    emit("update:open", true);
    emit("expand");
}

const panelStyle = computed(() =>
    props.isMobile
        ? { width: props.mobileWidth == null ? "100%" : `${props.mobileWidth}px` }
        : undefined,
);
const drawerFrameStyle = computed(() =>
    props.isMobile && props.mobileWidth != null ? { width: `${props.mobileWidth}px` } : undefined,
);

/**
 * task-352 / `D-1206`：分组头与会话项各自的「新建」都落到**那个工作区**，不是当前工作区。
 * 「新建会话」⇒ 落工作区根页（会话索引），再以 `newChat=1` 创建并打开具体会话。
 */
function startNewChatInWorkspace(workspaceId: string) {
    void router.push({ path: workspaceSessionsPath(workspaceId), query: { newChat: "1" } });
}

/**
 * task-1441：独立会话入口迁入区头「⋯」菜单（原搜索行「＋」两项菜单已删除）。
 * 独立会话不进任何工作区，所以它不复用工作区行「＋」。
 */
const standaloneDialogOpen = ref(false);

function openStandaloneDialog() {
    standaloneDialogOpen.value = true;
}

function onStandaloneCreated(sessionId: string) {
    void router.push(standaloneChatPath(sessionId));
}

function toggleSidebar() {
    emit("update:open", !props.open);
}

/**
 * PLAN-0753 T3: 指针 / 键盘 / 双击三条 resize 路径整体上移到壳层（AppLayout 的
 * `useSplitterPanelBridge`）——aside 现在是 splitter panel #1，宽度由 reka 的
 * flex-grow 拥有，本组件不再写 `style.width`、也不再 emit `update:width`。
 * 只剩两件 render-only 的事：`resizing` 驱动 will-change / transition 抑制，
 * 以及把气泡元素暴露给桥接做**命令式**文本写入（不建响应式宽度通道）。
 */
const bubbleRef = ref<HTMLElement | null>(null);
defineExpose({ bubbleRef });

function clearSearch() {
    sessionStore.searchQuery = "";
}

/**
 * D-1220 ②（task-365 B）：「新建工作区 / 导入源」从页内右上角搬进左栏「工作区」区头。
 * 两者都是**对一级列表做的事**（DSH 的 workspace.add 也在区头/菜单，不在工作区行上）；
 * 行上的 `+` 保持「在该工作区新建会话」语义，两者不可混用（D-1206）。
 *
 * <p><b>task-147 / DSD-1514：动作不再走 query 深链。</b>旧实现 push
 * `/workbench?create=1`，把「打开对话框」交给**落点页**消费，而落点页由守卫决定：本 tab
 * 已有工作区上下文时守卫把 `workspace-home` 重定向回工作区落点并透传 query
 * （`router/index.ts` 的 workspace-home 分支），落到会话页时 `WorkspaceView` 消费、
 * 落到工作区二级页（environment / settings / members / resources / scheduled-tasks）时
 * **无人消费** ⇒ 点了没反应。实测读数见
 * `internal/A03-xihe/evidence/2026-11-21-add-workspace-entry/reading-before.json`
 * （`create-on-environment` / `create-on-settings`：URL 停在 `?create=1`，对话框 count=0）。</p>
 *
 * <p>左栏是**全局 chrome**（AppLayout 恒在），所以对话框改由本组件常驻挂载 —— 与
 * `StandaloneSessionDialog` 同一口径，与路由、与守卫落点无关。`?create=1` /
 * `?importSource=1` 深链仍然可用（`WorkspacePicker` / `WorkspaceView` 各自保留消费者），
 * 站内入口只是不再依赖它。</p>
 */
const workspaceCreateOpen = ref(false);
const sourceImportOpen = ref(false);
/** 导入源对话框的目标工作区：打开时定格，避免中途切工作区后导入到别处。 */
const sourceImportWorkspaceId = ref("");

function openAddWorkspace() {
    workspaceCreateOpen.value = true;
}

async function openImportSource() {
    if (!auth.currentWorkspaceId) {
        await auth.hydrateWorkspace();
    }
    const workspaceId = auth.currentWorkspaceId;
    if (!workspaceId) {
        toast.error(t("sidebar.noWorkspace"));
        return;
    }
    sourceImportWorkspaceId.value = workspaceId;
    sourceImportOpen.value = true;
}

/** 创建成功 → 直达新工作区（与 `WorkspaceView.handleWorkspaceCreated` 同形）。 */
function onWorkspaceCreated(workspaceId: string) {
    workspaceCreateOpen.value = false;
    void router.push(workspacePath(workspaceId));
}

/**
 * 选中工作区后，GlobalRail 的「工作台」仍会按 tab 上下文回到当前工作区。
 * 选择面必须另有一条显式站内入口：走 `/workspace` 这个路由锚点，
 * 守卫与 `WorkspacePicker` 才会把它识别为「用户明确要看工作区列表」。
 */
function navigateWorkspacePicker() {
    void router.push(WORKSPACE_PICKER_PATH);
}

function navigateGlobal(path: string) {
    void router.push(path);
}

/**
 * 导入完成：关对话框，并在**文件树确实已加载**时刷新它（与 `WorkspaceView` 里
 * `@completed` 的 `ws.refreshTree()` 保平）。树从未加载过（例如用户停在二级页）
 * 就不凭空拉一次 —— 那也是原来的行为。
 */
function onSourceImportCompleted() {
    sourceImportOpen.value = false;
    if (auth.currentWorkspaceId !== sourceImportWorkspaceId.value) return;
    const ws = useWorkspaceStore();
    if (ws.treeLoadedAt !== null) void ws.refreshTree();
}

/** task-113：指向最终地址（`lib/settingsIa` 的 SSOT），不再依赖 `/settings/config` 的 redirect。 */
function navigateSettings() {
    void router.push(defaultLayerPath("instance"));
}

/** task-1434：与 GlobalRail 同口径 —— 退出登录先确认，取消则原地不动、不产生登出请求。 */
const logoutConfirmOpen = ref(false);

function requestLogout() {
    logoutConfirmOpen.value = true;
}

function handleLogout() {
    logoutConfirmOpen.value = false;
    auth.logout();
    void router.push("/login");
}
</script>

<template>
    <aside
        ref="asideRef"
        data-testid="sidebar"
        :aria-label="t('sidebar.panelLabel')"
        :aria-hidden="isMobile && !open ? 'true' : undefined"
        :inert="isMobile && !open ? true : undefined"
        :style="drawerFrameStyle"
        class="flex h-full overflow-hidden bg-surface-canvas border-r border-sidebar-border"
        :class="[
            isMobile ? 'fixed left-0 top-0 z-40' : 'relative min-w-0',
            { 'shadow-lg': isMobile && open, 'is-resizing': resizing },
            resizing
                ? 'transition-none'
                : isMobile
                  ? 'transition-[width] duration-300'
                  : 'transition-none',
        ]"
    >
        <!--
            桌面折叠态：56px 折叠条（展开控件 + 检索入口）。全局条在 App.vue，不在这里。
            task-173 / `DSD-1464`：折叠后原先只剩展开按钮 ⇒ 检索功能**真丢**（其余两条缺口只是位置不对）。
            现在补检索图标按钮 + reka-ui Popover 检索框（形态 A）；展开按钮原样保留（e2e ⑥E2 断言它可见）。
        -->
        <SidebarRail
            v-if="showCollapsedStrip"
            :can-expand="!forceCollapsed"
            :global-rail-collapsed="railCollapsed"
            @expand="expandSidebar"
        />
        <!-- 桌面：panel #1 的剩余宽度全部归导航面板（全局条不在其中）。折叠态改渲染上面的折叠条。 -->
        <div
            v-else
            id="sidebar-panel"
            data-testid="sidebar-panel"
            :aria-hidden="!isMobile && !open ? 'true' : undefined"
            :inert="!isMobile && !open ? true : undefined"
            class="relative flex h-full min-w-0 flex-col overflow-hidden"
            :class="isMobile ? undefined : 'flex-1'"
            :style="panelStyle"
        >
            <!--
                D-1229（并入 task-365 B）：这一行是**左栏区头**，不再显示当前工作区名。
                此前工作区名在左栏出现两次（本行 + 分组头）再加行2 面包屑 = 三重冗余；
                现在名字只由分组头（列表内高亮）与面包屑表达，本行只回答「这一栏是什么」，
                并承载**对一级列表做的事**（导入源 / 新建工作区 / 新建独立会话）。
                位置与高度不变（h-14 = 14 × 4 = 56px，4px 栅格；D-1842 前曾是 14 × 3.5 = 49px）：
                换内容不换组件（D-1229）。
            -->
            <div
                data-testid="sidebar-workspaces-header"
                class="flex h-14 shrink-0 items-center gap-1.5 px-2"
            >
                <span
                    class="flex min-w-0 flex-1 items-center px-2 text-sm font-medium tracking-wider text-muted-foreground"
                >
                    <span class="truncate">{{ t("sidebar.workspacesSection") }}</span>
                </span>
                <!--
                    task-89 ①：区头三个动作**常驻可见**（32px 命中区、gap-1.5、hover 底、aria-label），
                    一律不做「hover 才出现」—— hover-only 在触摸与键盘下等于不存在。
                    task-1023（2026-11-24 用户裁定）：「新建工作区」一步直达 —— `+` 本身直接打开
                    创建弹窗（旧实现是 `+` → 菜单 →「添加 Workspace」两步）。导入源不再是它的
                    同级菜单项，而是紧邻的独立 chevron 菜单（仍是一级列表动作）；与工作区行上的
                    `+`（在该组新建会话）语义分开（D-1206）。
                -->
                <button
                    type="button"
                    data-testid="sidebar-new-workspace"
                    class="flex h-8 shrink-0 items-center gap-1 rounded-md px-1.5 text-xs font-medium text-muted-foreground transition-colors hover:bg-sidebar-accent hover:text-sidebar-accent-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    :aria-label="t('sidebar.newWorkspace')"
                    :title="t('sidebar.newWorkspace')"
                    @click="openAddWorkspace"
                >
                    <Plus class="size-3.5 shrink-0" aria-hidden="true" />
                    <span class="truncate">{{ t("sidebar.newWorkspace") }}</span>
                </button>
                <DropdownMenu>
                    <DropdownMenuTrigger as-child>
                        <button
                            type="button"
                            data-testid="sidebar-workspace-actions"
                            class="flex h-8 w-8 shrink-0 items-center justify-center rounded-md text-muted-foreground transition-colors hover:bg-sidebar-accent hover:text-sidebar-accent-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                            :aria-label="t('sidebar.moreActions')"
                            :title="t('sidebar.moreActions')"
                        >
                            <MoreHorizontal class="size-4" aria-hidden="true" />
                        </button>
                    </DropdownMenuTrigger>
                    <!-- task-1446：与工作区行 ⋯ 菜单同口径（p-1.5 / 32px 行 / rounded-lg / gap-2）。 -->
                    <DropdownMenuContent align="end" class="w-56 p-1.5">
                        <DropdownMenuItem
                            data-testid="sidebar-all-workspaces"
                            class="gap-2 rounded-lg px-2 py-1.5 [&_svg]:text-muted-foreground"
                            @select="navigateWorkspacePicker"
                        >
                            <LayoutGrid class="size-4" aria-hidden="true" />
                            {{ t("sidebar.allWorkspaces") }}
                        </DropdownMenuItem>
                        <DropdownMenuItem
                            data-testid="sidebar-import-source"
                            class="gap-2 rounded-lg px-2 py-1.5 [&_svg]:text-muted-foreground"
                            @select="openImportSource"
                        >
                            <FolderOpen class="size-4" aria-hidden="true" />
                            {{ t("workspace.importSource") }}
                        </DropdownMenuItem>
                        <!-- task-1441：独立会话入口从搜索行「＋」菜单迁入区头「⋯」，作为带名项保留可发现性。 -->
                        <DropdownMenuItem
                            data-testid="sidebar-new-chat-standalone"
                            class="gap-2 rounded-lg px-2 py-1.5 [&_svg]:text-muted-foreground"
                            @select="openStandaloneDialog"
                        >
                            <MessageSquare class="size-4" aria-hidden="true" />
                            {{ t("sidebar.newChatStandalone") }}
                        </DropdownMenuItem>
                    </DropdownMenuContent>
                </DropdownMenu>
            </div>

            <!-- PLAN-0660 T5.21：有欠答才占位；全局「消息」入口已归 GlobalRail。 -->
            <div class="px-3 pb-2">
                <UserQuestionsEntry />
            </div>

            <!--
                task-1441：搜索行不再承载「新建」入口 —— 原先一个「＋」下拉同时代表
                「在此工作区新建 / 新建独立会话」两义，已删除。工作区内新建交给工作区行常显「＋」，
                独立会话入口迁入区头「⋯」菜单（`sidebar-new-chat-standalone`）。
            -->
            <div class="px-3 pb-2">
                <div class="sidebar-search-row flex items-center gap-1 overflow-hidden">
                    <div class="relative min-w-0 flex-1">
                        <Search
                            class="pointer-events-none absolute left-2 top-1/2 size-3.5 -translate-y-1/2 text-muted-foreground"
                            aria-hidden="true"
                        />
                        <input
                            v-model="sessionStore.searchQuery"
                            data-testid="sidebar-session-search"
                            type="text"
                            autocomplete="off"
                            class="w-full rounded-md border border-sidebar-border bg-background py-1.5 pl-7 pr-7 text-sm text-sidebar-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                            :placeholder="t('sidebar.search')"
                            :aria-label="t('sidebar.searchSessions')"
                        />
                        <button
                            v-if="sessionStore.searchQuery"
                            type="button"
                            data-testid="sidebar-search-clear"
                            class="absolute right-1 top-1/2 -translate-y-1/2 rounded p-1 text-muted-foreground transition-colors hover:bg-sidebar-accent"
                            :aria-label="t('sidebar.clearSearch')"
                            :title="t('sidebar.clearSearch')"
                            @click="clearSearch"
                        >
                            <X class="size-3.5" aria-hidden="true" />
                        </button>
                    </div>
                </div>
            </div>

            <!--
                task-1432（B 方案）：合成区头「工作区 · 会话 N」已删除 —— 三层由结构表达
                （区头 = 面板标题，工作区组 = 一级分组，会话行 = 二级项），不再用一行拼接标题
                兼做计数。工作区组自身的「展开更多（+50）」承载列表长度控制。
            -->
            <WorkspaceSessionGroups
                @new-session="startNewChatInWorkspace"
                @new-standalone-session="openStandaloneDialog"
            />

            <!--
                task-1441：收起导航面板固定在左栏底部（区头不再承载），
                与移动端设置/退出同一底栏语义。
            -->
            <div v-if="!isMobile" class="shrink-0 border-t border-sidebar-border px-3 py-2">
                <button
                    type="button"
                    data-testid="sidebar-collapse"
                    :aria-label="t('sidebar.collapse')"
                    :title="t('sidebar.collapse')"
                    :aria-expanded="open"
                    class="flex w-full items-center gap-2 rounded-lg px-3 py-2 text-sm text-sidebar-foreground transition-colors hover:bg-sidebar-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    @click="toggleSidebar"
                >
                    <PanelLeftClose class="size-4" aria-hidden="true" />
                    <span class="truncate">{{ t("sidebar.collapse") }}</span>
                </button>
            </div>

            <StandaloneSessionDialog
                :show="standaloneDialogOpen"
                @close="standaloneDialogOpen = false"
                @created="onStandaloneCreated"
            />

            <!--
                task-147 / DSD-1514：区头两个动作的**全局载体**。挂在左栏（AppLayout 恒在）
                而不是挂到某个路由落点，所以「点了有没有反应」不再取决于守卫把 workspace-home
                重定向到了哪一页（会话页 / 环境页 / 设置页 / 成员页 …）。
            -->
            <WorkspaceCreateDialog
                :open="workspaceCreateOpen"
                @close="workspaceCreateOpen = false"
                @created="onWorkspaceCreated"
            />
            <WorkspaceSourceImportDialog
                :open="sourceImportOpen"
                :workspace-id="sourceImportWorkspaceId"
                @close="sourceImportOpen = false"
                @completed="onSourceImportCompleted"
            />

            <div
                v-if="isMobile"
                class="shrink-0 space-y-1 border-t border-sidebar-border px-3 py-3"
            >
                <!--
                    移动端没有 GlobalRail。首页 picker 提供同样入口；进入工作区后，
                    这一组把全局面继续留在现有侧栏抽屉里，不另造移动导航壳。
                -->
                <nav class="space-y-1" :aria-label="t('workspacePicker.linksTitle')">
                    <a
                        :href="WORKSPACE_PICKER_PATH"
                        data-testid="sidebar-all-workspaces"
                        class="flex w-full items-center gap-2 rounded-lg px-3 py-2 text-sm text-sidebar-foreground transition-colors hover:bg-sidebar-accent"
                        @click.prevent="navigateWorkspacePicker"
                    >
                        <LayoutGrid class="size-4" aria-hidden="true" />
                        {{ t("sidebar.allWorkspaces") }}
                    </a>
                    <a
                        :href="CALENDAR_PATH"
                        data-testid="sidebar-global-calendar"
                        class="flex w-full items-center gap-2 rounded-lg px-3 py-2 text-sm text-sidebar-foreground transition-colors hover:bg-sidebar-accent"
                        @click.prevent="navigateGlobal(CALENDAR_PATH)"
                    >
                        <CalendarDays class="size-4" aria-hidden="true" />
                        {{ t("workspaceNav.calendar") }}
                    </a>
                    <a
                        :href="NOTIFICATIONS_PATH"
                        data-testid="sidebar-global-messages"
                        class="flex w-full items-center gap-2 rounded-lg px-3 py-2 text-sm text-sidebar-foreground transition-colors hover:bg-sidebar-accent"
                        @click.prevent="navigateGlobal(NOTIFICATIONS_PATH)"
                    >
                        <Inbox class="size-4" aria-hidden="true" />
                        {{ t("common.messages") }}
                    </a>
                    <a
                        :href="SCHEDULED_TASKS_PATH"
                        data-testid="sidebar-global-scheduled-tasks"
                        class="flex w-full items-center gap-2 rounded-lg px-3 py-2 text-sm text-sidebar-foreground transition-colors hover:bg-sidebar-accent"
                        @click.prevent="navigateGlobal(SCHEDULED_TASKS_PATH)"
                    >
                        <ListChecks class="size-4" aria-hidden="true" />
                        {{ t("workspacePicker.linkAutomations") }}
                    </a>
                </nav>
                <!-- task-1441：收起/关闭面板从区头移到底栏（桌面版见上方 sidebar-collapse）。 -->
                <button
                    data-testid="sidebar-close"
                    :aria-expanded="open"
                    class="w-full flex items-center gap-2 px-3 py-2 rounded-lg text-sm text-sidebar-foreground hover:bg-sidebar-accent transition-colors"
                    @click="toggleSidebar"
                >
                    <PanelLeftClose class="size-4" aria-hidden="true" />
                    {{ t("sidebar.collapse") }}
                </button>
                <!-- task-36 ③ 的移动端紧凑语言开关：**已移除**（D-899，用户「语言切换放到设置里吧」；
                     Lead 裁定不分 rail/抽屉：移动端保留 = 两个入口）。移动端同走
                     设置页 · 用户层 · user-preference（/settings/user/user-preference）。 -->
                <div class="flex items-center gap-2 px-3 py-2 text-sm text-sidebar-foreground/70">
                    <CircleUser class="size-4" aria-hidden="true" />
                    <span class="truncate">{{ auth.userName }}</span>
                </div>
                <button
                    data-testid="sidebar-settings"
                    class="w-full flex items-center gap-2 px-3 py-2 rounded-lg text-sm text-sidebar-foreground hover:bg-sidebar-accent transition-colors"
                    @click="navigateSettings"
                >
                    <Settings class="size-4" aria-hidden="true" />
                    {{ t("sidebar.settings") }}
                </button>
                <button
                    data-testid="sidebar-logout"
                    class="w-full flex items-center gap-2 px-3 py-2 rounded-lg text-sm text-sidebar-foreground hover:bg-sidebar-accent transition-colors"
                    @click="requestLogout"
                >
                    <LogOut class="size-4" aria-hidden="true" />
                    {{ t("sidebar.logout") }}
                </button>
            </div>

            <!-- task-1434：移动端底部的退出登录与全局条同走二次确认。 -->
            <AlertDialog
                :open="logoutConfirmOpen"
                @update:open="(value: boolean) => (logoutConfirmOpen = value)"
            >
                <AlertDialogContent data-testid="sidebar-logout-confirm">
                    <AlertDialogHeader>
                        <AlertDialogTitle>{{ t("sidebar.logoutConfirmTitle") }}</AlertDialogTitle>
                        <AlertDialogDescription>
                            {{ t("sidebar.logoutConfirmBody") }}
                        </AlertDialogDescription>
                    </AlertDialogHeader>
                    <AlertDialogFooter>
                        <AlertDialogCancel data-testid="sidebar-logout-cancel">
                            {{ t("common.cancel") }}
                        </AlertDialogCancel>
                        <AlertDialogAction
                            variant="destructive"
                            data-testid="sidebar-logout-confirm-action"
                            @click="handleLogout"
                        >
                            {{ t("sidebar.logout") }}
                        </AlertDialogAction>
                    </AlertDialogFooter>
                </AlertDialogContent>
            </AlertDialog>

            <!--
                PLAN-0753 T3: 宽度气泡的显隐由壳层桥接的 `resizing` 驱动，文本由桥接在
                `@resize` 里**命令式**写入（textContent）——不建响应式宽度通道。
            -->
            <span
                v-if="resizing"
                ref="bubbleRef"
                data-testid="sidebar-resize-bubble"
                aria-hidden="true"
                class="pointer-events-none absolute -right-1 top-1/2 z-30 translate-x-full -translate-y-1/2 rounded bg-foreground/85 px-1.5 py-0.5 text-xs tabular-nums text-background"
            />
        </div>
    </aside>
</template>

<style scoped>
/*
 * PLAN-0753 T3: reka 拥有 panel 宽度（flex-grow），拖拽期间抑制 transition 并把
 * 子节点设为 pointer-events: none —— 内容不会跟着每次 pointermove 重排，手感与
 * PLAN-0626 的"跟手不走响应式"一致。will-change 指向实际被动画的属性。
 */
/*
 * task-89 ④：面板是 inline-size 容器。展开动画期间 flex-grow 会把面板从 56px 拉到目标宽，
 * 那一瞬 58px 的搜索框与 28px 的新建会话按钮会相交 —— 面板窄于任何可用宽度时整行让位。
 */
#sidebar-panel {
    container-type: inline-size;
}

@container (max-width: 15rem) {
    .sidebar-search-row {
        display: none;
    }
}

.is-resizing {
    will-change: flex-grow;
}

.is-resizing :deep(*) {
    pointer-events: none;
}
</style>
