import { computed, onBeforeUnmount, onMounted, watch, type Ref } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { shouldRedirectAgentDeepLink } from "../workspaceDockTabs";

interface WorkbenchDeepLinkOptions {
    workspaceId: () => string;
    sessionId: () => string | null;
    isMobile: () => boolean;
    openSessionConfigTab: (sessionId: string | null) => void;
    exitDockFocus: () => void;
    dockFocus: Ref<boolean>;
}

/**
 * BL-317 / D-198 —— 移动端成员入口的未读徽标（**只用服务端值**）。
 *
 * 数值来源：`GET …/participants` 响应里的 `readCursor.mentionCount`（store 解析后的 `participants`），
 * 这里只对"本人 HUMAN 行"求和。**前端不累加、不本地持久化、不做增量推断**。
 *
 * 为什么在 workbench 里预热一次：store 平时由面板挂载时拉取，而移动端入口在**打开面板之前**
 * 就要显示徽标；所以只在移动端（`isMobile`）随会话变化预热，桌面不预热（桌面入口在 dock 上，零变化）。
 */
export function useWorkbenchDeepLinks(options: WorkbenchDeepLinkOptions) {
    const participantsStore = useSessionParticipantsStore();
    watch(
        [() => options.isMobile(), () => options.sessionId()],
        ([mobile, sessionId]) => {
            if (!mobile || !sessionId) return;
            void participantsStore.load(sessionId);
        },
        { immediate: true },
    );

    const membersUnread = computed(() =>
        (participantsStore.participants ?? [])
            .filter(
                (participant) =>
                    participant.selfOwned === true && participant.principalKind === "HUMAN",
            )
            .reduce(
                (sum, participant) => sum + Math.max(0, participant.readCursor?.mentionCount ?? 0),
                0,
            ),
    );

    /**
     * task-1409（用户 2026-11-28 裁 (a)）：深链 `/workbench/{id}?agent=<principalId>` 的落地端。
     *
     * <p>旧形态把它接到 dock 的 `agents` 页签，而那个页签是迁页残留 —— 成员页早已承载同一个
     * `WorkspaceAgentsPanel`。现在深链**改指成员页**：`/workbench/{id}/members?agent=<pid>`，
     * 由成员页把该主体展开在合并后的成员列表里（`WorkspaceAgentsPanel#expandPrincipalId`）。
     * 不再碰布局，也就不会把用户的页签集合写坏。</p>
     */
    const route = useRoute();
    const router = useRouter();
    /**
     * task-936（R67）：会话页的右栏开关已上移到 `WorkspaceView` 的会话头（顶栏右侧）。
     * 这里按**路由 name** 让位（不匹配 sessionId 段），保证同一屏只有一颗开关。
     * 其它工作区页（无会话头）仍由本行的开合图标承担。
     */
    const onSessionRoute = computed(() => route.name === "workbench-session");
    const deepLinkAgentId = computed<string | null>(() => {
        const value = route.query.agent;
        return typeof value === "string" && value.length > 0 ? value : null;
    });

    watch(
        deepLinkAgentId,
        (principalId) => {
            if (!shouldRedirectAgentDeepLink(principalId) || !options.workspaceId()) return;
            // 已在成员页时由成员页自己消费 query，避免自我重定向。
            if (route.name === "workspace-members") return;
            void router.replace({
                name: "workspace-members",
                params: { workspaceId: options.workspaceId() },
                query: { agent: principalId },
            });
        },
        { immediate: true },
    );

    /**
     * task-1492：会话行 ⋯「会话设置」的跨组件入口。
     *
     * <p>侧栏不持有 dock 的写入权，只把一个事实带到 query：`sessionConfig=<sid>`。
     * 本组件消费后调用 `openSessionConfigTab(sid)` —— 与聊天列摘要行、右键「+」同一条路
     * （`openDockTab` 的 `tabs.includes` 即「已有则聚焦」的唯一判定），消费后抹掉 query。</p>
     *
     * <p>为什么用会话 id 而不是布尔标志：路由切换与本组件 props 的更新顺序不由我们控制，
     * 直接拿 query 里的 sid 才能保证聚焦的是用户点的那条会话。</p>
     */
    const requestedSessionConfigId = computed<string | null>(() => {
        const value = route.query.sessionConfig;
        return typeof value === "string" && value.length > 0 ? value : null;
    });

    function consumeSessionConfigQuery(): void {
        const sessionId = requestedSessionConfigId.value;
        if (sessionId === null) return;
        options.openSessionConfigTab(sessionId);
        void router.replace({ query: { ...route.query, sessionConfig: undefined } });
    }

    onMounted(consumeSessionConfigQuery);
    watch(requestedSessionConfigId, (value, previous) => {
        if (value === null || value === previous) return;
        consumeSessionConfigQuery();
    });

    /**
     * Escape typed into a field belongs to that field (rename, search, composer), not to
     * the dock; an open dialog likewise owns Escape for its own dismissal.
     */
    function isTextEntryTarget(target: EventTarget | null): boolean {
        if (!(target instanceof HTMLElement)) return false;
        if (target.isContentEditable) return true;
        const tag = target.tagName;
        return tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT";
    }

    /**
     * Escape 只剩一件事：退出 focus（D26-04）。**「关闭浮窗」那条规则随浮窗退场**（task-94 S1）——
     * pinned 右栏是用户的持久选择，Escape 不该关它；旧代码那条分支在 pinned 下本来就是 no-op，
     * 留着它只会让人以为「还有浮窗形态」。
     */
    function handleWindowKeydown(event: KeyboardEvent): void {
        if (event.key !== "Escape" || event.defaultPrevented) return;
        // An open dialog closes itself on Escape; do not also collapse the dock behind it.
        if (document.querySelector('[data-testid="modal-backdrop"]')) return;
        // Escape in a text field cancels that field's interaction, not the dock.
        if (isTextEntryTarget(event.target)) return;
        // PLAN-0626 D26-04: focus fills the row, so it needs a keyboard exit.
        if (options.dockFocus.value) options.exitDockFocus();
    }

    if (typeof window !== "undefined") {
        window.addEventListener("keydown", handleWindowKeydown);
        onBeforeUnmount(() => window.removeEventListener("keydown", handleWindowKeydown));
    }

    return {
        participantsStore,
        membersUnread,
        route,
        router,
        onSessionRoute,
        deepLinkAgentId,
        requestedSessionConfigId,
        handleWindowKeydown,
    };
}
