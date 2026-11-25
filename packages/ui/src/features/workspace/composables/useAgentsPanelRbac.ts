import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { logger } from "../../../lib/logger";
import {
    ApiError,
    api,
    type AgentRoleBinding,
    type AgentSkillBinding,
    type WorkspaceAgentBinding,
} from "../../../composables/api";
import { withErrorCode } from "../../../lib/errorMessages";
import { selectSkillCandidates } from "../components/agentSkillCandidates";
import type { AgentsPanelState } from "./agentsPanelState";

/**
 * PLAN-0667 M3：角色 / 技能区块（task-1098 tranche2 外移）。
 */
export function useAgentsPanelRbac(opts: {
    workspaceId: () => string;
    state: AgentsPanelState;
    canManageWorkspaceAgents: () => boolean | null;
}) {
    const { t } = useI18n();
    const {
        rbacPrincipalId,
        agentRoles,
        agentSkills,
        rbacState,
        rbacError,
        roleCandidates,
        skillCandidates,
        selectedRoleId,
        selectedSkillId,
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

    function skillChoiceLabel(): string {
        const skill = skillCandidates.value.find(
            (candidate) => candidate.skillId === selectedSkillId.value,
        );
        return skill ? skill.name : t("workspace.agentSkillSelectPlaceholder");
    }

    /**
     * 展开/收起角色与技能区块（同一主体共用一个展开态）。展开时并行加载绑定列表与候选清单；
     * 候选加载失败不阻塞列表展示（只是绑定入口禁用）。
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
            const [presetsCatalog, instanceSkillsCatalog, workspaceSkillsCatalog] =
                await Promise.allSettled([
                    api.listPresets(opts.workspaceId()),
                    api.getSkills(),
                    api.getWorkspaceSkills(opts.workspaceId()),
                ]);
            if (generation !== rbacGeneration) return;
            // task-471（436 切片 A）：只留原子可授予智能体主体的授权预设（过滤在消费侧做）。
            roleCandidates.value =
                presetsCatalog.status === "fulfilled"
                    ? presetsCatalog.value.filter(
                          (role) => !role.atoms.some((atom) => atom.agentPrincipalForbidden),
                      )
                    : [];
            const definitions = [
                ...(instanceSkillsCatalog.status === "fulfilled"
                    ? instanceSkillsCatalog.value
                    : []),
                ...(workspaceSkillsCatalog.status === "fulfilled"
                    ? workspaceSkillsCatalog.value
                    : []),
            ];
            skillCandidates.value = selectSkillCandidates(definitions, {
                scopeType: "workspace",
                scopeId: opts.workspaceId(),
            });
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

    async function bindSelectedSkill(agent: WorkspaceAgentBinding) {
        if (!selectedSkillId.value || rbacBusy.value) return;
        rbacBusy.value = true;
        rbacActionError.value = "";
        try {
            await api.bindAgentSkill(opts.workspaceId(), agent.principalId, selectedSkillId.value);
            selectedSkillId.value = "";
            await loadRbac(agent.principalId);
        } catch (cause) {
            rbacActionError.value = rbacErrorMessage(cause);
        } finally {
            rbacBusy.value = false;
        }
    }

    async function unbindSkill(agent: WorkspaceAgentBinding, binding: AgentSkillBinding) {
        if (rbacBusy.value) return;
        rbacBusy.value = true;
        rbacActionError.value = "";
        try {
            await api.unbindAgentSkill(opts.workspaceId(), agent.principalId, binding.bindingId);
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
        skillChoiceLabel,
        toggleRbac,
        loadRbac,
        rbacErrorMessage,
        bindSelectedRole,
        unbindRole,
        bindSelectedSkill,
        unbindSkill,
    };
}
