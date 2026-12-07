<script setup lang="ts">
import { computed, onMounted, onUnmounted, provide, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { PanelLeftOpen } from "@lucide/vue";
import { useWindowSize } from "@vueuse/core";
import { SplitterGroup, SplitterPanel, SplitterResizeHandle } from "reka-ui";
import Sidebar from "../components/sidebar/Sidebar.vue";
import SashGrip from "../components/shared/SashGrip.vue";
import WorkspaceTabBar from "../features/workspace/components/WorkspaceTabBar.vue";
import SseSubscriberLimitNotice from "../features/workspace/components/SseSubscriberLimitNotice.vue";
import { useUserChannelSse } from "../features/workspace/chat/useUserChannelSSE";
import { useSecurityNotices } from "../features/notifications/useSecurityNotices";
import {
    clearInactiveWorkspaceSseLimits,
    clearSseSubscriberLimit,
    reportSseSubscriberLimit,
    useSseSubscriberLimit,
    workspaceSseChannel,
} from "../features/workspace/composables/sseSubscriberLimit";
import { useSessionParticipantsStore } from "../features/workspace/stores/sessionParticipants";
import { useUserQuestionsStore } from "../features/workspace/stores/userQuestions";
import { useAgentStore } from "../stores/agent";
import { useAuthStore } from "../stores/auth";
import { useSessionStore } from "../stores/session";
import { useWorkspaceStore } from "../features/workspace/stores/workspace";
import { useWorkspaceConnectionStore } from "../stores/workspaceConnection";
import { workspaceSessionPath } from "../lib/routes";
import {
    NAV_WIDTH_DEFAULT,
    NAV_WIDTH_KEYBOARD_STEP,
    NAV_WIDTH_MAX,
    NAV_WIDTH_MIN,
    RAIL_WIDTH,
    WORKSPACE_LAYOUT_KEY,
    clampNavWidth,
    clampNavWidthForViewport,
    legacyLayoutStorageKeys,
    mobileDrawerWidth,
    useWorkspaceLayout,
} from "../composables/useWorkspaceLayout";
import { useUserLayoutState } from "../composables/useUserLayout";
import {
    useSplitterPanelBridge,
    type SplitterPanelExposed,
} from "../composables/useSplitterPanelBridge";
import { useNavSplitterPolicy } from "../components/sidebar/useNavSplitterPolicy";

const mobileMediaQuery =
    typeof window === "undefined" || typeof window.matchMedia !== "function"
        ? null
        : window.matchMedia("(max-width: 767px)");
const isMobile = ref(mobileMediaQuery?.matches ?? false);
/**
 * The layout composables below read `auth.user` in a synchronous watch getter.
 * Initialise the store first so setup cannot hit the temporal dead zone.
 */
const auth = useAuthStore();
/**
 * task-1823：移动抽屉不能复用桌面 `navOpen`。桌面 `navOpen` 是
 * `storedNavOpen && globalRail.open` 的派生值；移动端没有 GlobalRail，
 * 默认折叠的 rail 会把抽屉永久短路成 `false`，点击按钮只写存储态。
 */
const mobileNavOpen = ref(false);
const globalLayout = useUserLayoutState({ scope: () => ({ kind: "global" }) });
const workspaceLayout = useWorkspaceLayout({ isMobile, globalLayout });
watch(
    () => auth.user?.id ?? null,
    () => void globalLayout.reload(),
);
const { navOpen, navWidth, effectiveNavWidth, navYielded } = workspaceLayout;
// S5-W2: the workbench publishes its squeeze demand here (single geometry owner).
provide(WORKSPACE_LAYOUT_KEY, workspaceLayout);
const route = useRoute();
const router = useRouter();
const { t } = useI18n();
const agentStore = useAgentStore();
const sessionStore = useSessionStore();
const workspaceStore = useWorkspaceStore();
const workspaceConnection = useWorkspaceConnectionStore();
const currentSseWorkspaceId = computed(() => {
    const fromRoute = route.params.workspaceId;
    if (typeof fromRoute === "string" && fromRoute) return fromRoute;
    return auth.currentWorkspaceId ?? null;
});
const currentWorkspaceSseChannel = computed(() => {
    const id = currentSseWorkspaceId.value;
    return id ? workspaceSseChannel(id) : null;
});
const { isActive: workspaceSseLimitActive } = useSseSubscriberLimit(currentWorkspaceSseChannel);
const { isActive: userChannelLimitActive } = useSseSubscriberLimit("user-channel");
watch(currentWorkspaceSseChannel, (channel) => clearInactiveWorkspaceSseLimits(channel), {
    immediate: true,
});
/**
 * 首次订阅和“重连”不是同一件事：页面刚挂载时 leader 先进入 `acquiring`，
 * 此时还没有任何已建立的连接可“切换”。只在当前订阅周期内至少成功连过一次后，
 * 后续 `connecting` 才显示 reconnecting 横幅；首次连接失败仍由 disconnected 分支报告。
 */
const hasConnectedForCurrentSubscription = ref(false);
watch(
    () => [workspaceConnection.subscribed, workspaceConnection.connected] as const,
    ([subscribed, connected]) => {
        if (!subscribed) {
            hasConnectedForCurrentSubscription.value = false;
            return;
        }
        if (connected) {
            hasConnectedForCurrentSubscription.value = true;
        }
    },
    { immediate: true },
);
/**
 * task-1516：SSE 横幅**全页只渲染这一处**（页面内的同名横幅已删除）。
 * 三态都由 `workspaceConnection` 的发布读数 + 模块级 limit 标记派生：
 * - limit：订阅上限（429）优先，文案说清恢复方式；
 * - reconnecting：本订阅周期曾经连上过，现在又在连接；
 * - disconnected：首次连接失败，或曾经连上后断开；
 * - 无订阅方（环境/设置等页）不显示，避免把「本页没订阅」读成故障。
 */
const sseNoticeState = computed<"limit" | "reconnecting" | "disconnected" | undefined>(() => {
    if (workspaceConnection.subscribed && workspaceSseLimitActive.value) return "limit";
    if (!workspaceConnection.subscribed) return undefined;
    if (workspaceConnection.connecting) {
        return hasConnectedForCurrentSubscription.value ? "reconnecting" : undefined;
    }
    if (!workspaceConnection.connected) {
        return workspaceConnection.error || hasConnectedForCurrentSubscription.value
            ? "disconnected"
            : undefined;
    }
    return undefined;
});
const participantsStore = useSessionParticipantsStore();
const userQuestionsStore = useUserQuestionsStore();
const securityNotices = useSecurityNotices();
const pendingPollIntervalMs = 10_000;
let pendingPollTimer: ReturnType<typeof setInterval> | null = null;

/**
 * task-601：轮询的生命周期**跟随工作区上下文**，而不是「壳挂载起、壳卸载停」。
 *
 * <p>修前：定时器只在 onMounted 起一次，进入 ws-less（独立会话）上下文后仍在跑；每次 tick 里虽然
 * 有 `!auth.currentWorkspaceId` 早退，但**进入那一瞬在途的请求**仍带着旧工作区头落地（实测：
 * `approvals/pending` 在清空 tab 上下文前 3ms 发出）⇒ ws-less 页上出现「上一个工作区的待审批」。</p>
 *
 * <p>现在：无上下文 ⇒ 停表 + 取消在途 + 清投影；有上下文 ⇒ 重新起表。取消在途这一步是必要的，
 * 只停表会让已经发出去的请求继续带着旧身份回来。</p>
 */
function stopPendingPolling() {
    if (pendingPollTimer) {
        clearInterval(pendingPollTimer);
        pendingPollTimer = null;
    }
    agentStore.abortPendingRefresh();
}

function startPendingPolling() {
    stopPendingPolling();
    refreshPendingApprovals();
    if (!auth.isAuthenticated || !auth.currentWorkspaceId) return;
    pendingPollTimer = setInterval(refreshPendingApprovals, pendingPollIntervalMs);
}

/**
 * PLAN-0753 T3: the navigation panel's resize handle id. reka derives the
 * `data-panel-resize-handle-id` attribute from it, and the bridge locates the
 * handle by the same value in its capture-phase keyboard router.
 */
const NAV_RESIZE_HANDLE_ID = "nav-resize-handle";
/** Panel #1 is the 56px rail plus the stored nav width. */
const NAV_PANEL_MIN_SIZE = RAIL_WIDTH + NAV_WIDTH_MIN;
const NAV_PANEL_MAX_SIZE = RAIL_WIDTH + NAV_WIDTH_MAX;

const { width: viewportWidth } = useWindowSize();

/** Render-only collapse state: the stored `navOpen` is never rewritten by a yield. */
const navPanelCollapsed = computed(() => !navOpen.value || navYielded.value);
/** px`defaultSize` for the panel; reka only reads it while initialising the layout. */
const navPanelDefaultSize = computed(() =>
    navPanelCollapsed.value ? RAIL_WIDTH : RAIL_WIDTH + effectiveNavWidth.value,
);
const navHandleVisible = computed(() => !isMobile.value && !navPanelCollapsed.value);
/**
 * 移动抽屉已移出 SplitterGroup（见模板）：它会 Teleport 到 body，不能再依赖
 * panel #1 的 flex 几何。宽度仍是同一个纯函数，作为 Sidebar 的显式宽度传入。
 */
const mobileDrawerWidthPx = computed(() => mobileDrawerWidth(navWidth.value, viewportWidth.value));

const sidebarRef = ref<{ bubbleRef: HTMLElement | null } | null>(null);
/** Drag width bubble: filled imperatively by the bridge (no reactive width channel). */
const navBubble = computed<HTMLElement | null>(() => sidebarRef.value?.bubbleRef ?? null);
const navPanelEl = ref<SplitterPanelExposed | null>(null);
const navSplitter = useNavSplitterPolicy({ navOpen, isMobile });

/**
 * PLAN-0753 T3 —— 导航面板（splitter panel #1）的桥接层。
 *
 * reka 拥有 flex 几何与指针拖拽，桥接把**我们自己的**不变量叠在上面（见
 * `useSplitterPanelBridge` 头注释）：存储宽度只经 release(`getSize()` 真值) /
 * 键盘 / 双击三条路写入；`@resize` 只喂宽度气泡；视口夹取只走 display resize
 * （ruling ③）；collapse/expand 由 `navOpen`/`navYielded` 驱动且永不 commit。
 * panel #1 的像素宽 = 固定 56px icon rail + 导航面板存储宽（R-D：收起后 rail 仍在）。
 */
const navBridge = useSplitterPanelBridge({
    clamp: clampNavWidth,
    currentWidth: () => navWidth.value,
    commit: (width) => navSplitter.commit(width, workspaceLayout.setNavWidth),
    defaultWidth: NAV_WIDTH_DEFAULT,
    onKeyResize: (key) => {
        if (key === "ArrowLeft") return navWidth.value - NAV_WIDTH_KEYBOARD_STEP;
        if (key === "ArrowRight") return navWidth.value + NAV_WIDTH_KEYBOARD_STEP;
        if (key === "Home") return NAV_WIDTH_MIN;
        if (key === "End") return NAV_WIDTH_MAX;
        return null;
    },
    toWidth: (px) => px - RAIL_WIDTH,
    toPx: (width) => width + RAIL_WIDTH,
    displayResize: clampNavWidthForViewport,
    viewportWidth,
    bubble: navBubble,
    handleId: NAV_RESIZE_HANDLE_ID,
    isCollapsed: () => navPanelCollapsed.value,
});
const { resizing: navResizing } = navBridge;

function setNavPanel(el: unknown): void {
    navPanelEl.value = (el as SplitterPanelExposed | null) ?? null;
}

watch(navPanelEl, (panel) => {
    navBridge.panelRef.value = panel;
});

/** rail 里的「展开」：半塌陷时 `open` 已是 true，watcher 不会动，需要显式回到 min。 */
function onSidebarExpand(): void {
    navOpen.value = true;
    navBridge.resizeToWidth(NAV_WIDTH_MIN);
}

// navOpen/navYielded → collapse()/expand(): the rendered width is not a projection
// of reactive state, so open/close has to go through reka's imperative API (reka
// remembers the pre-collapse size in `panelSizeBeforeCollapseRef`).
watch(
    navPanelCollapsed,
    (collapsed) => {
        if (isMobile.value) return;
        if (collapsed) {
            navBridge.collapse();
            return;
        }
        navBridge.expand();
        // expand() restores the pre-collapse element px; after a viewport change that
        // restored size may exceed the breakpoint clamp. Re-issue the display clamp in
        // the same tick: both layout writes render only once, so no double transition.
        navBridge.resizeToWidth(effectiveNavWidth.value);
    },
    { flush: "post" },
);

/**
 * S3a: the route tab bar is part of the workspace shell. It renders for the four
 * sibling workspace routes only (`/workbench/:ws`, `/session/:sid`, `/environment`,
 * `/scheduled-tasks`, `/settings`), never for the global `/settings/config` pages
 * or on mobile (the mobile flow keeps its sheets).
 */
const workspaceTabBarWorkspaceId = computed(() => {
    const fromRoute = route.params.workspaceId;
    if (typeof fromRoute === "string" && fromRoute) return fromRoute;
    return auth.currentWorkspaceId ?? "";
});
const workspaceTabBarSessionId = computed(() => {
    const fromRoute = route.params.sessionId;
    if (typeof fromRoute === "string" && fromRoute) return fromRoute;
    return sessionStore.currentSessionId;
});
const workspaceTabBarVisible = computed(
    () =>
        !isMobile.value &&
        route.path.startsWith("/workbench/") &&
        Boolean(workspaceTabBarWorkspaceId.value),
);

const currentRouteSessionId = computed(() => {
    const sessionId = route.params.sessionId;
    if (typeof sessionId === "string" && sessionId !== "default") return sessionId;
    if (route.path === "/workbench" || route.path.startsWith("/workbench/")) {
        return sessionStore.currentSessionId;
    }
    return null;
});

const pendingForOtherSessions = computed(() =>
    agentStore.pendingApprovalSummaries.filter(
        (summary) => summary.count > 0 && summary.sessionId !== currentRouteSessionId.value,
    ),
);

const pendingForOtherSessionCount = computed(() =>
    pendingForOtherSessions.value.reduce((total, summary) => total + summary.count, 0),
);

const totalPendingApprovalCount = computed(() =>
    agentStore.pendingApprovalSummaries.reduce((total, summary) => total + summary.count, 0),
);

const firstPendingOtherSession = computed(() => pendingForOtherSessions.value[0] ?? null);

function refreshPendingApprovals() {
    // task-601 残留口：路由切到 ws-less 页时，**清上下文发生在新视图的 setup 里**，比
    // `route.fullPath` 的 watch 更晚 ⇒ 这一拍 `auth.currentWorkspaceId` 仍是旧工作区，
    // 请求就会带着旧头出去。上下文类型以**路由**为准（它是权威且先于视图 setup 变化），
    // 所以独立会话路由上一律不轮询。
    if (route.name === "standalone-chat") {
        stopPendingPolling();
        agentStore.clearPendingApprovals();
        return;
    }
    if (!auth.isAuthenticated || !auth.currentWorkspaceId) {
        agentStore.clearPendingApprovals();
        return;
    }
    void agentStore.refreshPendingApprovals(false, auth.currentWorkspaceId ?? undefined);
}

/**
 * 文件树只存在于会话工作台。概览/任务/环境等页面没有可见树，提前加载只会把
 * `RUNTIME_UNAVAILABLE` 写进一个没人渲染的 error slot，并在 console 留下不可解释的 503。
 * 路由是上下文的权威来源：进入会话页才开树面，离开立刻关面并丢弃迟到结果。
 */
const fileTreeRouteActive = computed(() => route.name === "workbench-session");

function syncWorkspaceTreeContext() {
    if (fileTreeRouteActive.value) workspaceStore.openTreeContext();
    else workspaceStore.closeTreeContext();
}

syncWorkspaceTreeContext();

function goToFirstPendingSession() {
    const pending = firstPendingOtherSession.value;
    const currentWorkspaceId =
        (route.params.workspaceId as string | undefined) ?? auth.currentWorkspaceId;
    if (pending && currentWorkspaceId) {
        void router.push(workspaceSessionPath(currentWorkspaceId, pending.sessionId));
    }
}

function updateViewport() {
    const nextIsMobile = mobileMediaQuery?.matches ?? false;
    if (nextIsMobile === isMobile.value) return;

    isMobile.value = nextIsMobile;
    mobileNavOpen.value = false;
    navOpen.value = !nextIsMobile;
}

watch(
    () => route.fullPath,
    () => {
        if (isMobile.value) mobileNavOpen.value = false;
        syncWorkspaceTreeContext();
        refreshPendingApprovals();
    },
);

// PLAN-0582 V10: layout is user-scoped state. Dropping it here (instead of in
// the auth store) keeps the single writer in the layout layer while still
// covering logout and cross-tab logout broadcasts.
watch(
    () => auth.isAuthenticated,
    (isAuthenticated) => {
        if (!isAuthenticated) {
            void workspaceLayout.flush();
            legacyLayoutStorageKeys().forEach((key) => localStorage.removeItem(key));
        }
    },
);

/**
 * task-601：工作区上下文一变为空（进入 ws-less / 登出）就停表 + 取消在途；再拿到上下文时重起。
 *
 * <p>task-158：这里原本是**两个** watcher —— 一个只跟 `currentWorkspaceId` 管轮询表（内部
 * `startPendingPolling()` 会立刻首拉），另一个跟 `[user.id, currentWorkspaceId]` 做
 * `reset()` + 首拉。登录/hydration 那一拍两个依赖同时变化 ⇒ 两边都动作：前者先发出
 * `GET /approvals/pending`，后者立刻 `agentStore.reset()` 把它 abort 掉再发一条（真栈实测
 * t=1269 aborted、t=1274 200）。合并成单 watcher 后一次上下文变化只走一条路径：`reset()`
 * 仍在首拉之前 ⇒ 取消在途与「换身份不复用旧投影」两条语义不变；ws-less/登出分支同样照旧
 * 停表 + 清投影。</p>
 */
watch(
    () => [auth.user?.id, auth.currentWorkspaceId] as const,
    ([userId, workspaceId], previous) => {
        if (userId === previous?.[0] && workspaceId === previous?.[1]) return;
        agentStore.reset();
        if (!workspaceId) {
            stopPendingPolling();
            agentStore.clearPendingApprovals();
            return;
        }
        startPendingPolling();
    },
);

/**
 * PLAN-0660 T5.6 —— user-channel（`GET /api/v1/user-events`）的**唯一生产挂载点**。
 *
 * 为什么选 AppLayout，而不是 App/tab/面板：
 * - 频道是**用户级**的（`spec/session/user-channel.md` §4：只按 Bearer 认证、无 workspace 上下文），
 *   所以只要登录着就该有一条连接，而不是每个会话或每个面板各开一条；挂在某个 tab 里会让"切走
 *   tab 就收不到通知"变成设计缺陷。
 * - AppLayout 是登录后的壳（`/login`、`/register`、`/onboarding` 都不用它），生命周期天然与
 *   "已登录会话"对齐：`onMounted` 开、`onUnmounted`（登出跳转 / 壳销毁）关，成对且不在未登录
 *   状态下空转。再往上是 App，那里没有卸载点，反而要自己造一次性 flag。
 * - 与下方 pending-approval 轮询同一形状（挂载开、卸载停），不用再造一套生命周期抽象。
 *
 * hint 只做一件事：交给 `sessionParticipants` store 的合并器，由它决定"是不是当前会话"并
 * 至多触发一次名单重读（顺序/去重/重连全在已有实现里，这里不重复判定）。用户级通道和
 * workspace 通道一样走 `useSharedEventLeader`：同一用户多个标签页只有一个 leader 持有
 * `/user-events`，follower 只消费 leader 扇出的事件，避免每个标签各占一条订阅额度。
 */
const userChannel = useUserChannelSse({
    // 用户身份必须进 channel key：同一浏览器不同账号登录不能共享事件总线。
    channelKey: () => (auth.user?.id ? `user:${auth.user.id}` : null),
    getToken: () => auth.token,
    onNotified: (sessionId, participantId) => {
        participantsStore.onUserChannelHint(sessionId, participantId);
    },
    // PLAN-0660 T5.18/T5.19：`user_question` 帧只带 `{questionId,sessionId,state}`，**没有正文**
    // （§4 的 hint 语义），所以这里不做任何本地改写，只把用户级投影标脏 —— store 内部 300ms 合并、
    // 到点整体重拉，重复帧因此不会追加出重复条目。
    onQuestion: (questionId, sessionId, state) => {
        userQuestionsStore.onUserChannelHint(questionId, sessionId, state);
    },
    // D-2005：`security_notice_created` 只带 notificationId，表示 durable security notice 新建了
    // 一行。正文与已读状态仍以认证主体收件箱为唯一事实源，这里只标脏、由读模型合并重拉。
    onSecurityNotice: (notificationId) => {
        securityNotices.onUserChannelHint(notificationId);
    },
    // T5.18 的另一半：通道**不 replay**，断线期间的事件不补发，所以每次握手成功（含重连）都要重拉
    // 投影。首连也走这里，因此挂载时不必再单独拉一次（通道连不上时徽标本就不该谎报旧状态）。
    onConnected: () => {
        clearSseSubscriberLimit("USER_CHANNEL_FULL", "user-channel");
        void userQuestionsStore.reload();
        // 通道不 replay：重连后必须**重拉**收件箱；`ensureLoaded` 在已加载时会跳过，
        // 正好漏掉断线期间新建的通知。首连同走这条路径，所以挂载时不必再单独拉一次。
        void securityNotices.reload();
    },
    // BL-335：撞上 `429 USER_CHANNEL_FULL` 时通道自己停掉重连（上限是持续态），这里只负责
    // 把"该页数据已停止刷新"的指引交给壳级横幅。
    onSubscriberLimit: (code) => {
        reportSseSubscriberLimit(code, "user-channel");
    },
});

function retryUserChannel(): void {
    clearSseSubscriberLimit("USER_CHANNEL_FULL", "user-channel");
    userChannel.retry();
}

function retryWorkspaceChannel(): void {
    const activeWorkspaceId = currentSseWorkspaceId.value;
    const activeWorkspaceChannel = activeWorkspaceId
        ? workspaceSseChannel(activeWorkspaceId)
        : null;
    const workspaceLimitActive =
        workspaceConnection.subscribed &&
        activeWorkspaceChannel !== null &&
        workspaceSseLimitActive.value;

    if (
        workspaceConnection.subscribed &&
        (workspaceLimitActive ||
            (!workspaceConnection.connected && !workspaceConnection.connecting))
    ) {
        if (activeWorkspaceChannel) {
            clearSseSubscriberLimit(undefined, activeWorkspaceChannel);
        }
        workspaceConnection.requestRetry();
    }
}

onMounted(() => {
    if (mobileMediaQuery) {
        if (typeof mobileMediaQuery.addEventListener === "function") {
            mobileMediaQuery.addEventListener("change", updateViewport);
        } else {
            mobileMediaQuery.addListener(updateViewport);
        }
    }
    void auth.hydrateWorkspace();
    // PLAN-0660 T5.6：已登录才开流（未登录的壳不该对着空 token 起一轮退避重连）。
    if (auth.isAuthenticated) userChannel.start();
    // task-159（G2 残余，DSD-1516）：`isAuthenticated` 只看 token（`stores/auth.ts:61`），所以
    // 「token 已在、`/auth/me` 未回、user 还是 null」这一拍里，无条件首拉发出的那条
    // `GET /approvals/pending` 必然在 user 到位那一拍被上面合并 watcher 的 `agentStore.reset()`
    // abort 掉再重发（真栈实测 t=251 / t=255 两条，间隔 4ms）。身份未知时**只等不拉**：
    // watcher 会在 `/auth/me` 落地那一补上首拉与定时器，语义（表生命周期跟工作区上下文）不变。
    if (auth.user?.id) startPendingPolling();
});

onUnmounted(() => {
    // PLAN-0660 T5.6：成对卸载 —— leader 释放后 follower 可接管，dispose 会 abort 在途 fetch
    // 并清掉退避定时器，不留重连循环。
    userChannel.dispose();
    // PLAN-0660 T5.19：成对作废投影 —— 清合并窗 + 让在途响应失效 + 复位成「未加载」。
    // 只清 timer 不够：store 是进程级单例，快速换账号时旧请求回来会写进新账号的列表。
    userQuestionsStore.dispose();
    // 同一个用户级读模型：安全通知的合并窗与在途响应也必须随壳一起作废。
    securityNotices.dispose();
    // BL-335：壳卸载（登出/切账号）时清掉订阅上限状态，避免下一个人看到上一个会话的横幅。
    clearSseSubscriberLimit(undefined, "user-channel");
    if (pendingPollTimer) {
        clearInterval(pendingPollTimer);
        pendingPollTimer = null;
    }
    agentStore.abortPendingRefresh();
    if (mobileMediaQuery) {
        if (typeof mobileMediaQuery.removeEventListener === "function") {
            mobileMediaQuery.removeEventListener("change", updateViewport);
        } else {
            mobileMediaQuery.removeListener(updateViewport);
        }
    }
});
</script>

<template>
    <!-- PLAN-0762 T2.2：根容器不再拥有 100vh —— 高度由全局层（App.vue 的 h-screen + ModuleStage）传递，
         否则 56px 全局条 + 100vh 模块会横向溢出。 -->
    <div class="flex h-full min-h-0 overflow-hidden bg-background text-foreground">
        <!--
            PLAN-0753 T3 —— 壳的几何交给 reka SplitterGroup：panel #1 是导航
            （aside 从 fixed 变 static flex 子项，宽度由 reka 的 flex-grow 驱动），
            handle 是相邻 flex 项（`-ml-1` 抵消自身 4px ⇒ 主列起始位与旧的
            fixed+margin 逐像素一致），panel #2 包 main。
            同一个 group 常驻是为了让 `<main>`（含唯一 router-view）跨断点不换实例
            （BL-344）；移动端不渲染导航 panel，抽屉改为 Teleport 到 body 的
            `position: fixed` 浮层 ⇒ 不参与 split、也不产生挤压。
        -->
        <SplitterGroup
            direction="horizontal"
            class="flex h-full min-h-0 w-full"
            @keydown.capture="navBridge.onKeydownCapture"
        >
            <SplitterPanel
                key="nav-panel"
                v-if="!isMobile"
                :ref="setNavPanel"
                as-child
                size-unit="px"
                :collapsible="navPanelCollapsed"
                :default-size="navPanelDefaultSize"
                :min-size="NAV_PANEL_MIN_SIZE"
                :max-size="NAV_PANEL_MAX_SIZE"
                :collapsed-size="RAIL_WIDTH"
                @resize="navBridge.onResize"
            >
                <Sidebar
                    ref="sidebarRef"
                    v-model:open="navOpen"
                    :width="navWidth"
                    :is-mobile="false"
                    :force-collapsed="navYielded"
                    :resizing="navResizing"
                    @expand="onSidebarExpand"
                />
            </SplitterPanel>
            <!--
                testid/aria 走 fallthrough attrs（reka 的 handle 自己不渲染它们；
                不 fork SplitterResizeHandle）。aria-valuenow/min/max 是**首帧初值**（像素）：
                group 测量到几何后，reka 的 useWindowSplitterPanelGroupBehavior 会用 0–100
                百分比 remove/set 这三个属性（同标度自洽，dev-3 裁定 ③）。

                PLAN-0762 M4 (T4.1)：⋮ 抓手的视觉在 SashGrip 里，`z-10` 只为让 24px 圆浮在
                两侧 panel 之上；热区仍是 `w-1`（4px），reka 自己的 `hitAreaMargins` 是另一层，
                改宽度会同时改"拖不动"的边界，禁止。
            -->
            <SplitterResizeHandle
                v-if="navHandleVisible"
                id="nav-resize-handle"
                data-testid="sidebar-resizer"
                aria-orientation="vertical"
                :aria-label="t('sidebar.resize')"
                :aria-valuenow="navWidth"
                :aria-valuemin="NAV_WIDTH_MIN"
                :aria-valuemax="NAV_WIDTH_MAX"
                class="group/sash relative z-10 -ml-1 w-1 cursor-col-resize transition-colors hover:bg-primary/20 focus-visible:bg-primary/30 focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:outline-none"
                @dragging="navBridge.onDragging"
                @dblclick="navBridge.onDblclick"
            >
                <SashGrip testid="sidebar-resizer-grip" />
            </SplitterResizeHandle>
            <SplitterPanel key="main-panel" class="flex min-h-0 min-w-0 transition-none">
                <main
                    id="main-content"
                    tabindex="-1"
                    class="min-h-0 min-w-0 flex-1 bg-card"
                    :class="
                        workspaceTabBarVisible
                            ? 'flex flex-col overflow-hidden'
                            : 'flex flex-col overflow-x-hidden overflow-y-auto'
                    "
                >
                    <!-- BL-335 / task-1516：SSE 链路的唯一横幅（limit / disconnected / reconnecting）。 -->
                    <SseSubscriberLimitNotice
                        v-if="userChannelLimitActive"
                        channel="user"
                        state="limit"
                        code="USER_CHANNEL_FULL"
                        :on-retry="retryUserChannel"
                    />
                    <SseSubscriberLimitNotice
                        v-if="sseNoticeState"
                        channel="workspace"
                        :state="sseNoticeState"
                        :on-retry="retryWorkspaceChannel"
                    />

                    <div
                        v-if="firstPendingOtherSession"
                        data-testid="global-pending-approval-banner"
                        class="sticky top-0 z-20 flex shrink-0 items-center justify-between gap-3 border-b border-amber-500/40 bg-amber-500/10 px-4 py-3 text-sm backdrop-blur-sm"
                        role="status"
                    >
                        <div class="min-w-0">
                            <p class="font-medium">{{ t("sidebar.pendingApprovalBanner") }}</p>
                            <p class="text-xs text-muted-foreground">
                                <span class="tabular-nums">{{ pendingForOtherSessionCount }}</span>
                                {{ t("sidebar.pendingApprovalCount") }}
                            </p>
                        </div>
                        <button
                            type="button"
                            data-testid="global-pending-approval-go-to"
                            class="shrink-0 rounded-md border border-amber-500/40 px-3 py-1.5 text-sm font-medium transition hover:bg-amber-500/10 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                            @click="goToFirstPendingSession"
                        >
                            {{ t("sidebar.pendingApprovalGoTo") }}
                        </button>
                    </div>
                    <div data-testid="pending-approval-live" aria-live="polite" class="sr-only">
                        {{ t("sidebar.pendingApprovalLive") }}: {{ totalPendingApprovalCount }}
                    </div>
                    <!-- S3a: the middle route tab bar belongs to the workspace shell, so it
               survives navigation between the four sibling workspace routes. -->
                    <WorkspaceTabBar
                        v-if="workspaceTabBarVisible"
                        :workspace-id="workspaceTabBarWorkspaceId"
                        :session-id="workspaceTabBarSessionId"
                    />
                    <!--
                BL-344 残留（根治）：这里**只能有一个 `<router-view>`**。
                历史上是 `v-if` 分支里一个 + `v-else` 一个 —— 两个不同的 outlet 实例，
                当视口跨断点切换（`workspaceTabBarVisible` 随 `isMobile` 翻转）时，被路由的页面
                会**整体卸载重挂**（`e2e` 观测：被观察容器内 `mutations=0`、输入被清空，
                因为旧节点是连根移除的）。用户可见后果：正在填的表单草稿丢失。
                现在统一为一个 outlet，只切换外层容器是否参与布局：
                - 有页签栏（桌面 /workspace）：flex 列，页面拿到页签栏以下的剩余高度；
                - 无页签栏（移动）：`contents`（display:contents）让子节点等价于 `main` 的直接子节点，
                  布局与旧的 `v-else` 分支逐像素一致，但**不换实例**。
            -->
                    <!-- 单一 router-view：断点切换不得换实例（否则路由页面整体重挂、草稿丢失；见 BL-344）。 -->
                    <!--
                        task-1890：两种断点下这里都是**真实 flex 盒子**。移动端曾用
                        `display:contents` 让子节点直插 `main`，于是 `flex-1`/`min-h-0` 在移动端
                        全部失效、会话页 `h-full` 解析不到确定高度 ⇒ ChatPanel 变成内容高，
                        composer 被消息列表顶到视口外（真实栈 390×844：composer
                        y=784.67 / bottom=976.99，scroller clientHeight==scrollHeight 不滚动）。
                        `main` 也补齐 `flex flex-col`（移动端保留 `overflow-y-auto`，
                        非会话页照常滚动）。单一 `<router-view>` 不变，断点切换仍不换实例。
                    -->
                    <div
                        class="flex min-h-0 min-w-0 flex-1 flex-col overflow-y-auto"
                        data-testid="workspace-route-viewport"
                    >
                        <router-view />
                    </div>
                </main>
            </SplitterPanel>
        </SplitterGroup>
        <!--
            移动导航抽屉必须是 body 层浮层：它是 fixed 定位，留在 SplitterGroup 内时
            会被主面板的 flex 绘制层压住（实测入口可见但 click 被 workspace-recent-sessions
            拦截）。桌面仍由上面的 SplitterPanel 承载，移动端不渲染该 panel。
        -->
        <Teleport to="body">
            <div
                v-if="isMobile"
                data-testid="mobile-sidebar-layer"
                class="fixed inset-0 z-50"
                :class="mobileNavOpen ? '' : 'pointer-events-none'"
            >
                <div
                    v-show="mobileNavOpen"
                    data-testid="mobile-sidebar-backdrop"
                    class="absolute inset-0 bg-black/50"
                    @click="mobileNavOpen = false"
                />
                <Sidebar
                    v-show="mobileNavOpen"
                    ref="sidebarRef"
                    v-model:open="mobileNavOpen"
                    :width="navWidth"
                    :mobile-width="mobileDrawerWidthPx"
                    :is-mobile="true"
                    :force-collapsed="false"
                    :resizing="false"
                    @expand="onSidebarExpand"
                />
            </div>
        </Teleport>
        <button
            v-if="!mobileNavOpen && isMobile"
            type="button"
            data-testid="mobile-sidebar-toggle"
            :aria-label="t('common.openNavigation')"
            :title="t('nav.open')"
            class="fixed right-3 top-3 z-40 inline-flex size-9 items-center justify-center rounded-md border bg-background/90 text-foreground shadow-sm backdrop-blur-sm transition-colors hover:bg-accent"
            @click="mobileNavOpen = true"
        >
            <PanelLeftOpen class="size-4" />
        </button>
    </div>
</template>
