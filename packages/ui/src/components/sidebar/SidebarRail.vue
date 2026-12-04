<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import {
    CircleAlert,
    LoaderCircle,
    MessageSquarePlus,
    MoreHorizontal,
    PanelLeftOpen,
    Plus,
    RefreshCw,
    Search,
} from "@lucide/vue";
import { Popover, PopoverContent, PopoverTrigger } from "../ui/popover";
import { api, type ApiWorkspace } from "../../composables/api";
import { useAgentStore } from "../../stores/agent";
import { useAuthStore } from "../../stores/auth";
import { useSessionStore } from "../../stores/session";
import type { Session } from "../../types";
import { causeErrorToastText } from "../../lib/errorMessages";
import { WORKSPACE_PICKER_PATH, workspacePath, workspaceSessionPath } from "../../lib/routes";
import { writeTabWorkspace } from "../../lib/workspaceContext";
import { workspaceDisplayName } from "../../lib/workspaceName";
import { useChatStore } from "../../features/workspace/chat/stores/chat";
import { sessionDisplayTitle } from "../../features/workspace/lib/sessionTitle";
import {
    compactBadgeCount,
    pendingCountForWorkspace,
    railInitials,
    recentRailSessions,
    WORKBENCH_RAIL_SESSION_LIMIT,
} from "./workbenchRailModel";

/**
 * task-1897 / A2: the collapsed workbench rail is a navigation surface, not a fake
 * expanded panel. The current workspace is open by default; at most one other
 * workspace can be open. Clicking a workspace square only toggles that group.
 */
const props = withDefaults(defineProps<{ canExpand?: boolean; globalRailCollapsed?: boolean }>(), {
    canExpand: true,
    globalRailCollapsed: false,
});
const emit = defineEmits<{ expand: [] }>();

const { t, te } = useI18n();
const router = useRouter();
const auth = useAuthStore();
const sessionStore = useSessionStore();
const agentStore = useAgentStore();
const chatStore = useChatStore();

const rootRef = ref<HTMLElement | null>(null);
const railSearchOpen = ref(false);
const railSearchTriggerRef = ref<HTMLButtonElement | null>(null);
const railSearchInputRef = ref<HTMLInputElement | null>(null);
const workspaces = ref<ApiWorkspace[]>([]);
const listLoading = ref(true);
const listError = ref<string | null>(null);
const currentExpanded = ref(true);
const expandedOtherId = ref<string | null>(null);
const loadingGroups = ref<Record<string, boolean>>({});
const failedGroups = ref<Record<string, string>>({});

const currentWorkspaceId = computed(() => auth.currentWorkspaceId);
const orderedWorkspaces = computed(() => {
    const current = workspaces.value.find((item) => item.id === currentWorkspaceId.value);
    if (!current) return workspaces.value;
    return [current, ...workspaces.value.filter((item) => item.id !== current.id)];
});

const expandLabel = computed(() => {
    if (!props.globalRailCollapsed) return t("sidebar.expand");
    if (!te("common.globalNav")) return t("sidebar.expand");
    return `${t("sidebar.expand")} · ${t("common.globalNav")}`;
});

const isCurrentGroup = (workspaceId: string): boolean => workspaceId === currentWorkspaceId.value;
const groupDomId = (workspaceId: string): string => `sidebar-rail-group-${workspaceId}`;

function isExpanded(workspaceId: string): boolean {
    return isCurrentGroup(workspaceId)
        ? currentExpanded.value
        : expandedOtherId.value === workspaceId;
}

function workspaceLabel(workspace: ApiWorkspace): string {
    return workspaceDisplayName(workspace.id, workspace.name);
}

function sessionTitle(session: Session): string {
    return sessionDisplayTitle(session.title, t("workspace.sessionDefaultTitle"));
}

function groupSessions(workspaceId: string): Session[] {
    if (isCurrentGroup(workspaceId)) {
        return sessionStore.sessions.filter(
            (session) => !session.workspaceId || session.workspaceId === workspaceId,
        );
    }
    return sessionStore.sessionsByWorkspace[workspaceId] ?? [];
}

function groupSessionCount(workspaceId: string): number | null {
    if (isCurrentGroup(workspaceId)) return groupSessions(workspaceId).length;
    return workspaceId in sessionStore.sessionsByWorkspace
        ? (sessionStore.sessionsByWorkspace[workspaceId]?.length ?? 0)
        : null;
}

function railProjection(workspaceId: string) {
    return recentRailSessions(
        groupSessions(workspaceId),
        WORKBENCH_RAIL_SESSION_LIMIT,
        isCurrentGroup(workspaceId) ? sessionStore.currentSessionId : null,
    );
}

function pendingForWorkspace(workspaceId: string): number {
    return pendingCountForWorkspace(agentStore.pendingApprovalSummaries, workspaceId);
}

function pendingForSession(sessionId: string): number {
    return agentStore.pendingApprovalCount(sessionId);
}

function sessionRunTone(sessionId: string): "running" | "failed" | null {
    const status = chatStore.getSessionRunState(sessionId).status;
    if (status === "thinking" || status === "executing") return "running";
    if (status === "error") return "failed";
    return null;
}

function sessionAriaLabel(session: Session): string {
    const title = sessionTitle(session);
    const pending = pendingForSession(session.id);
    if (pending > 0) return t("sidebar.railSessionPending", { title, count: pending });
    const tone = sessionRunTone(session.id);
    if (tone === "running") return t("sidebar.railRunning", { title });
    if (tone === "failed") return t("sidebar.railFailed", { title });
    return t("sidebar.railSession", { title });
}

function groupAriaLabel(workspace: ApiWorkspace): string {
    const name = workspaceLabel(workspace);
    const count = groupSessionCount(workspace.id);
    const expanded = isExpanded(workspace.id);
    const action =
        count == null
            ? expanded
                ? t("sidebar.railWorkspaceCollapseUnknown", { name })
                : t("sidebar.railWorkspaceExpandUnknown", { name })
            : expanded
              ? t("sidebar.railWorkspaceCollapse", { name, count })
              : t("sidebar.railWorkspaceExpand", { name, count });
    return isCurrentGroup(workspace.id)
        ? `${t("sidebar.railWorkspaceCurrent", { name })} · ${action}`
        : action;
}

function groupAriaDescription(workspace: ApiWorkspace): string {
    const count = groupSessionCount(workspace.id) ?? 0;
    return t("sidebar.railGroup", { name: workspaceLabel(workspace), count });
}

function workspaceButton(workspaceId: string): HTMLButtonElement | null {
    return (
        Array.from(
            rootRef.value?.querySelectorAll<HTMLButtonElement>("[data-rail-workspace-id]") ?? [],
        ).find((button) => button.dataset.railWorkspaceId === workspaceId) ?? null
    );
}

function focusWorkspace(workspaceId: string): void {
    workspaceButton(workspaceId)?.focus();
}

function railFocusables(): HTMLElement[] {
    return Array.from(
        rootRef.value?.querySelectorAll<HTMLElement>('[data-rail-focusable="true"]') ?? [],
    ).filter((element) => !element.hasAttribute("disabled"));
}

function moveRailFocus(event: KeyboardEvent, delta: number | "home" | "end"): void {
    const focusables = railFocusables();
    if (focusables.length === 0) return;
    const current = (event.target as HTMLElement | null)?.closest<HTMLElement>(
        '[data-rail-focusable="true"]',
    );
    const index = current ? focusables.indexOf(current) : -1;
    const nextIndex =
        delta === "home"
            ? 0
            : delta === "end"
              ? focusables.length - 1
              : (Math.max(0, index) + delta + focusables.length) % focusables.length;
    focusables[nextIndex]?.focus();
    event.preventDefault();
}

async function loadWorkspaces(): Promise<void> {
    listLoading.value = true;
    listError.value = null;
    try {
        workspaces.value = await api.listWorkspaces();
    } catch (cause) {
        listError.value = causeErrorToastText(t, cause, t("sidebar.groupsFailed"));
    } finally {
        listLoading.value = false;
    }
    const current = currentWorkspaceId.value;
    if (current) {
        currentExpanded.value = true;
        void ensureGroup(current);
    }
}

async function ensureGroup(workspaceId: string, force = false): Promise<void> {
    if (loadingGroups.value[workspaceId]) return;
    if (!force && !failedGroups.value[workspaceId]) {
        if (isCurrentGroup(workspaceId)) {
            if (sessionStore.sessions.length > 0) return;
        } else if (workspaceId in sessionStore.sessionsByWorkspace) {
            return;
        }
    }
    loadingGroups.value = { ...loadingGroups.value, [workspaceId]: true };
    const nextFailed = { ...failedGroups.value };
    delete nextFailed[workspaceId];
    failedGroups.value = nextFailed;
    try {
        if (isCurrentGroup(workspaceId)) await sessionStore.loadSessions();
        else await sessionStore.loadWorkspaceSessions(workspaceId, force);
    } catch (cause) {
        failedGroups.value = {
            ...failedGroups.value,
            [workspaceId]: causeErrorToastText(t, cause, t("sidebar.groupSessionsFailed")),
        };
    } finally {
        const nextLoading = { ...loadingGroups.value };
        delete nextLoading[workspaceId];
        loadingGroups.value = nextLoading;
    }
}

async function toggleGroup(workspaceId: string): Promise<void> {
    if (isCurrentGroup(workspaceId)) {
        currentExpanded.value = !currentExpanded.value;
        if (currentExpanded.value) await ensureGroup(workspaceId);
        return;
    }
    if (expandedOtherId.value === workspaceId) {
        expandedOtherId.value = null;
        return;
    }
    expandedOtherId.value = workspaceId;
    await ensureGroup(workspaceId);
}

async function expandAndFocusFirst(workspaceId: string): Promise<void> {
    if (!isExpanded(workspaceId)) await toggleGroup(workspaceId);
    await nextTick();
    const group = Array.from(
        rootRef.value?.querySelectorAll<HTMLElement>("[data-rail-group-id]") ?? [],
    ).find((element) => element.dataset.railGroupId === workspaceId);
    const target = group?.querySelector<HTMLElement>(
        "[data-rail-session], [data-rail-group-new], [data-rail-group-retry]",
    );
    (target ?? workspaceButton(workspaceId))?.focus();
}

function onWorkspaceKeydown(event: KeyboardEvent, workspaceId: string): void {
    if (event.key === "ArrowRight") {
        void expandAndFocusFirst(workspaceId);
        event.preventDefault();
        return;
    }
    if (event.key === "ArrowLeft") {
        if (isExpanded(workspaceId)) {
            void toggleGroup(workspaceId);
            focusWorkspace(workspaceId);
        }
        event.preventDefault();
        return;
    }
    if (event.key === "ArrowDown") return moveRailFocus(event, 1);
    if (event.key === "ArrowUp") return moveRailFocus(event, -1);
    if (event.key === "Home") return moveRailFocus(event, "home");
    if (event.key === "End") return moveRailFocus(event, "end");
}

function onGroupItemKeydown(event: KeyboardEvent, workspaceId: string): void {
    if (event.key === "ArrowLeft" || event.key === "Escape") {
        focusWorkspace(workspaceId);
        event.preventDefault();
        return;
    }
    if (event.key === "ArrowDown") return moveRailFocus(event, 1);
    if (event.key === "ArrowUp") return moveRailFocus(event, -1);
    if (event.key === "Home") return moveRailFocus(event, "home");
    if (event.key === "End") return moveRailFocus(event, "end");
}

function selectWorkspaceContext(workspace: ApiWorkspace): void {
    writeTabWorkspace({
        id: workspace.id,
        name: workspace.name,
        workspaceRole: workspace.workspaceRole ?? null,
    });
}

function openSession(workspace: ApiWorkspace, session: Session): void {
    sessionStore.selectSession(session.id);
    if (!isCurrentGroup(workspace.id)) selectWorkspaceContext(workspace);
    void router.push(workspaceSessionPath(workspace.id, session.id));
}

function newSessionInWorkspace(workspace: ApiWorkspace): void {
    if (!isCurrentGroup(workspace.id)) selectWorkspaceContext(workspace);
    void router.push({ path: workspacePath(workspace.id), query: { newChat: "1" } });
}

function newSessionInCurrentWorkspace(): void {
    const workspace = workspaces.value.find((item) => item.id === currentWorkspaceId.value);
    if (workspace) {
        newSessionInWorkspace(workspace);
        return;
    }
    void router.push(WORKSPACE_PICKER_PATH);
}

function openAllSessions(workspace: ApiWorkspace): void {
    if (!isCurrentGroup(workspace.id)) {
        selectWorkspaceContext(workspace);
        void router.push(workspacePath(workspace.id));
    }
    emit("expand");
}

async function onRailSearchOpenChange(open: boolean): Promise<void> {
    railSearchOpen.value = open;
    if (!open) return;
    await nextTick();
    railSearchInputRef.value?.focus();
}

function closeRailSearch(): void {
    railSearchOpen.value = false;
    railSearchTriggerRef.value?.focus();
}

function onExpandClick(): void {
    emit("expand");
}

watch(currentWorkspaceId, (workspaceId) => {
    currentExpanded.value = Boolean(workspaceId);
    expandedOtherId.value = null;
    if (workspaceId) void ensureGroup(workspaceId);
});

watch(
    () => sessionStore.readRevision,
    () => {
        const current = currentWorkspaceId.value;
        if (current && currentExpanded.value) void ensureGroup(current, true);
        if (expandedOtherId.value) void ensureGroup(expandedOtherId.value, true);
    },
);

onMounted(() => {
    void loadWorkspaces();
});
</script>

<template>
    <div
        ref="rootRef"
        data-testid="sidebar-collapsed-strip"
        class="flex h-full w-full flex-col items-center bg-sidebar"
        role="navigation"
        :aria-label="t('sidebar.railLabel')"
    >
        <div class="flex w-full shrink-0 flex-col items-center gap-1.5 py-3">
            <Popover :open="railSearchOpen" @update:open="onRailSearchOpenChange">
                <PopoverTrigger as-child>
                    <button
                        ref="railSearchTriggerRef"
                        type="button"
                        data-testid="sidebar-session-search"
                        data-rail-focusable="true"
                        :aria-label="t('sidebar.search')"
                        :title="t('sidebar.search')"
                        class="flex size-9 items-center justify-center rounded-lg text-sidebar-foreground transition-colors hover:bg-sidebar-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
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
            <button
                type="button"
                data-testid="sidebar-rail-new-session"
                data-rail-focusable="true"
                :aria-label="t('sidebar.railNewSession')"
                :title="t('sidebar.railNewSession')"
                class="flex size-9 items-center justify-center rounded-lg text-sidebar-foreground transition-colors hover:bg-sidebar-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                @click="newSessionInCurrentWorkspace"
            >
                <Plus class="size-4" aria-hidden="true" />
            </button>
        </div>

        <div class="h-px w-8 shrink-0 bg-sidebar-border" aria-hidden="true" />

        <div class="min-h-0 w-full flex-1 overflow-y-auto overflow-x-hidden px-1 py-2">
            <div
                v-if="listLoading"
                class="flex w-full justify-center py-4"
                role="status"
                :aria-label="t('sidebar.groupsLoading')"
            >
                <LoaderCircle
                    class="size-4 animate-spin text-muted-foreground motion-reduce:animate-none"
                    aria-hidden="true"
                />
            </div>
            <button
                v-else-if="listError"
                type="button"
                data-testid="sidebar-rail-groups-retry"
                data-rail-focusable="true"
                class="mx-auto flex size-9 items-center justify-center rounded-lg border border-destructive/40 text-destructive focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                :aria-label="listError"
                :title="listError"
                @click="loadWorkspaces"
            >
                <RefreshCw class="size-4" aria-hidden="true" />
            </button>
            <div v-else class="flex w-full flex-col items-center gap-1">
                <section
                    v-for="workspace in orderedWorkspaces"
                    :key="workspace.id"
                    class="flex w-full flex-col items-center gap-1 rounded-xl transition-colors"
                    :class="
                        isExpanded(workspace.id) && !isCurrentGroup(workspace.id)
                            ? 'border border-border/70 bg-muted/30 py-1 shadow-sm'
                            : 'py-0.5'
                    "
                    role="group"
                    :aria-label="groupAriaDescription(workspace)"
                >
                    <button
                        type="button"
                        :data-testid="`sidebar-rail-workspace-${workspace.id}`"
                        :data-rail-workspace-id="workspace.id"
                        data-rail-focusable="true"
                        :aria-label="groupAriaLabel(workspace)"
                        :aria-expanded="isExpanded(workspace.id)"
                        :aria-controls="groupDomId(workspace.id)"
                        :title="groupAriaLabel(workspace)"
                        class="relative flex size-9 shrink-0 items-center justify-center rounded-[10px] border text-[10px] font-bold tracking-[-0.02em] transition-[background-color,border-color,box-shadow] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                        :class="[
                            isCurrentGroup(workspace.id)
                                ? 'border-foreground bg-foreground text-background'
                                : isExpanded(workspace.id)
                                  ? 'border-border bg-background text-foreground ring-1 ring-border'
                                  : 'border-sidebar-border bg-muted/30 text-muted-foreground',
                        ]"
                        @click="toggleGroup(workspace.id)"
                        @keydown="onWorkspaceKeydown($event, workspace.id)"
                    >
                        {{ railInitials(workspaceLabel(workspace), "?") }}
                        <span
                            v-if="
                                !isExpanded(workspace.id) && pendingForWorkspace(workspace.id) > 0
                            "
                            :data-testid="`sidebar-rail-pending-${workspace.id}`"
                            class="absolute -right-1.5 -top-1.5 flex min-w-4 items-center justify-center rounded-full border-2 border-sidebar bg-amber-600 px-0.5 text-[8px] font-extrabold leading-4 text-white"
                            :aria-label="
                                t('sidebar.railPendingAggregate', {
                                    count: pendingForWorkspace(workspace.id),
                                })
                            "
                        >
                            {{ compactBadgeCount(pendingForWorkspace(workspace.id)) }}
                        </span>
                    </button>

                    <div
                        v-if="isExpanded(workspace.id)"
                        :id="groupDomId(workspace.id)"
                        :data-rail-group-id="workspace.id"
                        class="flex w-full flex-col items-center gap-1"
                    >
                        <div
                            v-if="loadingGroups[workspace.id]"
                            class="flex justify-center py-1"
                            role="status"
                            :aria-label="
                                t('sidebar.railGroupLoading', { name: workspaceLabel(workspace) })
                            "
                        >
                            <LoaderCircle
                                class="size-3.5 animate-spin text-muted-foreground motion-reduce:animate-none"
                                aria-hidden="true"
                            />
                        </div>
                        <button
                            v-else-if="failedGroups[workspace.id]"
                            type="button"
                            data-rail-group-retry
                            data-rail-focusable="true"
                            class="flex size-7 items-center justify-center rounded-full border border-destructive/40 text-destructive focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                            :aria-label="
                                t('sidebar.railGroupRetry', { name: workspaceLabel(workspace) })
                            "
                            :title="failedGroups[workspace.id]"
                            @click="ensureGroup(workspace.id, true)"
                            @keydown="onGroupItemKeydown($event, workspace.id)"
                        >
                            <RefreshCw class="size-3.5" aria-hidden="true" />
                        </button>
                        <template v-else>
                            <button
                                v-for="session in railProjection(workspace.id).visible"
                                :key="session.id"
                                type="button"
                                :data-testid="`sidebar-rail-session-${session.id}`"
                                data-rail-session
                                data-rail-focusable="true"
                                :aria-label="sessionAriaLabel(session)"
                                :aria-current="
                                    session.id === sessionStore.currentSessionId
                                        ? 'page'
                                        : undefined
                                "
                                :title="sessionAriaLabel(session)"
                                class="relative flex size-8 shrink-0 items-center justify-center rounded-full border bg-background text-[9px] font-bold transition-[border-color,box-shadow] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                :class="
                                    session.id === sessionStore.currentSessionId
                                        ? 'border-foreground ring-2 ring-foreground ring-offset-2 ring-offset-sidebar'
                                        : 'border-sidebar-border text-foreground hover:border-foreground/50'
                                "
                                @click="openSession(workspace, session)"
                                @keydown="onGroupItemKeydown($event, workspace.id)"
                            >
                                {{ railInitials(sessionTitle(session), "?") }}
                                <span
                                    v-if="pendingForSession(session.id) > 0"
                                    class="absolute -right-1.5 -top-1.5 flex min-w-4 items-center justify-center rounded-full border-2 border-sidebar bg-amber-600 px-0.5 text-[8px] font-extrabold leading-4 text-white"
                                    :aria-label="
                                        t('sidebar.railSessionPending', {
                                            title: sessionTitle(session),
                                            count: pendingForSession(session.id),
                                        })
                                    "
                                >
                                    {{ compactBadgeCount(pendingForSession(session.id)) }}
                                </span>
                                <LoaderCircle
                                    v-else-if="sessionRunTone(session.id) === 'running'"
                                    class="absolute -bottom-1 -right-1 size-3 animate-spin rounded-full bg-sidebar text-blue-600 motion-reduce:animate-none"
                                    aria-hidden="true"
                                />
                                <CircleAlert
                                    v-else-if="sessionRunTone(session.id) === 'failed'"
                                    class="absolute -bottom-1 -right-1 size-3 rounded-full bg-sidebar text-destructive"
                                    aria-hidden="true"
                                />
                            </button>
                            <button
                                v-if="railProjection(workspace.id).hiddenCount > 0"
                                type="button"
                                :data-testid="`sidebar-rail-more-${workspace.id}`"
                                data-rail-focusable="true"
                                :aria-label="
                                    t('sidebar.railMore', { name: workspaceLabel(workspace) })
                                "
                                :title="t('sidebar.railMore', { name: workspaceLabel(workspace) })"
                                class="flex h-6 w-8 items-center justify-center rounded-md text-muted-foreground transition-colors hover:bg-sidebar-accent hover:text-sidebar-accent-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                @click="openAllSessions(workspace)"
                                @keydown="onGroupItemKeydown($event, workspace.id)"
                            >
                                <MoreHorizontal class="size-4" aria-hidden="true" />
                            </button>
                            <button
                                v-if="railProjection(workspace.id).visible.length === 0"
                                type="button"
                                :data-testid="`sidebar-rail-new-${workspace.id}`"
                                data-rail-group-new
                                data-rail-focusable="true"
                                :aria-label="
                                    t('sidebar.groupNewSessionNamed', {
                                        name: workspaceLabel(workspace),
                                    })
                                "
                                :title="
                                    t('sidebar.groupNewSessionNamed', {
                                        name: workspaceLabel(workspace),
                                    })
                                "
                                class="flex size-8 items-center justify-center rounded-full border border-dashed border-sidebar-border text-muted-foreground transition-colors hover:bg-sidebar-accent hover:text-sidebar-accent-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                @click="newSessionInWorkspace(workspace)"
                                @keydown="onGroupItemKeydown($event, workspace.id)"
                            >
                                <MessageSquarePlus class="size-4" aria-hidden="true" />
                            </button>
                        </template>
                    </div>
                </section>
            </div>
        </div>

        <div
            v-if="props.canExpand"
            class="flex w-full shrink-0 justify-center border-t border-sidebar-border px-2 py-2"
        >
            <button
                type="button"
                data-testid="sidebar-expand"
                data-rail-focusable="true"
                :aria-label="expandLabel"
                :title="expandLabel"
                :aria-expanded="false"
                :data-global-rail-collapsed="globalRailCollapsed ? 'true' : 'false'"
                class="flex h-9 w-9 items-center justify-center rounded-lg text-sidebar-foreground transition-colors hover:bg-sidebar-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                @click="onExpandClick"
            >
                <PanelLeftOpen class="size-4" aria-hidden="true" />
            </button>
        </div>
    </div>
</template>
