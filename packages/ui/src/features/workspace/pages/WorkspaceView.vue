<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { useWorkspaceStore } from "../stores/workspace";
import { useSessionStore } from "../../../stores/session";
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
import { FolderTree, LayoutGrid, PanelRightClose, PanelRightOpen } from "@lucide/vue";
import { useMediaQuery } from "@vueuse/core";
import WorkspaceWorkbench from "../components/WorkspaceWorkbench.vue";
import WorkspaceCreateDialog from "../components/WorkspaceCreateDialog.vue";
import WorkspaceSessionsIndex from "./WorkspaceSessionsIndex.vue";
import MobileWorkspaceSheet from "../components/MobileWorkspaceSheet.vue";
import MobileChatSheet from "../components/MobileChatSheet.vue";
import MobileChangesSheet from "../components/MobileChangesSheet.vue";
import FileImportDialog from "../components/FileImportDialog.vue";
import WorkspaceSourceImportDialog from "../components/WorkspaceSourceImportDialog.vue";
import ChatPanel from "../chat/components/ChatPanel.vue";
import { workspacePath, workspaceSessionPath } from "../../../lib/routes";
import { settingsDomainPath } from "../../../lib/settingsIa";
import BaseModal from "../../../components/shared/BaseModal.vue";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../components/ui/collapsible";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import { Button } from "@/components/ui/button";
import {
    Empty,
    EmptyContent,
    EmptyDescription,
    EmptyHeader,
    EmptyMedia,
    EmptyTitle,
} from "@/components/ui/empty";

const route = useRoute(),
    router = useRouter(),
    ws = useWorkspaceStore(),
    sessionStore = useSessionStore();
const props = defineProps<{ mode?: "workbench" | "session" }>();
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
/**
 * task-1372（用户裁定）：只有会话路由由页级 topbar 承载右栏开关；工作区首页仍由
 * `WorkspaceWorkbench` 的容器页签行承担 —— 同一屏恒为 1 颗（两边互斥的 `v-if`）。
 */
const onSessionRoute = computed(() =>
    props.mode ? props.mode === "session" : route.name === "workbench-session",
);

// PLAN-0343: run-terminal usage line in the workspace conversation header.
// Page identity comes only from the route; the workspace root shows the session index and has no usage line.
const usageLineSessionId = computed(() => (onSessionRoute.value ? routeSessionId.value : ""));
const lastUsage = computed(() =>
    usageLineSessionId.value ? chatStore.getSessionLastUsage(usageLineSessionId.value) : null,
);
const usageInput = computed(() => lastUsage.value?.inputTokens);
const usageOutput = computed(() => lastUsage.value?.outputTokens);

/**
 * task-160 / `D-1527` ①：底部状态栏搬到壳层后，**用量**也和连接态一样是页面级读数，
 * 由本页发布、壳层只读。`0` 是有效读数（有 run 但 0 token），所以只在「无 run」时传 `null`。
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
const showSourceImportDialog = ref(false),
    showMobileFiles = ref(false),
    showMobileChanges = ref(false),
    mobileChatOpen = ref(false),
    mobileAuxTab = ref<"monitor" | "changes" | "members">("monitor");
const showAgentSelection = ref(false),
    workspaceAgents = ref<WorkspaceAgentBinding[]>([]);
const selectedAgentPrincipalId = ref(""),
    creatingAgentSession = ref(false);

// ── PLAN-0582 S2: the workbench owns the workspace layout ───────────────────────────────
// The file tree and the right dock (code / changes / monitor) moved into
// `WorkspaceWorkbench`; this page is now data assembly + dialogs + the routed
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

// PLAN-0507: the right-panel Monitor is the Chat default view (decision #4/#13).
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
 * BL-317 / D-198：溢出菜单的成员入口（**保留作兜底**，BL-317b 不改它的落点）。
 *
 * BL-317b 的新主入口是标题区的「头像堆叠 + 人数 + @N」→ `MobileMembersSheet`（独立高 sheet）。
 * 这里刻意仍走 aux tab：`e2e/mock/bl317-mobile-members.spec.ts` 覆盖了这条既有路径，
 * Lead 的验收口径要求它「跑通不改」——两个入口最终复用**同一个** `SessionParticipantsPanel`。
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
 * D26/D27：只有**已绑定且未禁用**的 agent 才能建会话 ——
 * 未绑定 → CP 403「not bound」；已禁用 → CP 409 `AGENT_PRINCIPAL_DISABLED`。
 * 把它们列出来等于把用户送进一个必然失败的点击。
 */
/** D27 + task-1366：none-bound / all-disabled / no-default 三态（旧实现把后者误判成 all-disabled）。 */
const agentUnavailableReason = ref<"" | "none-bound" | "all-disabled" | "no-default">("");

const agentUnavailableCopy = computed(() => {
    if (agentUnavailableReason.value === "all-disabled") return t("workspace.noEnabledAgent");
    if (agentUnavailableReason.value === "no-default") return t("workspace.noDefaultAgent");
    return t("workspace.noBoundAgent");
});
/**
 * task-928：CP 对「解析不出可用默认智能体」的 400 带一句**可操作**文案（改默认的端点与配置键）。
 * task-1126：首屏只保留中文可执行文案；CP 原文进折叠区，避免把英文与端点直接上屏。
 */
const agentSessionNotice = ref<ErrorPresentation | null>(null);
const providerSetupRequired = computed(() => {
    const code = agentSessionNotice.value?.code;
    return (
        code === "PROVIDER_REQUIRED" ||
        code === "PROVIDER_CONNECTION_AMBIGUOUS" ||
        code === "LLM_PROFILE_CONFLICT"
    );
});

const boundWorkspaceAgents = computed(() =>
    workspaceAgents.value.filter((agent) => agent.bound === true && agent.disabled !== true),
);

/** PLAN-0623：dock 参与者面板的「提及」→ composer 草稿（不发送）。 */
const chatPanelRef = ref<InstanceType<typeof ChatPanel> | null>(null);

function handleParticipantMention(name: string): void {
    chatPanelRef.value?.insertMention?.(name);
}

/**
 * D-1907 rev10：聊天列摘要行（`session-settings-summary`）= **会话配置页签的快捷开关**
 * （rev2：不再是面板本体/折叠态）。点一下在右栏容器里开 `pane:right:session-config:<sid>`，
 * 已开则聚焦、不重复开 —— 判定归 `WorkspaceWorkbench#openSessionConfigTab`（与右键「+」
 * 选同一项同一条路）。
 *
 * <p>事件名保留 `open-context-panel`：它是 ChatPanel/SessionSettingsPanel 的既有契约
 * （vitest 与真实 e2e 都按它钉），改名的收益只是好读，代价是一圈消费点漂移。</p>
 */
const workbenchRef = ref<InstanceType<typeof WorkspaceWorkbench> | null>(null);
const mobileChatSheetRef = ref<InstanceType<typeof MobileChatSheet> | null>(null);
/**
 * task-1372：右栏开关的状态只有 `WorkspaceWorkbench#dockOpen` 一个来源（`layout.dockCollapsed`），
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
 * task-1528：空会话没有默认智能体时，主按钮「添加智能体」落到右栏成员面板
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
 * task-1409（用户 2026-11-28 裁 (a)）：工作区 Agent 管理的唯一宿主是
 * `/workbench/{id}/members` 的合并成员列表（`WorkspaceAgentsPanel`），dock 的 `agents`
 * 页签已退役。桌面入口一律落到成员页；手机本来就由成员页承载，不再走对话框。
 */
function handleOpenAgentsPanel(): void {
    void router.push({
        name: "workspace-members",
        params: { workspaceId: workspaceId.value },
    });
}

const agentSessionActionLabel = computed(() =>
    boundWorkspaceAgents.value.length === 0
        ? t("workspace.openAgentManagement")
        : t("workspace.agentSessionChooseAction"),
);

function openAgentSessionRecovery(): void {
    if (boundWorkspaceAgents.value.length === 0) {
        showAgentSelection.value = false;
        handleOpenAgentsPanel();
        return;
    }
    showAgentSelection.value = true;
}

function openProviderDefaultsSettings(): void {
    void router.push(
        settingsDomainPath(auth.isAdmin ? "instance" : "user", "model-config"),
    );
}

const sessionId = computed(() => {
    if (!onSessionRoute.value) return null;
    // A session route should always carry the route id; the store id is only a
    // post-create hydration fallback and is never consulted by the workspace root.
    return routeSessionId.value || sessionStore.currentSessionId || null;
});

/** P1-2: the center header shows the session, never the workspace name again. */
const sessionTitle = computed(() => {
    const session = sessionStore.sessions.find((item) => item.id === sessionId.value);
    return session?.title ?? t("workspace.chatHeader");
});

const workspaceId = computed(() => routeWorkspaceId.value || auth.currentWorkspaceId || "");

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
        // task-846：不再把 CP 英文 detail 当 toast 主文案；本地化文案 + 稳定错误码。
        const message = causeErrorToastText(t, cause, t("workspace.loadFailed"));
        logger.error("Load workspace failed", cause);
        toast.error(message);
        return null;
    }
}

/**
 * task-116（方案 A UI 侧）：用某个主体建会话。默认值路径与手动选择路径共用这一份，
 * 否则 400 回退与工作区上下文恢复很快就会只修好一边。
 *
 * <p>`fallbackOnMissingDefault` 只在「拿默认值直接进」这条路上为 true：CP 用 400 表示
 * 「没有可用的默认值」，那不是故障而是**回退信号**；手动选择路径上的 400 仍按普通失败 toast，
 * 否则用户会以为再选一次就能成功。其它状态码（403/409/5xx）一律照旧 toast + 上下文恢复。</p>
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
        showAgentSelection.value = false;
        agentSessionNotice.value = null;
        await router.push(workspaceSessionPath(workspaceId.value, session.id));
        return { id: session.id, missingDefault: false };
    } catch (cause) {
        const status = cause instanceof ApiError ? cause.problem.status : undefined;
        if (fallbackOnMissingDefault && status === 400) {
            // 默认值失效（被取消/被禁用/尚无默认）⇒ 回到手动选择，不算失败。
            // task-928 / task-1126：用户首层需要「选智能体或去管理」这句可执行文案；
            // CP 原文（含端点）只作为技术详情保留，折叠态不渲染。
            const technicalDetail = problemDetailText(cause, "") || null;
            const missingDefault =
                /agentPrincipalId\s+is\s+required|no\s+usable\s+default\s+agent|no\s+default\s+agent/i.test(
                    technicalDetail ?? "",
                );
            agentSessionNotice.value = {
                copy: missingDefault
                    ? t("workspace.agentSessionMissingDefault")
                    : t("workspace.createSessionFailed"),
                code: cause instanceof ApiError ? (cause.problem.code ?? null) : null,
                technicalDetail,
            };
            logger.warn("Workspace default Agent rejected; falling back to the picker", cause);
            return { id: null, missingDefault: true };
        }
        const message = causeErrorToastText(t, cause, t("workspace.createSessionFailed"));
        logger.error("Create session failed", cause);
        toast.error(message);
        // PLAN-0608 (T1.5 / P0-2): a workspace-context rejection must be
        // recoverable, not a dead-end toast — send the user to the picker.
        const code = cause instanceof ApiError ? cause.problem.code : "";
        if (code === "WORKSPACE_CONTEXT_REQUIRED" || code === "WORKSPACE_CONTEXT_CONFLICT") {
            showAgentSelection.value = false;
            // BL-172: clear the tab context before going back to the picker. The router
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
    // task-1669：默认标记只认服务端列表（`isDefault`）。列表没有默认时不发空字符串请求 ——
    // CP 的 resolveOrNull 会合法地建出无 PRIMARY 的会话，这正是本卡要消掉的静默路径。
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

function openWorkspaceSession(targetSessionId: string): void {
    if (!workspaceId.value) return;
    void router.push(workspaceSessionPath(workspaceId.value, targetSessionId));
}

async function confirmCreateAgentSession() {
    // task-1366：选择 agent 不是建会话的强制路径 —— 空选择 = 先建空会话，稍后发消息/再选 TO。
    const result = await submitAgentSession(selectedAgentPrincipalId.value, false);
    return result.id;
}

watch(
    () => route.query.newChat,
    (request) => {
        if (request !== "1") return;
        void createSessionForWorkspace().finally(() => {
            void router.replace({ query: { ...route.query, newChat: undefined } });
        });
    },
    { immediate: true },
);

/**
 * D-1220 ②（task-365 B）：导入源对话框的入口从左栏「工作区」区头来（`?importSource=1`），
 * 页内工具栏不再放这个按钮。消费后抹掉参数，与 `?newChat=1` 同形。
 */
/**
 * `?create=1` 在**两个宿主**都要消费：无 tab 上下文时 `/workbench` 渲染 `WorkspacePicker`，
 * 有上下文时路由守卫把它重定向到 `/workbench/{id}`（query 原样带过来）
 * ⇒ 只在 Picker 里消费的话，「已经在工作区里点区头 +」会**点了没反应**（对话框根本不挂载）。
 */
watch(
    () => route.query.create,
    (request) => {
        if (request !== "1") return;
        showCreateDialog.value = true;
        void router.replace({ query: { ...route.query, create: undefined } });
    },
    { immediate: true },
);

watch(
    () => route.query.importSource,
    (request) => {
        if (request !== "1") return;
        showSourceImportDialog.value = true;
        void router.replace({ query: { ...route.query, importSource: undefined } });
    },
    { immediate: true },
);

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

// 移动端宿主都是 dock 的**替身**：一旦视口宽到能放 dock，就撤掉替身 —— 两个宿主同时活着时，
// 它们各自挂的 `SessionContextPanel` 会把 `session-settings-expanded` 变成 2 个节点。
//
// task-116 补漏：这条判据 2026-11-02 只覆盖了 agent 管理弹窗；`MobileChatSheet` 同样常挂在页面里
// （只按 `sessionId` gate，不看视口），而它的触发器是 `md:hidden` —— CSS 隐藏触发器不等于收回
// 已打开的内容。
//
// task-124（D-979 第二种假绿）：**收口拆成两层**，且顺序不能颠倒 ——
// ① **结构性互斥**是主判据：下面模板里三台替身（文件 / 改动·监控·成员 / 会话）都由
//    `v-if`/`isMobileNow` 决定**存不存在**，桌面视口下它们结构上不在 DOM 里 ⇒ 不依赖"记得写 watch"；
// ② **状态归位**是这个 watch 的唯一职责（下面几个 `= false`）：防止"回到移动视口后旧 sheet 又自己
//    弹开"。**它不再是防重复的主力**，删掉它不会产生重复（只会留下关着的旧状态）。
// 依赖核实（task-124，结构性改造前置）：`showMobileFiles`/`showMobileChanges` 只喂 `:open` 与
// `WorkspaceWorkbench :mobile-changes-open`/`:mobile-aux-tab`；两台 sheet 内**无我们写的** focus 归还、
// **无** `Teleport`、**无** `onMounted` 副作用（`grep` 见证据）⇒ 结构性移除不会破坏交互。
//
// task-56 更正上面那句的**适用范围**（别读成「抽屉没有焦点回位」）：回位是 **reka 原语提供的**
// （`dist/Dialog/DialogContentModal.js` 关闭时 `triggerElement.value?.focus()`），files/chat 两台
// 触发器常驻 ⇒ 默认行为就正确。但 changes/monitor 的入口在**溢出菜单**里、选中即卸载触发器
// ⇒ 默认回位落空到 `body`，故 `MobileChangesSheet` 需要显式 `@close-auto-focus` 把焦点还给常驻的
// `workspace-toolbar-more-mobile`。「我们的代码里没有显式 focus 归还」这半句在 task-56 之前成立，
// 现在只对 files/chat 成立。
watch(isMobileViewport, (mobile) => {
    if (mobile) return;
    showMobileFiles.value = false;
    showMobileChanges.value = false;
    mobileChatOpen.value = false;
});
</script>

<template>
    <!-- Empty state per PLAN-262 decision 11: only reachable when no active workspace.
       The create dialog is the sole creation entry (409 makes it purely defensive). -->
    <div
        v-if="!auth.workspace && !workspaceId"
        class="flex h-full flex-col items-center justify-center gap-4 p-6 text-center"
    >
        <div class="flex size-16 items-center justify-center rounded-2xl border border-dashed">
            <FolderTree class="size-7 text-muted-foreground" aria-hidden="true" />
        </div>
        <h2 class="text-lg font-semibold">{{ t("workspace.noWorkspaceTitle") }}</h2>
        <p class="max-w-sm text-sm text-muted-foreground">
            {{ t("workspace.noWorkspaceBody") }}
        </p>
        <!-- PLAN-0631 反馈②：低频可逆的「创建工作区」入口不配主按钮层级，中性 ghost。 -->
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
            task-1372（用户裁定）：右栏开合开关放在**页级顶栏**，两栏之上 —— 它不再随中栏宽度
            移动（旧形态挂在中栏第一行，右栏开合/侧栏折叠/窗口缩放都会改 x）。
            同一屏只有一颗 toggle 的结构性保证：本行 `v-if="onSessionRoute"`，
            而 `WorkspaceWorkbench` 容器页签行那颗是 `v-if="!onSessionRoute"` ⇒ 两者互斥。
            状态仍只有 `WorkspaceWorkbench#dockOpen` 一个来源（`defineExpose` 读同一份）。
            task-1437：移动壳（`isMobileViewport`）不渲染右栏开关 —— `WorkspaceWorkbench`
            在该形态渲染 `FileEditor` + sheets，右栏整列不存在；且壳层 `mobile-sidebar-toggle`
            是 `fixed right-3 top-3` 的 36px 按钮，与本按钮的顶右角直接重叠，真实指针点击
            落在导航键上（375×812 实测），aria 与图标都不会翻。移动端右栏的替身是
            `WorkspaceToolbar` 的 files/monitor/changes 三个 sheet 入口。
        -->
        <div
            v-if="onSessionRoute"
            data-testid="session-topbar"
            class="flex h-8 shrink-0 items-center gap-2 border-b bg-muted/5 pl-3 pr-0 text-xs text-muted-foreground"
        >
            <span
                data-testid="workspace-session-title"
                class="sr-only"
                :data-workspace-id="auth.workspace?.id"
                :data-role="auth.workspaceRole"
                :data-can-write="String(auth.canWriteWorkspace)"
                :title="sessionTitle"
                >{{ sessionTitle }}</span
            >
            <span
                v-if="!auth.canWriteWorkspace"
                data-testid="workspace-viewer-badge"
                class="rounded border border-amber-500/40 px-1.5 py-0.5 text-xs text-amber-700 dark:text-amber-300"
            >
                {{ t("workspace.viewerReadOnly") }}
            </span>
            <!-- task-1381：会话配置摘要从聊天列的独立横条并入这里（SessionSettingsPanel 用 Teleport 落进来）。 -->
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
        <WorkspaceSessionsIndex
            v-if="!onSessionRoute"
            :workspace-id="workspaceId"
            @open="openWorkspaceSession"
            @new="createSessionForWorkspace()"
        />
        <div v-else class="flex min-h-0 min-w-0 flex-1">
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
                        task-1372：会话身份行与右栏开合开关都已上移到页级 topbar
                        （`WorkspaceWorkbench` 的 `session-topbar`），本列不再渲染任何身份行。
                        **状态不在这里**：连接态/沙箱读数仍在底部状态栏（WorkspaceStatusBar）。
                    -->
                        <!-- PLAN-0622 D27：工作区没有「可用」agent 时必须说明**真实原因**，
                         不能一律说"尚未绑定"（用户会去重复绑定一个已经绑好的 agent）。 -->
                        <div
                            v-if="agentUnavailableReason"
                            class="mx-4 mt-3 flex flex-wrap items-center gap-2 rounded-md border border-amber-500/40 bg-amber-500/5 px-3 py-2 text-xs text-amber-700"
                            data-testid="workspace-agent-unavailable-hint"
                        >
                            <span>{{ agentUnavailableCopy }}</span>
                            <button
                                type="button"
                                class="rounded border border-amber-500/50 px-2 py-0.5"
                                data-testid="workspace-agent-unavailable-manage"
                                @click="handleOpenAgentsPanel"
                            >
                                {{ t("workspace.openAgentManagement") }}
                            </button>
                        </div>
                        <!-- task-928：CP 解析不出可用默认时的可操作文案（原样上屏，不改写）。 -->
                        <div
                            v-if="agentSessionNotice"
                            class="mx-4 mt-3 rounded-md border border-amber-500/40 bg-amber-500/5 px-3 py-2 text-xs text-amber-700"
                            data-testid="workspace-agent-session-notice"
                            role="alert"
                        >
                            <p>{{ agentSessionNotice.copy }}</p>
                            <button
                                type="button"
                                class="mt-2 rounded border border-amber-500/50 px-2 py-0.5"
                                data-testid="workspace-agent-session-action"
                                @click="openAgentSessionRecovery"
                            >
                                {{ agentSessionActionLabel }}
                            </button>
                            <button
                                v-if="providerSetupRequired"
                                type="button"
                                class="mt-2 ml-2 rounded border border-amber-500/50 px-2 py-0.5"
                                data-testid="workspace-agent-provider-settings"
                                @click="openProviderDefaultsSettings"
                            >
                                {{ t("workspace.openProviderSettings") }}
                            </button>
                            <Collapsible
                                v-if="agentSessionNotice.code || agentSessionNotice.technicalDetail"
                            >
                                <CollapsibleTrigger as-child>
                                    <button
                                        type="button"
                                        class="mt-2 block rounded text-xs text-muted-foreground underline underline-offset-2"
                                        data-testid="workspace-agent-session-detail-toggle"
                                    >
                                        {{ t("errors.technicalDetail") }}
                                    </button>
                                </CollapsibleTrigger>
                                <CollapsibleContent>
                                    <p
                                        v-if="agentSessionNotice.code"
                                        class="mt-1 text-xs text-muted-foreground"
                                    >
                                        {{ t("errors.errorCodeLabel") }}
                                        <code
                                            class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                                        >
                                            {{ agentSessionNotice.code }}
                                        </code>
                                    </p>
                                    <pre
                                        v-if="agentSessionNotice.technicalDetail"
                                        class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                                        data-testid="workspace-agent-session-detail-body"
                                    >
                                    {{ agentSessionNotice.technicalDetail }}</pre>
                                </CollapsibleContent>
                            </Collapsible>
                        </div>
                        <ChatPanel
                            v-if="sessionId"
                            ref="chatPanelRef"
                            :session-id="sessionId"
                            tool-mode="workspace"
                            :is-mobile="isMobileViewport"
                            :auto-focus-members="!isMobileViewport"
                            @open-context-panel="handleOpenContextPanel"
                            @open-members-panel="handleOpenMembersPanel"
                        />
                        <Empty
                            v-else
                            :data-testid="
                                onSessionRoute
                                    ? 'workspace-session-empty'
                                    : 'workspace-sessions-empty'
                            "
                            class="min-h-0 flex-1"
                        >
                            <EmptyHeader>
                                <EmptyMedia variant="icon">
                                    <LayoutGrid class="size-4" aria-hidden="true" />
                                </EmptyMedia>
                                <EmptyTitle>
                                    {{
                                        t(
                                            onSessionRoute
                                                ? "workspace.noSession"
                                                : "workspaceNav.sessionsIndex",
                                        )
                                    }}
                                </EmptyTitle>
                                <EmptyDescription v-if="!onSessionRoute">
                                    {{ t("workspacePicker.workbenchSubtitle") }}
                                </EmptyDescription>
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
        <WorkspaceSourceImportDialog
            :open="showSourceImportDialog"
            :workspace-id="workspaceId"
            @close="showSourceImportDialog = false"
            @completed="
                showSourceImportDialog = false;
                void ws.refreshTree();
            "
        />

        <!-- task-124：结构性互斥 —— 桌面视口下这台替身**根本不存在**（原先只靠 `md:hidden`
             藏触发器，已打开的内容仍会留在 DOM 里）。`showMobileFiles` 只作打开状态。 -->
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
                <!-- task-928：没有可选的已绑定主体时给明确空态（不是死路：右侧有打开管理入口）。 -->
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
                        @click="
                            showAgentSelection = false;
                            handleOpenAgentsPanel();
                        "
                    >
                        {{ t("workspace.openAgentManagement") }}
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
                    <!-- task-1366：TO 可选 —— 不选 agent 也能建会话并直接发消息。 -->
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

    <!-- PLAN-0384 T1.1: one creation entry for both the empty state and existing workspaces. -->
    <WorkspaceCreateDialog
        :open="showCreateDialog"
        @close="showCreateDialog = false"
        @created="handleWorkspaceCreated"
    />
</template>
