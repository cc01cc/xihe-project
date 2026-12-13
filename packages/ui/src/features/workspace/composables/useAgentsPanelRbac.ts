import { computed } from "vue";
import { useQueryClient } from "@tanstack/vue-query";
import { useT } from "@/i18n/useT";
import { logger } from "../../../lib/logger";
import { fetchPresetsFor, rbacQueryKeys } from "../../../composables/queries/rbacQueries";
import {
    ApiError,
    api,
    type AgentRoleBinding,
    type WorkspaceAgentBinding,
} from "../../../composables/api";
import { withErrorCode } from "../../../lib/errorMessages";
import type { AgentsPanelState } from "./agentsPanelState";

/**
 * 角色区块。
 * 技能绑定只读展示在成员卡；唯一写入入口是组织成员详情。
 */
export function useAgentsPanelRbac(opts: {
    workspaceId: () => string;
    state: AgentsPanelState;
    canManageWorkspaceAgents: () => boolean | null;
}) {
    const t = useT();
    const queryClient = useQueryClient();
    const {
        rbacPrincipalId,
        agentRoles,
        agentSkills,
        rbacState,
        rbacError,
        roleCandidates,
        selectedRoleId,
        rbacBusy,
        rbacActionError,
    } = opts.state;
    let rbacGeneration = 0;

    /** 绑定/解绑的可用性：沿用工作区 agent 管理原子；`null` = 能力投影未回（禁用但不谎报）。 */
    const canBindRbac = computed<boolean | null>(() => opts.canManageWorkspaceAgents());

    function roleChoiceLabel(): string {
        const role = roleCandidates.value.find(
            (candidate) => candidate.id === selectedRoleId.value,
        );
        return role ? role.displayName || role.name : t("workspace.agentRoleSelectPlaceholder");
    }

    /**
     * 展开/收起角色与技能只读区块（同一主体共用一个展开态）。技能绑定只读，
     * 因此这里只加载角色候选；技能写入在组织成员详情。
     */
    function toggleRbac(agent: WorkspaceAgentBinding) {
        if (rbacPrincipalId.value === agent.principalId) {
            rbacPrincipalId.value = null;
            return;
        }
        rbacPrincipalId.value = agent.principalId;
        void loadRbac(agent.principalId);
    }

    async function loadRbac(principalId: string) {
        const generation = ++rbacGeneration;
        rbacState.value = "loading";
        rbacError.value = "";
        rbacActionError.value = "";
        try {
            const [roles, skills] = await Promise.all([
                api.getAgentRoles(opts.workspaceId(), principalId),
                api.getAgentSkills(opts.workspaceId(), principalId),
            ]);
            if (generation !== rbacGeneration) return;
            agentRoles.value = roles;
            agentSkills.value = skills;
            rbacState.value = "ready";
            const presetsCatalog = await queryClient
                .query({
                    queryKey: rbacQueryKeys.presetsFor(opts.workspaceId()),
                    queryFn: () => fetchPresetsFor(opts.workspaceId()),
                })
                .catch((cause: unknown) => {
                    logger.warn("Workspace agent role catalog failed", cause);
                    return [];
                });
            if (generation !== rbacGeneration) return;
            // 只留原子可授予智能体主体的授权预设（过滤在消费侧做）。
            roleCandidates.value = presetsCatalog.filter(
                (role) => !role.atoms.some((atom) => atom.agentPrincipalForbidden),
            );
        } catch (cause) {
            if (generation !== rbacGeneration) return;
            rbacError.value = rbacErrorMessage(cause);
            rbacState.value = "failed";
        }
    }

    /**
     * 409 三类码给本地化文案；404 不当崩溃；其它码落通用文案。两类都附稳定错误码，
     * CP 的英文 detail 只进 logger（不回到用户面）。
     */
    function rbacErrorMessage(cause: unknown): string {
        logger.warn("Workspace agent RBAC error", cause);
        if (cause instanceof ApiError) {
            const code = cause.problem.code;
            if (code === "AGENT_PRINCIPAL_FORBIDDEN_ATOMS") {
                return withErrorCode(t("workspace.agentRoleForbiddenAtoms"), code);
            }
            switch (code) {
                case "ROLE_BINDING_EXCEEDS_CAP":
                    return withErrorCode(t("workspace.agentRoleExceedsCap"), code);
                case "ROLE_BINDING_EXISTS":
                    return withErrorCode(t("workspace.agentRoleBindingExists"), code);
                case "ROLE_BINDING_IMMUTABLE":
                    return withErrorCode(t("workspace.agentRoleBindingImmutable"), code);
                case "AGENT_PRINCIPAL_NOT_FOUND":
                case "SKILL_NOT_FOUND":
                case "ROLE_NOT_FOUND":
                    return withErrorCode(t("workspace.agentRbacNotFound"), code);
                default:
                    return withErrorCode(t("workspace.agentRbacFailed"), code);
            }
        }
        return t("workspace.agentRbacFailed");
    }

    async function bindSelectedRole(agent: WorkspaceAgentBinding) {
        if (!selectedRoleId.value || rbacBusy.value) return;
        rbacBusy.value = true;
        rbacActionError.value = "";
        try {
            await api.bindAgentRole(opts.workspaceId(), agent.principalId, selectedRoleId.value);
            selectedRoleId.value = "";
            await loadRbac(agent.principalId);
        } catch (cause) {
            rbacActionError.value = rbacErrorMessage(cause);
        } finally {
            rbacBusy.value = false;
        }
    }

    async function unbindRole(agent: WorkspaceAgentBinding, binding: AgentRoleBinding) {
        if (binding.isSystem || rbacBusy.value) return;
        rbacBusy.value = true;
        rbacActionError.value = "";
        try {
            await api.unbindAgentRole(opts.workspaceId(), agent.principalId, binding.bindingId);
            await loadRbac(agent.principalId);
        } catch (cause) {
            rbacActionError.value = rbacErrorMessage(cause);
        } finally {
            rbacBusy.value = false;
        }
    }

    return {
        canBindRbac,
        roleChoiceLabel,
        toggleRbac,
        loadRbac,
        rbacErrorMessage,
        bindSelectedRole,
        unbindRole,
    };
}
