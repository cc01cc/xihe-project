<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useT, widenTranslate } from "@/i18n/useT";
import { FolderTree } from "@lucide/vue";
import { toast } from "vue-sonner";
import { useAuthStore } from "../../../stores/auth";
import { useSessionStore } from "../../../stores/session";
import { ApiError, api, type WorkspaceAgentBinding } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import {
    causeErrorToastText,
    problemDetailText,
    type ErrorPresentation,
} from "../../../lib/errorMessages";
import { clearTabWorkspace } from "../../../lib/workspaceContext";
import { workspacePath, workspaceSessionPath } from "../../../lib/routes";
import { requestNotesPanelForNextSession } from "../../scratchpad/lib/panelPreference";
import { useWorkspaceDocumentTitle } from "../composables/useWorkspaceDocumentTitle";
import { useWorkspaceNav } from "../composables/useWorkspaceNav";
import { settingsDomainPath } from "../../../lib/settingsIa";
import WorkspaceOverviewView from "./WorkspaceOverviewView.vue";
import WorkspaceAgentSessionNotices from "../components/WorkspaceAgentSessionNotices.vue";
import WorkspaceCreateDialog from "../components/WorkspaceCreateDialog.vue";
import WorkspaceSourceImportDialog from "../components/WorkspaceSourceImportDialog.vue";
import BaseModal from "../../../components/shared/BaseModal.vue";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";

/**
 * 工作区根页宿主。
 *
 * <p>层级固定为 `工作台 > 工作区 > 会话`：本页只承载工作区层级的概览与最近会话索引，
 * 不挂 `WorkspaceWorkbench`、工作台页签行或 dock 开关。具体会话正文只由
 * `/workbench/:workspaceId/session/:sessionId` 的 `SessionWorkspaceView` 渲染。</p>
 */
const route = useRoute(),
    router = useRouter(),
    auth = useAuthStore(),
    sessionStore = useSessionStore();
const t = useT();

const workspaceId = computed(() => {
    const value = route.params.workspaceId as string | undefined;
    return value && value !== "new" ? value : "";
});
const { workspaceName } = useWorkspaceNav(() => auth.currentWorkspaceId || "");
const workspaceTitle = computed(() =>
    workspaceId.value ? workspaceName.value : t("workspace.noWorkspaceTitle"),
);

const showCreateDialog = ref(false);
useWorkspaceDocumentTitle({ workspaceName: workspaceTitle });
const showSourceImportDialog = ref(false);
const showAgentSelection = ref(false);
const workspaceAgents = ref<WorkspaceAgentBinding[]>([]);
const selectedAgentPrincipalId = ref("");
const creatingAgentSession = ref(false);
const agentUnavailableReason = ref<"" | "none-bound" | "all-disabled" | "no-default">("");
const agentSessionNotice = ref<ErrorPresentation | null>(null);

const boundWorkspaceAgents = computed(() =>
    workspaceAgents.value.filter((agent) => agent.bound === true && agent.disabled !== true),
);
const agentUnavailableCopy = computed(() => {
    if (!auth.canWriteWorkspace) return t("workspace.viewerSessionRecovery");
    if (agentUnavailableReason.value === "all-disabled") return t("workspace.noEnabledAgent");
    if (agentUnavailableReason.value === "no-default") return t("workspace.noDefaultAgent");
    return t("workspace.noBoundAgent");
});
const agentUnavailableActionLabel = computed(() =>
    canManageAgentsFromWorkspace.value
        ? t("workspace.openAgentManagement")
        : t("workspace.returnToWorkspaceOverview"),
);
const showAgentUnavailableRecovery = computed(
    () => !auth.canWriteWorkspace || boundWorkspaceAgents.value.length === 0,
);
const showNoticeRecovery = computed(
    () => auth.canWriteWorkspace && boundWorkspaceAgents.value.length > 0,
);
const canManageAgentsFromWorkspace = computed(
    () => auth.canWriteWorkspace && auth.canManageWorkspace,
);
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
const agentSessionActionLabel = computed(() =>
    !auth.canWriteWorkspace
        ? t("workspace.returnToWorkspaceOverview")
        : boundWorkspaceAgents.value.length === 0 && canManageAgentsFromWorkspace.value
          ? t("workspace.openAgentManagement")
          : boundWorkspaceAgents.value.length === 0
            ? t("workspace.returnToWorkspaceOverview")
            : t("workspace.agentSessionChooseAction"),
);

let loadSequence = 0;

function openAgentManagement(): void {
    void router.push({
        name: "workspace-members",
        params: { workspaceId: workspaceId.value },
    });
}

function returnToWorkspaceOverview(): void {
    showAgentSelection.value = false;
    void router.push(workspacePath(workspaceId.value));
}

async function selectWorkspaceContext(): Promise<boolean> {
    const targetWorkspaceId = workspaceId.value;
    if (!targetWorkspaceId) return false;
    const sequence = ++loadSequence;
    try {
        await auth.selectWorkspace(targetWorkspaceId);
        if (sequence !== loadSequence) return false;
        void auth.ensureSelfPermissions();
        await sessionStore.loadSessions();
        if (sequence !== loadSequence) return false;
        sessionStore.clearCurrentSession();
        return true;
    } catch (cause) {
        if (sequence !== loadSequence) return false;
        const code = cause instanceof ApiError ? cause.problem.code : "";
        if (code === "WORKSPACE_FORBIDDEN" || code === "WORKSPACE_NOT_FOUND") {
            await router.replace({ name: "workbench-home" });
            return false;
        }
        toast.error(causeErrorToastText(widenTranslate(t), cause, t("workspace.loadFailed")));
        logger.error("Load workspace root failed", cause);
        return false;
    }
}

async function submitAgentSession(
    agentPrincipalId: string,
    fallbackOnMissingDefault: boolean,
): Promise<string | null> {
    if (!workspaceId.value || creatingAgentSession.value) return null;
    creatingAgentSession.value = true;
    try {
        const session = await sessionStore.createSession(agentPrincipalId);
        requestNotesPanelForNextSession();
        showAgentSelection.value = false;
        agentSessionNotice.value = null;
        await router.push(workspaceSessionPath(workspaceId.value, session.id));
        return session.id;
    } catch (cause) {
        const status = cause instanceof ApiError ? cause.problem.status : undefined;
        if (fallbackOnMissingDefault && status === 400) {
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
            return null;
        }
        toast.error(
            causeErrorToastText(widenTranslate(t), cause, t("workspace.createSessionFailed")),
        );
        logger.error("Create session failed", cause);
        const code = cause instanceof ApiError ? cause.problem.code : "";
        if (code === "WORKSPACE_CONTEXT_REQUIRED" || code === "WORKSPACE_CONTEXT_CONFLICT") {
            showAgentSelection.value = false;
            clearTabWorkspace();
            await router.push({ name: "workbench-home" });
        }
        return null;
    } finally {
        creatingAgentSession.value = false;
    }
}

async function createSessionForWorkspace(): Promise<string | null> {
    if (!workspaceId.value) return null;
    if (!auth.canWriteWorkspace) {
        agentUnavailableReason.value = "none-bound";
        showAgentSelection.value = false;
        return null;
    }
    try {
        await auth.selectWorkspace(workspaceId.value);
        workspaceAgents.value = await api.getWorkspaceAgents(workspaceId.value);
    } catch (cause) {
        toast.error(causeErrorToastText(widenTranslate(t), cause, t("workspace.agentsLoadFailed")));
        logger.error("Load Workspace Agents failed", cause);
        return null;
    }
    agentUnavailableReason.value = "";
    agentSessionNotice.value = null;
    const defaultAgent = boundWorkspaceAgents.value.find((agent) => agent.isDefault === true);
    if (!defaultAgent) {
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
    return submitAgentSession(defaultAgent.principalId, true);
}

function openWorkspaceSession(targetSessionId: string): void {
    if (!workspaceId.value) return;
    void router.push(workspaceSessionPath(workspaceId.value, targetSessionId));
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

function recoverAgentSession(): void {
    if (boundWorkspaceAgents.value.length > 0) {
        showAgentSelection.value = true;
        return;
    }
    if (canManageAgentsFromWorkspace.value) {
        showAgentSelection.value = false;
        openAgentManagement();
        return;
    }
    returnToWorkspaceOverview();
}

async function confirmCreateAgentSession(): Promise<void> {
    await submitAgentSession(selectedAgentPrincipalId.value, false);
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

onMounted(() => {
    void selectWorkspaceContext();
});
watch(workspaceId, () => {
    void selectWorkspaceContext();
});
</script>

<template>
    <div
        v-if="!auth.workspace && !workspaceId"
        class="flex h-full flex-col items-center justify-center gap-4 p-6 text-center"
    >
        <div class="flex size-16 items-center justify-center rounded-2xl border border-dashed">
            <FolderTree class="size-7 text-muted-foreground" aria-hidden="true" />
        </div>
        <h1 data-testid="workspace-root-title" class="text-lg font-semibold">
            {{ t("workspace.noWorkspaceTitle") }}
        </h1>
        <p class="max-w-sm text-sm text-muted-foreground">
            {{ t("workspace.noWorkspaceBody") }}
        </p>
        <button
            class="rounded border px-4 py-2 text-sm text-foreground transition-colors hover:bg-accent"
            @click="showCreateDialog = true"
        >
            {{ t("workspace.noWorkspaceCreate") }}
        </button>
        <p class="max-w-md border-t border-dashed pt-3 text-xs text-muted-foreground">
            {{ t("workspace.noWorkspaceFootnote") }}
        </p>
    </div>

    <div
        v-else
        data-testid="workspace-root-page"
        class="flex h-full min-w-0 flex-col overflow-y-auto"
    >
        <WorkspaceOverviewView
            @open-session="openWorkspaceSession"
            @new-session="createSessionForWorkspace()"
        >
            <!--
                通知必须跟新建会话动作同屏。若排在整页概览之后，1440×900 下 notice
                y=888–985、390×844 下 y=856–992，鼠标点击后首屏没有任何可见反馈
                （只有键盘聚焦把动作滚入视口）。放在概览头部下方的动作区后，
                provider-required 失败发生在用户按下按钮的位置，1440/390 均首屏可见。
            -->
            <template #primary-notice>
                <WorkspaceAgentSessionNotices
                    :notice="agentSessionNotice"
                    :unavailable-copy="agentUnavailableReason ? agentUnavailableCopy : ''"
                    :unavailable-action-label="agentUnavailableActionLabel"
                    :unavailable-action-visible="showAgentUnavailableRecovery"
                    :action-label="agentSessionActionLabel"
                    :recover-action-visible="showNoticeRecovery"
                    :provider-settings-label="t('workspace.openProviderSettings')"
                    :provider-settings-hint="providerNoticeMemberPath"
                    :can-manage-provider-connections="canManageProviderConnections"
                    :provider-member-hint="providerNoticeMemberHint"
                    :provider-my-settings-label="t('workspace.openMyModelSettings')"
                    :provider-request-admin-label="t('workspace.requestProviderAdminAction')"
                    :provider-request-admin-copied-label="t('workspace.providerNoticeCopied')"
                    :provider-view-access-label="t('workspace.providerNoticeViewRole')"
                    :provider-missing-connection-copy="
                        t('workspace.providerNoticeMissingConnection')
                    "
                    :provider-ambiguous-connection-copy="
                        t('workspace.providerNoticeAmbiguousConnection')
                    "
                    :provider-profile-conflict-copy="t('workspace.providerNoticeProfileConflict')"
                    :technical-detail-label="t('errors.technicalDetail')"
                    :error-code-label="t('errors.errorCodeLabel')"
                    @manage-agents="recoverAgentSession"
                    @recover="recoverAgentSession"
                    @open-provider-settings="openProviderDefaultsSettings"
                    @open-my-settings="openMemberSettings"
                    @view-my-access="openMyAccess"
                />
            </template>
        </WorkspaceOverviewView>

        <WorkspaceSourceImportDialog
            :open="showSourceImportDialog"
            :workspace-id="workspaceId"
            @close="showSourceImportDialog = false"
            @completed="showSourceImportDialog = false"
        />

        <BaseModal
            width="form"
            :show="showAgentSelection"
            :title="t('workspace.chooseAgentTitle')"
            @close="showAgentSelection = false"
        >
            <div class="space-y-4">
                <label for="workspace-root-agent-principal" class="block text-sm text-foreground">
                    {{ t("workspace.chooseAgentLabel") }}
                </label>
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
                        @click="recoverAgentSession"
                    >
                        {{ agentUnavailableActionLabel }}
                    </button>
                </div>
                <Select v-else v-model="selectedAgentPrincipalId">
                    <SelectTrigger
                        id="workspace-root-agent-principal"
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

    <WorkspaceCreateDialog
        :open="showCreateDialog"
        @close="showCreateDialog = false"
        @created="(id) => router.push(workspacePath(id))"
    />
</template>
