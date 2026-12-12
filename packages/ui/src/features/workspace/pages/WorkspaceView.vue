<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { useWorkspaceStore } from "../stores/workspace";
import { useSessionStore } from "../../../stores/session";
import { sessionDisplayTitle } from "../lib/sessionTitle";
import { useWorkspaceDocumentTitle } from "../composables/useWorkspaceDocumentTitle";
import { useWorkspaceNav } from "../composables/useWorkspaceNav";
import { useWorkspaceConnectionStore } from "../../../stores/workspaceConnection";
import { useAuthStore } from "../../../stores/auth";
import { useChatStore } from "../chat/stores/chat";
import { ApiError, api, type WorkspaceAgentBinding } from "../../../composables/api";
import { useWorkspaceSSE } from "../composables/useWorkspaceSSE";
import { logger } from "../../../lib/logger";
import {
    causeErrorToastText,
    problemDetailText,
    type ErrorPresentation,
} from "../../../lib/errorMessages";
import { clearTabWorkspace } from "../../../lib/workspaceContext";
import { toast } from "vue-sonner";
import { ArrowLeft, FolderTree, LayoutGrid, PanelRightClose, PanelRightOpen } from "@lucide/vue";
import { useMediaQuery } from "@vueuse/core";
import WorkspaceWorkbench from "../components/WorkspaceWorkbench.vue";
import WorkspaceCreateDialog from "../components/WorkspaceCreateDialog.vue";
import WorkspaceAgentSessionNotices from "../components/WorkspaceAgentSessionNotices.vue";
import MobileWorkspaceSheet from "../components/MobileWorkspaceSheet.vue";
import MobileChatSheet from "../components/MobileChatSheet.vue";
import MobileChangesSheet from "../components/MobileChangesSheet.vue";
import FileImportDialog from "../components/FileImportDialog.vue";
import ChatPanel from "../chat/components/ChatPanel.vue";
import { workspacePath, workspaceSessionPath } from "../../../lib/routes";
import { requestNotesPanelForNextSession } from "../../scratchpad/lib/panelPreference";
import { settingsDomainPath } from "../../../lib/settingsIa";
import BaseModal from "../../../components/shared/BaseModal.vue";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import { Button } from "@/components/ui/button";
import { Empty, EmptyContent, EmptyHeader, EmptyMedia, EmptyTitle } from "@/components/ui/empty";

const route = useRoute(),
    router = useRouter(),
    ws = useWorkspaceStore(),
    sessionStore = useSessionStore();
const auth = useAuthStore(),
    chatStore = useChatStore();
const { t } = useI18n();
const isMobileViewport = useMediaQuery("(max-width: 767px)");
const mobileFileEditing = computed(() => !!(ws.activeFilePath || ws.activeDirPath));
const routeWorkspaceId = computed(() => {
    const value = route.params.workspaceId as string | undefined;
    return value && value !== "new" ? value : "";
});
const routeSessionId = computed(() => (route.params.sessionId as string | undefined) ?? "");
// run-terminal usage line in the workspace conversation header.
// Page identity comes only from the route; this view is the session page.
const usageLineSessionId = computed(() => routeSessionId.value);
const lastUsage = computed(() =>
    usageLineSessionId.value ? chatStore.getSessionLastUsage(usageLineSessionId.value) : null,
);
const usageInput = computed(() => lastUsage.value?.inputTokens);
const usageOutput = computed(() => lastUsage.value?.outputTokens);

/**
 * 底部状态栏搬到壳层后，**用量**也和连接态一样是页面级读数，由本页发布、壳层只读。
 * `0` 是有效读数（有 run 但 0 token），所以只在「无 run」时传 `null`。
 */
const connectionReadout = useWorkspaceConnectionStore();
watch(
    [usageInput, usageOutput],
    ([input, output]) => {
        connectionReadout.publishUsage(input ?? null, output ?? null);
    },
    { immediate: true },
);

const showCreateDialog = ref(false);
const showMobileFiles = ref(false),
    showMobileChanges = ref(false),
    mobileChatOpen = ref(false),
    mobileAuxTab = ref<"monitor" | "changes" | "members" | "notes">("monitor");
const showAgentSelection = ref(false),
    workspaceAgents = ref<WorkspaceAgentBinding[]>([]);
const selectedAgentPrincipalId = ref(""),
    creatingAgentSession = ref(false);

// ── The workbench owns the workspace layout ─────────────────────────────────────────────
// The file tree and the right dock (code / changes / monitor) live in
// `WorkspaceWorkbench`; this page is data assembly + dialogs + the routed
// center content. Dock state is per workspace and survives session switches.
function handleToggleChanges() {
    if (isMobileViewport.value) {
        if (showMobileChanges.value && mobileAuxTab.value === "changes") {
            showMobileChanges.value = false;
            return;
        }
        mobileAuxTab.value = "changes";
        showMobileChanges.value = true;
    }
}

function handleToggleNotes() {
    if (isMobileViewport.value) {
        if (showMobileChanges.value && mobileAuxTab.value === "notes") {
            showMobileChanges.value = false;
            return;
        }
        mobileAuxTab.value = "notes";
        showMobileChanges.value = true;
    }
}

// the right-panel Monitor is the Chat default view.
function handleToggleMonitor() {
    if (isMobileViewport.value) {
        if (showMobileChanges.value && mobileAuxTab.value === "monitor") {
            showMobileChanges.value = false;
            return;
        }
        mobileAuxTab.value = "monitor";
        showMobileChanges.value = true;
    }
}

/**
 * 溢出菜单的成员入口（**保留作兜底**，落点不变）。
 *
 * 主入口是标题区的「头像堆叠 + 人数 + @N」→ `MobileMembersSheet`（独立高 sheet）。
 * 这里仍走 aux tab：既有 e2e 覆盖这条路径，两个入口最终复用**同一个**
 * `SessionParticipantsPanel`。
 */
function handleToggleMembers() {
    if (isMobileViewport.value) {
        if (showMobileChanges.value && mobileAuxTab.value === "members") {
            showMobileChanges.value = false;
            return;
        }
        mobileAuxTab.value = "members";
        showMobileChanges.value = true;
    }
}

function handleWorkspaceCreated(id: string) {
    router.push(workspacePath(id));
}

/**
 * 只有**已绑定且未禁用**的 agent 才能建会话 ——
 * 未绑定 → CP 403「not bound」；已禁用 → CP 409 `AGENT_PRINCIPAL_DISABLED`。
 * 把它们列出来等于把用户送进一个必然失败的点击。
 */
/** none-bound / all-disabled / no-default 三态（后者不能误判成 all-disabled）。 */
const agentUnavailableReason = ref<"" | "none-bound" | "all-disabled" | "no-default">("");

const agentUnavailableCopy = computed(() => {
    if (agentUnavailableReason.value === "all-disabled") return t("workspace.noEnabledAgent");
    if (agentUnavailableReason.value === "no-default") return t("workspace.noDefaultAgent");
    return t("workspace.noBoundAgent");
});
/**
 * CP 对「解析不出可用默认智能体」的 400 带一句**可操作**文案（改默认的端点与配置键）。
 * 首屏只保留中文可执行文案；CP 原文进折叠区，避免把英文与端点直接上屏。
 */
const agentSessionNotice = ref<ErrorPresentation | null>(null);
const canManageProviderConnections = computed(() => auth.isAdmin);
const providerNoticeMemberHint = computed(() => t("workspace.providerNoticeMemberHint"));
const providerNoticeMemberPath = computed(() => t("workspace.providerNoticeMemberPath"));

function providerNoticeCopy(code: string | null | undefined): string | null {
    if (code === "PROVIDER_REQUIRED") return t("workspace.providerNoticeMissingConnection");
    if (code === "PROVIDER_CONNECTION_AMBIGUOUS") {
        return t("workspace.providerNoticeAmbiguousConnection");
    }
    if (code === "LLM_PROFILE_CONFLICT") return t("workspace.providerNoticeProfileConflict");
    return null;
}

const boundWorkspaceAgents = computed(() =>
    workspaceAgents.value.filter((agent) => agent.bound === true && agent.disabled !== true),
);

/** dock 参与者面板的「提及」→ composer 草稿（不发送）。 */
const chatPanelRef = ref<InstanceType<typeof ChatPanel> | null>(null);

function handleParticipantMention(name: string): void {
    chatPanelRef.value?.insertMention?.(name);
}

/** 摘要行 = 会话配置页签快捷开关；事件名沿用 open-context-panel 契约。 */
const workbenchRef = ref<InstanceType<typeof WorkspaceWorkbench> | null>(null);
const mobileChatSheetRef = ref<InstanceType<typeof MobileChatSheet> | null>(null);
/**
 * 右栏开关的状态只有 `WorkspaceWorkbench#dockOpen` 一个来源（`layout.dockCollapsed`），
 * 这里经 `defineExpose` 读同一份；**不复制**第二个 ref，也不落第二把 localStorage 键。
 */
const workbenchDockOpen = computed(() => workbenchRef.value?.dockOpen ?? false);
function toggleWorkbenchDock(): void {
    workbenchRef.value?.toggleDock();
}
function handleOpenContextPanel(): void {
    workbenchRef.value?.openSessionConfigTab(sessionId.value);
}

/**
 * 空会话没有默认智能体时，主按钮「添加智能体」落到右栏成员面板
 * （名册与添加入口都在那里）。`openDockTab` 已含「已开则聚焦 + 展开右栏」。
 */
function handleOpenMembersPanel(): void {
    if (isMobileViewport.value) {
        mobileChatSheetRef.value?.openMembers();
        return;
    }
    workbenchRef.value?.openDockTab("members");
}

/**
 * 工作区 Agent 管理只在 `/workbench/{id}/members` 的合并成员列表（`WorkspaceAgentsPanel`），
 * dock 没有 `agents` 页签。桌面入口一律落到成员页；手机本来就由成员页承载，不走对话框。
 */
function handleOpenAgentsPanel(): void {
    void router.push({
        name: "workspace-members",
        params: { workspaceId: workspaceId.value },
    });
}

const agentSessionActionLabel = computed(() =>
    !auth.canWriteWorkspace || boundWorkspaceAgents.value.length === 0
        ? t("workspace.returnToWorkspaceOverview")
        : t("workspace.agentSessionChooseAction"),
);

function openAgentSessionRecovery(): void {
    if (boundWorkspaceAgents.value.length > 0) {
        showAgentSelection.value = true;
        return;
    }
    if (auth.canWriteWorkspace) {
        showAgentSelection.value = false;
        handleOpenAgentsPanel();
        return;
    }
    showAgentSelection.value = false;
    void router.push(workspacePath(workspaceId.value));
}

function openProviderDefaultsSettings(): void {
    void router.push(
        settingsDomainPath(
            canManageProviderConnections.value ? "instance" : "user",
            "model-config",
        ),
    );
}

function openMemberSettings(): void {
    void router.push(settingsDomainPath("user", "model-config"));
}

function openMyAccess(): void {
    void router.push("/settings/authorization-overview");
}

const sessionId = computed(() => {
    // A session route should always carry the route id; the store id is only a
    // post-create hydration fallback.
    return routeSessionId.value || sessionStore.currentSessionId || null;
});

/** P1-2: the center header shows the session, never the workspace name again. */
const sessionTitle = computed(() => {
    const session = sessionStore.sessions.find((item) => item.id === sessionId.value);
    return session
        ? sessionDisplayTitle(session.title, t("workspace.sessionDefaultTitle"))
        : t("workspace.chatHeader");
});

const workspaceId = computed(() => routeWorkspaceId.value || auth.currentWorkspaceId || "");
const { workspaceName } = useWorkspaceNav(() => auth.currentWorkspaceId || "");
const workspaceTitle = computed(() =>
    workspaceId.value ? workspaceName.value : t("workspace.noWorkspaceTitle"),
);
useWorkspaceDocumentTitle({
    workspaceName: workspaceTitle,
    sessionTitle: computed(() => (sessionId.value ? sessionTitle.value : "")),
});

const workspaceEvents = useWorkspaceSSE(workspaceId, {
    onEvent: (event) => ws.applyWorkspaceEvent(event),
});

let workspaceLoadSequence = 0;

async function selectSessionForWorkspace() {
    const targetWorkspaceId = workspaceId.value;
    if (!targetWorkspaceId) return null;
    const sequence = ++workspaceLoadSequence;
    try {
        await auth.selectWorkspace(targetWorkspaceId);
        if (sequence !== workspaceLoadSequence) return null;
        void auth.ensureSelfPermissions();
        await sessionStore.loadSessions();
        if (sequence !== workspaceLoadSequence) return null;
        if (!routeSessionId.value) {
            sessionStore.clearCurrentSession();
            return null;
        }
        let existing = sessionStore.sessions.find(
            (session) =>
                session.workspaceId === targetWorkspaceId && session.id === routeSessionId.value,
        );
        if (!existing && routeSessionId.value) {
            const loaded = await sessionStore.loadSession(routeSessionId.value);
            if (sequence === workspaceLoadSequence && loaded.workspaceId === targetWorkspaceId) {
                existing = loaded;
            }
        }
        if (sequence !== workspaceLoadSequence) return null;
        if (existing) {
            sessionStore.selectSession(existing.id);
            return existing.id;
        }
        sessionStore.clearCurrentSession();
        return null;
    } catch (cause) {
        if (sequence !== workspaceLoadSequence) return null;
        const code = cause instanceof ApiError ? cause.problem.code : "";
        if (
            routeWorkspaceId.value === targetWorkspaceId &&
            (code === "WORKSPACE_FORBIDDEN" || code === "WORKSPACE_NOT_FOUND")
        ) {
            // Stale/deleted tab workspace: clear it so the home route can
            // bootstrap the default workspace without a redirect loop.
            await router.replace({ name: "workbench-home" });
            return null;
        }
        // CP 英文 detail 不当 toast 主文案；本地化文案 + 稳定错误码。
        const message = causeErrorToastText(t, cause, t("workspace.loadFailed"));
        logger.error("Load workspace failed", cause);
        toast.error(message);
        return null;
    }
}

/**
 * 用某个主体建会话。默认值路径与手动选择路径共用这一份，
 * 否则 400 回退与工作区上下文恢复很快就会只修好一边。
 *
 * <p>`fallbackOnMissingDefault` 只在「拿默认值直接进」这条路上为 true：CP 用 400 表示
 * 「没有可用的默认值」，那不是故障而是**回退信号**；手动选择路径上的 400 仍按普通失败 toast，
 * 否则用户会以为再选一次就能成功。其它状态码（403/409/5xx）一律 toast + 上下文恢复。</p>
 */
async function submitAgentSession(
    agentPrincipalId: string,
    fallbackOnMissingDefault: boolean,
): Promise<{ id: string | null; missingDefault: boolean }> {
    if (!workspaceId.value || creatingAgentSession.value) {
        return { id: null, missingDefault: false };
    }
    creatingAgentSession.value = true;
    try {
        const session = await sessionStore.createSession(agentPrincipalId);
        requestNotesPanelForNextSession();
        showAgentSelection.value = false;
        agentSessionNotice.value = null;
        await router.push(workspaceSessionPath(workspaceId.value, session.id));
        return { id: session.id, missingDefault: false };
    } catch (cause) {
        const status = cause instanceof ApiError ? cause.problem.status : undefined;
        if (fallbackOnMissingDefault && status === 400) {
            // 默认值失效（被取消/被禁用/尚无默认）⇒ 回到手动选择，不算失败。
            // 用户首层需要「选智能体或去管理」这句可执行文案；
            // CP 原文（含端点）只作为技术详情保留，折叠态不渲染。
            const technicalDetail = problemDetailText(cause, "") || null;
            const missingDefault =
                /agentPrincipalId\s+is\s+required|no\s+usable\s+default\s+agent|no\s+default\s+agent/i.test(
                    technicalDetail ?? "",
                );
            agentSessionNotice.value = {
                copy:
                    providerNoticeCopy(cause instanceof ApiError ? cause.problem.code : null) ??
                    (missingDefault
                        ? t("workspace.providerNoticeDefaultAgentMissing")
                        : t("workspace.createSessionFailed")),
                code: cause instanceof ApiError ? (cause.problem.code ?? null) : null,
                technicalDetail,
            };
            logger.warn("Workspace default Agent rejected; falling back to the picker", cause);
            return { id: null, missingDefault: true };
        }
        const message = causeErrorToastText(t, cause, t("workspace.createSessionFailed"));
        logger.error("Create session failed", cause);
        toast.error(message);
        // a workspace-context rejection must be
        // recoverable, not a dead-end toast — send the user to the picker.
        const code = cause instanceof ApiError ? cause.problem.code : "";
        if (code === "WORKSPACE_CONTEXT_REQUIRED" || code === "WORKSPACE_CONTEXT_CONFLICT") {
            showAgentSelection.value = false;
            // clear the tab context before going back to the picker. The router
            // guard's workbench-home branch re-redirects to `/workbench/<tabId>` whenever a
            // tab context exists, so leaving it set turned this recovery into a bounce loop
            // (and the picker's early-return branch then never cleared its loading state).
            clearTabWorkspace();
            await router.push({ name: "workbench-home" });
        }
        return { id: null, missingDefault: false };
    } finally {
        creatingAgentSession.value = false;
    }
}

async function createSessionForWorkspace() {
    if (!workspaceId.value) await auth.hydrateWorkspace();
    if (!workspaceId.value) return null;
    try {
        await auth.selectWorkspace(workspaceId.value);
        void auth.ensureSelfPermissions();
        workspaceAgents.value = await api.getWorkspaceAgents(workspaceId.value);
    } catch (cause) {
        // 列表**读失败** ≠ 没有绑定：403/网络失败必须说「读不到」，不能伪装成「尚未绑定」。
        const message = causeErrorToastText(t, cause, t("workspace.agentsLoadFailed"));
        logger.error("Load Workspace Agents failed", cause);
        toast.error(message);
        return null;
    }
    agentUnavailableReason.value = "";
    agentSessionNotice.value = null;
    // 默认标记只认服务端列表（`isDefault`）。列表没有默认时不发空字符串请求 ——
    // CP 的 resolveOrNull 会合法地建出无默认 TO 的会话，这正是要消掉的静默路径。
    const defaultAgent = boundWorkspaceAgents.value.find((agent) => agent.isDefault === true);
    if (!defaultAgent) {
        // `isDefault` is the effective config chain projected by CP, so this is the server's
        // conclusion rather than a client-side guess.
        agentUnavailableReason.value =
            boundWorkspaceAgents.value.length > 0
                ? "no-default"
                : workspaceAgents.value.some(
                        (agent) => agent.bound === true && agent.disabled === true,
                    )
                  ? "all-disabled"
                  : "none-bound";
        selectedAgentPrincipalId.value = "";
        showAgentSelection.value = true;
        return null;
    }
    const result = await submitAgentSession(defaultAgent.principalId, true);
    if (result.id) return result.id;
    return null;
}

function backToWorkspaceSessions(event: MouseEvent): void {
    if (
        !workspaceId.value ||
        event.button !== 0 ||
        event.metaKey ||
        event.ctrlKey ||
        event.shiftKey ||
        event.altKey
    ) {
        return;
    }
    event.preventDefault();
    void router.push(workspacePath(workspaceId.value));
}

async function confirmCreateAgentSession() {
    // 选择 agent 不是建会话的强制路径 —— 空选择 = 先建空会话，稍后发消息/再选 TO。
    const result = await submitAgentSession(selectedAgentPrincipalId.value, false);
    return result.id;
}

watch(
    () => sessionId.value,
    (id) => {
        if (id) sessionStore.selectSession(id);
    },
    { immediate: true },
);

// Keep the workspace store's per-session file selection in sync. The dock's
// `code` tab is opened by the workbench (it owns the dock state).
watch(
    () => ws.activeFilePath,
    () => {
        ws.syncActiveFileToSession();
    },
);

onMounted(() => {
    void selectSessionForWorkspace();
});

watch([workspaceId, routeSessionId], () => {
    void selectSessionForWorkspace();
});

// 移动端宿主是 dock 的替身：结构上只在移动视口渲染；这里的 watch 只负责收起遗留的 sheet 状态。
// changes/monitor 入口在溢出菜单里，关闭焦点需显式 @close-auto-focus 还给触发按钮。
watch(isMobileViewport, (mobile) => {
    if (mobile) return;
    showMobileFiles.value = false;
    showMobileChanges.value = false;
    mobileChatOpen.value = false;
});
</script>

<template>
    <!-- Empty state: only reachable when no active workspace.
       The create dialog is the sole creation entry (409 makes it purely defensive). -->
    <div
        v-if="!auth.workspace && !workspaceId"
        class="flex h-full flex-col items-center justify-center gap-4 p-6 text-center"
    >
        <div class="flex size-16 items-center justify-center rounded-2xl border border-dashed">
            <FolderTree class="size-7 text-muted-foreground" aria-hidden="true" />
        </div>
        <h1 data-testid="workspace-session-title" class="text-lg font-semibold">
            {{ t("workspace.noWorkspaceTitle") }}
        </h1>
        <p class="max-w-sm text-sm text-muted-foreground">
            {{ t("workspace.noWorkspaceBody") }}
        </p>
        <!-- 低频可逆的「创建工作区」入口不配主按钮层级，中性 ghost。 -->
        <button
            class="px-4 py-2 text-sm rounded border text-foreground transition-colors hover:bg-accent"
            @click="showCreateDialog = true"
        >
            {{ t("workspace.noWorkspaceCreate") }}
        </button>
        <p class="max-w-md text-xs text-muted-foreground border-t border-dashed pt-3">
            {{ t("workspace.noWorkspaceFootnote") }}
        </p>
    </div>
    <div v-else class="flex h-full min-w-0 flex-col">
        <!--
            右栏开合开关放在**页级顶栏**，两栏之上 —— 它不能随中栏宽度移动
            （挂在中栏第一行时，右栏开合/侧栏折叠/窗口缩放都会改 x）。
            同一屏只有一颗 toggle：本行在会话页恒在，`WorkspaceWorkbench` 容器页签行那颗
            `v-if="!onSessionRoute"` 不再重复出现。
            状态只有 `WorkspaceWorkbench#dockOpen` 一个来源（`defineExpose` 读同一份）。
            移动壳（`isMobileViewport`）不渲染右栏开关 —— `WorkspaceWorkbench`
            在该形态渲染 `FileEditor` + sheets，右栏整列不存在；且壳层 `mobile-sidebar-toggle`
            是 `fixed right-3 top-3` 的 36px 按钮，与本按钮的顶右角直接重叠，真实指针点击
            落在导航键上（375×812 实测），aria 与图标都不会翻。移动端右栏的替身是
            `WorkspaceToolbar` 的 files/monitor/changes 三个 sheet 入口。
        -->
        <div
            data-testid="session-topbar"
            class="flex h-8 shrink-0 items-center gap-2 border-b bg-muted/5 pl-3 pr-0 text-xs text-muted-foreground"
        >
            <a
                v-if="isMobileViewport && workspaceId"
                data-testid="session-back-to-workspace"
                :href="workspacePath(workspaceId)"
                class="inline-flex min-h-7 shrink-0 items-center gap-1 rounded px-1 transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                :aria-label="t('workspaceNav.overview')"
                :title="t('workspaceNav.overview')"
                @click="backToWorkspaceSessions"
            >
                <ArrowLeft class="size-3.5" aria-hidden="true" />
                <span>{{ t("workspaceNav.overview") }}</span>
            </a>
            <h1
                data-testid="workspace-session-title"
                class="min-w-0 truncate text-xs font-semibold text-foreground"
                :data-workspace-id="auth.workspace?.id"
                :data-role="auth.workspaceRole"
                :data-can-write="String(auth.canWriteWorkspace)"
                :title="sessionTitle"
                :aria-label="sessionTitle"
            >
                {{ sessionTitle }}
            </h1>
            <span
                v-if="!auth.canWriteWorkspace"
                data-testid="workspace-viewer-badge"
                class="rounded border border-amber-500/40 px-1.5 py-0.5 text-xs text-amber-700 dark:text-amber-300"
            >
                {{ t("workspace.viewerReadOnly") }}
            </span>
            <!-- 会话配置摘要由 SessionSettingsPanel 用 Teleport 落进来。 -->
            <div id="session-topbar-actions" class="ml-auto flex min-w-0 items-center gap-1" />
            <button
                v-if="!isMobileViewport"
                type="button"
                data-testid="workspace-dock-toggle"
                class="inline-flex min-h-7 min-w-7 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                :aria-pressed="workbenchDockOpen"
                :aria-label="
                    workbenchDockOpen
                        ? t('workspace.dockToggleClose')
                        : t('workspace.dockToggleOpen')
                "
                :title="
                    workbenchDockOpen
                        ? t('workspace.dockToggleClose')
                        : t('workspace.dockToggleOpen')
                "
                @click="toggleWorkbenchDock"
            >
                <PanelRightClose v-if="workbenchDockOpen" class="size-3.5" aria-hidden="true" />
                <PanelRightOpen v-else class="size-3.5" aria-hidden="true" />
            </button>
        </div>
        <div class="flex min-h-0 min-w-0 flex-1">
            <WorkspaceWorkbench
                ref="workbenchRef"
                :workspace-id="workspaceId"
                :session-id="sessionId"
                :is-mobile="isMobileViewport"
                :sse-connecting="workspaceEvents.isConnecting.value"
                :mobile-changes-open="showMobileChanges"
                :mobile-aux-tab="mobileAuxTab"
                @agents="handleOpenAgentsPanel"
                @files="showMobileFiles = true"
                @mobile-toggle-changes="handleToggleChanges"
                @mobile-toggle-notes="handleToggleNotes"
                @mobile-toggle-monitor="handleToggleMonitor"
                @mobile-toggle-members="handleToggleMembers"
                @mention="handleParticipantMention"
            >
                <template #center>
                    <!-- Conversation is the main column; the workbench renders it for desktop.
                     `min-h-0` is load-bearing: as a flex item this column must be allowed to
                     shrink to the row height. Without it `min-height:auto` makes it grow to the
                     transcript's content height, `h-full` inside it resolves to that height
                     instead of the viewport's, and the message scroller ends up as tall as all
                     messages (60 of them ⇒ `scrollHeight == clientHeight`, nothing scrolls). -->
                    <div
                        class="flex min-h-0 min-w-0 flex-1 flex-col"
                        data-testid="workspace-conversation"
                    >
                        <!--
                        会话身份行与右栏开合开关在页级 topbar
                        （`WorkspaceWorkbench` 的 `session-topbar`），本列不渲染任何身份行。
                        **状态不在这里**：连接态/沙箱读数仍在底部状态栏（WorkspaceStatusBar）。
                    -->
                        <!--
                            两块通知由 `WorkspaceAgentSessionNotices` 承载，
                            与索引分支共用一份实现。
                        -->
                        <WorkspaceAgentSessionNotices
                            :notice="agentSessionNotice"
                            :unavailable-copy="agentUnavailableReason ? agentUnavailableCopy : ''"
                            :unavailable-action-label="agentSessionActionLabel"
                            :action-label="agentSessionActionLabel"
                            :provider-settings-label="t('workspace.openProviderSettings')"
                            :provider-settings-hint="providerNoticeMemberPath"
                            :can-manage-provider-connections="canManageProviderConnections"
                            :provider-member-hint="providerNoticeMemberHint"
                            :provider-my-settings-label="t('workspace.openMyModelSettings')"
                            :provider-request-admin-label="
                                t('workspace.requestProviderAdminAction')
                            "
                            :provider-request-admin-copied-label="
                                t('workspace.providerNoticeCopied')
                            "
                            :provider-view-access-label="t('workspace.providerNoticeViewRole')"
                            :provider-missing-connection-copy="
                                t('workspace.providerNoticeMissingConnection')
                            "
                            :provider-ambiguous-connection-copy="
                                t('workspace.providerNoticeAmbiguousConnection')
                            "
                            :provider-profile-conflict-copy="
                                t('workspace.providerNoticeProfileConflict')
                            "
                            :technical-detail-label="t('errors.technicalDetail')"
                            :error-code-label="t('errors.errorCodeLabel')"
                            @manage-agents="openAgentSessionRecovery"
                            @recover="openAgentSessionRecovery"
                            @open-provider-settings="openProviderDefaultsSettings"
                            @open-my-settings="openMemberSettings"
                            @view-my-access="openMyAccess"
                        />

                        <ChatPanel
                            v-if="sessionId"
                            ref="chatPanelRef"
                            :session-id="sessionId"
                            :is-mobile="isMobileViewport"
                            :auto-focus-members="!isMobileViewport"
                            @open-context-panel="handleOpenContextPanel"
                            @open-members-panel="handleOpenMembersPanel"
                        />
                        <Empty v-else data-testid="workspace-session-empty" class="min-h-0 flex-1">
                            <EmptyHeader>
                                <EmptyMedia variant="icon">
                                    <LayoutGrid class="size-4" aria-hidden="true" />
                                </EmptyMedia>
                                <EmptyTitle>{{ t("workspace.noSession") }}</EmptyTitle>
                            </EmptyHeader>
                            <EmptyContent>
                                <Button
                                    type="button"
                                    data-testid="workspace-create-session"
                                    @click="createSessionForWorkspace()"
                                >
                                    {{ t("workspace.createSession") }}
                                </Button>
                            </EmptyContent>
                        </Empty>
                    </div>
                </template>
            </WorkspaceWorkbench>
        </div>

        <FileImportDialog v-if="ws.showImportDialog" />
        <!-- 结构性互斥 —— 桌面视口下这台替身**根本不存在**（只靠 `md:hidden`
             藏触发器会把已打开的内容留在 DOM 里）。`showMobileFiles` 只作打开状态。 -->
        <MobileWorkspaceSheet
            v-if="isMobileViewport"
            :open="showMobileFiles"
            @close="showMobileFiles = false"
            @add-workspace="showCreateDialog = true"
        />

        <MobileChangesSheet
            v-if="isMobileViewport"
            :open="showMobileChanges"
            :session-id="sessionId"
            :workspace-id="workspaceId"
            :tab="mobileAuxTab"
            @update:tab="mobileAuxTab = $event"
            @close="showMobileChanges = false"
        />

        <MobileChatSheet
            v-if="sessionId"
            ref="mobileChatSheetRef"
            v-model:open="mobileChatOpen"
            :session-id="sessionId"
            :is-mobile="isMobileViewport"
            :hide-chat-panel="!mobileFileEditing"
        />

        <BaseModal
            width="form"
            :show="showAgentSelection"
            :title="t('workspace.chooseAgentTitle')"
            @close="showAgentSelection = false"
        >
            <div class="space-y-4">
                <label for="workspace-agent-principal" class="block text-sm text-foreground">
                    {{ t("workspace.chooseAgentLabel") }}
                </label>
                <!-- 没有可选的已绑定主体时给明确空态（不是死路：右侧有打开管理入口）。 -->
                <div
                    v-if="boundWorkspaceAgents.length === 0"
                    data-testid="workspace-agent-picker-empty"
                    class="space-y-2 rounded-md border border-dashed p-3 text-xs text-muted-foreground"
                >
                    <p>{{ t("workspace.chooseAgentEmpty") }}</p>
                    <button
                        type="button"
                        class="rounded border border-amber-500/50 px-2 py-0.5 text-amber-700"
                        data-testid="workspace-agent-picker-manage"
                        @click="openAgentSessionRecovery"
                    >
                        {{ agentSessionActionLabel }}
                    </button>
                </div>
                <Select v-else v-model="selectedAgentPrincipalId">
                    <SelectTrigger
                        id="workspace-agent-principal"
                        data-testid="workspace-agent-principal-select"
                        class="w-full rounded-md border bg-background px-3 py-2 text-sm"
                    >
                        <SelectValue :placeholder="t('workspace.chooseAgentPlaceholder')" />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem
                            v-for="agent in boundWorkspaceAgents"
                            :key="agent.principalId"
                            :value="agent.principalId"
                        >
                            {{ agent.name
                            }}<template v-if="agent.templateName">
                                · {{ agent.templateName }}</template
                            >
                        </SelectItem>
                    </SelectContent>
                </Select>
                <div class="flex justify-end gap-2">
                    <button
                        type="button"
                        class="rounded-md border px-3 py-2 text-sm"
                        @click="showAgentSelection = false"
                    >
                        {{ t("workspace.cancel") }}
                    </button>
                    <!-- TO 可选 —— 不选 agent 也能建会话并直接发消息。 -->
                    <button
                        type="button"
                        data-testid="workspace-create-agentless-session"
                        class="rounded-md border px-3 py-2 text-sm"
                        :disabled="creatingAgentSession"
                        @click="confirmCreateAgentSession"
                    >
                        {{ t("workspace.createSessionWithoutAgent") }}
                    </button>
                    <button
                        type="button"
                        data-testid="workspace-create-agent-session"
                        class="rounded-md bg-primary px-3 py-2 text-sm text-primary-foreground disabled:opacity-50"
                        :disabled="!selectedAgentPrincipalId || creatingAgentSession"
                        @click="confirmCreateAgentSession"
                    >
                        {{ t("workspace.createSession") }}
                    </button>
                </div>
            </div>
        </BaseModal>
    </div>

    <!-- one creation entry for both the empty state and existing workspaces. -->
    <WorkspaceCreateDialog
        :open="showCreateDialog"
        @close="showCreateDialog = false"
        @created="handleWorkspaceCreated"
    />
</template>
