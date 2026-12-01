<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { AppWindow, X } from "@lucide/vue";
// BL-476 L1 pilot: the hand-rolled `role="tablist"` markup is replaced by the
// vendored reka `Tabs` primitives (see src/components/ui/VENDOR.md); reka owns
// role/aria-selected/roving-focus, the bar keeps owning navigation.
import { Tabs, TabsList, TabsTrigger } from "../../../components/ui/tabs";
import {
    registerWorkspaceTabBar,
    workspaceTabBarState,
    type WorkspacePageTab,
} from "./workspaceTabBarContext";
import { useSessionStore } from "../../../stores/session";
import { workspaceSessionPath, workspaceSessionsPath } from "../../../lib/routes";
import { isWorkbenchRoute } from "../../../router/workbenchRoute";
import {
    parseWorkTab,
    workspaceTabCloseClass,
    workspaceTabItemClass,
    workspaceTabTriggerClass,
    workTabIdForSession,
    type WorkTabId,
} from "../lib/workTabs";

/**
 * D-1991：这一行只投影**当前路由的会话页签**。
 *
 * 主区的页签集合归 `useWorkbenchTabModel` 的 session scope 所有；本组件不再读写
 * `xihe-layout-ws:<id>.openTabs`，也不把别的会话的 route tab 塞进当前行。拖动/关闭/刷新
 * 恢复都走工作台模型的同一份 session-main 存储。
 *
 * 行1 仍是导航入口：点击只 `router.push`，路由继续是唯一导航事实。无会话路由时整行不渲染。
 */
const props = defineProps<{
    workspaceId: string;
    sessionId: string | null;
}>();

const route = useRoute(),
    router = useRouter(),
    sessionStore = useSessionStore();
const { t } = useI18n();

interface RouteTab {
    id: WorkTabId;
    label: string;
    path: string;
    testid: string;
    closable: boolean;
}

function currentSessionId(): string | null {
    if (route?.name !== "workbench-session") return null;
    const sid = route.params.sessionId;
    return typeof sid === "string" && sid ? sid : null;
}

const activeId = computed<WorkTabId | null>(() => {
    const sessionId = currentSessionId();
    return sessionId ? workTabIdForSession(sessionId, "chat") : null;
});

function sessionTabLabel(sessionId: string): string {
    const session = sessionStore.sessions.find((item) => item.id === sessionId);
    return session?.title || t("workspace.tabChatFallback");
}

const tabs = computed<RouteTab[]>(() => {
    const id = activeId.value;
    const sessionId = id ? (parseWorkTab(id)?.sessionId ?? null) : null;
    if (!id || !sessionId || !props.workspaceId) return [];
    return [
        {
            id,
            label: sessionTabLabel(sessionId),
            path: workspaceSessionPath(props.workspaceId, sessionId),
            testid: `workspace-tab-session-${sessionId}`,
            closable: true,
        },
    ];
});

// task-110：这条行只属于工作台页；判据复用路由表纯函数，不在组件里另抄路由名清单。
const onWorkbenchRoute = computed(() => isWorkbenchRoute(route));

/**
 * reka `TabsTrigger` selects on `mousedown` (not `click`), so a real mouse
 * gesture reaches `selectTab` twice: once through the v-model setter and once
 * through the click handler that keeps programmatic `.click()` (jsdom specs,
 * Playwright `click()`) working. Collapse the pair into a single
 * `router.push`; the guard resets when the route actually changes.
 */
const requestedPath = ref<string | null>(null);

watch(
    () => route.fullPath,
    () => {
        requestedPath.value = null;
    },
);

/**
 * task-174（S2b）：容器内页签行 inject 这份上下文来渲染。行为仍在这里：选中/关闭由
 * 当前路由快照执行，容器只负责画。`claims > 0` 时顶部全局行不渲染。
 */
const tabRowClaims = workspaceTabBarState().claims;

onBeforeUnmount(
    registerWorkspaceTabBar({
        tabs: computed(() => tabs.value as unknown as WorkspacePageTab[]),
        activeId: computed(() => activeId.value),
        select: (tabId: string) => {
            const tab = tabs.value.find((item) => item.id === tabId);
            if (tab) selectTab(tab);
        },
        close: (tabId: string) => {
            const tab = tabs.value.find((item) => item.id === tabId);
            if (tab) closeTab(tab);
        },
    }),
);

function selectTab(tab: RouteTab): void {
    if (tab.id === activeId.value && route.fullPath === tab.path) return;
    if (requestedPath.value === tab.path) return;
    requestedPath.value = tab.path;
    void router.push(tab.path);
}

/** `Tabs` v-model bridge: the setter only navigates; the route stays authoritative. */
const activeTab = computed<WorkTabId | undefined>({
    get: () => activeId.value ?? undefined,
    set: (id) => {
        const tab = tabs.value.find((item) => item.id === id);
        if (tab) selectTab(tab);
    },
});

function closeTab(tab: RouteTab): void {
    if (!tab.closable) return;
    void router.push(workspaceSessionsPath(props.workspaceId));
}
</script>

<template>
    <!--
        task-365 D：没有当前会话页签时整条栏隐藏。D-1991：即使有会话，也只显示当前路由
        自己的一个 route tab；其他会话的页签不进入这条行，更不能被拖进当前容器。
    -->
    <nav
        v-if="onWorkbenchRoute && tabs.length > 0 && tabRowClaims === 0"
        data-testid="workspace-tab-bar"
        data-scope="workbench"
        :data-scope-id="sessionId ?? undefined"
        :aria-label="t('workspace.tabBarAriaLabel')"
        class="flex h-8 shrink-0 items-center gap-1 overflow-x-auto border-b bg-card px-2"
    >
        <Tabs v-model="activeTab" class="min-w-0 flex-1">
            <TabsList variant="line" class="p-0">
                <div v-for="tab in tabs" :key="tab.id" :class="workspaceTabItemClass('shrink-0')">
                    <TabsTrigger
                        :value="tab.id"
                        :data-testid="tab.testid"
                        :data-tab-id="tab.id"
                        :title="tab.label"
                        :class="workspaceTabTriggerClass('workbench', 'flex-none')"
                        @click="selectTab(tab)"
                    >
                        <!-- task-52 / batch-02: the window icon distinguishes a tab from a sidebar session row. -->
                        <AppWindow
                            data-testid="workspace-tab-identity"
                            class="size-3.5 shrink-0 opacity-60"
                            aria-hidden="true"
                        />
                        <span class="truncate">{{ tab.label }}</span>
                    </TabsTrigger>
                    <button
                        v-if="tab.closable"
                        type="button"
                        :data-testid="`workspace-tab-close-${tab.id}`"
                        :aria-label="t('workspace.tabClose')"
                        :title="t('workspace.tabClose')"
                        :class="workspaceTabCloseClass()"
                        @click.stop="closeTab(tab)"
                    >
                        <X class="size-3" aria-hidden="true" />
                    </button>
                </div>
            </TabsList>
        </Tabs>
    </nav>
</template>
