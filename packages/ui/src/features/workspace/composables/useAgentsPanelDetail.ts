import { computed } from "vue";
import type { WorkspaceAgentBinding } from "../../../composables/api";
import type { AgentPrincipalDetail } from "../../../components/settings/AgentPrincipalDetailDrawer.vue";
import type { AgentsPanelState } from "./agentsPanelState";

/**
 * 主体详情抽屉（task-191 / task-972）（task-1098 tranche2 外移）。
 *
 * <p>组织成员投影直接携带 `origin`；详情抽屉不再探测第二个列表，也不按来源切换写门。</p>
 */
export function useAgentsPanelDetail(opts: { state: AgentsPanelState }) {
    const { agents, principalDetailTarget, principalDetailOpen } = opts.state;

    const principalDetail = computed<AgentPrincipalDetail | null>(() => {
        const agent = principalDetailTarget.value;
        if (!agent) return null;
        return {
            principalId: agent.principalId,
            name: agent.name,
            origin: agent.origin,
            templateName: agent.templateName,
            createdAt: agent.createdAt,
            disabled: agent.disabled,
            defaultModelProvider: agent.defaultModelProvider ?? null,
            defaultModelName: agent.defaultModelName ?? null,
            allowedModels: agent.allowedModels ?? null,
            hooks: agent.hooks ?? null,
            contextPolicy: agent.contextPolicy ?? null,
            delegationPolicy: null,
            systemPrompt: agent.systemPrompt ?? null,
        };
    });

    async function openPrincipalDetail(agent: WorkspaceAgentBinding): Promise<void> {
        principalDetailTarget.value = agent;
        principalDetailOpen.value = true;
    }

    function onPrincipalDetailChanged(
        patch: Partial<AgentPrincipalDetail> & { principalId: string },
    ) {
        const index = agents.value.findIndex((item) => item.principalId === patch.principalId);
        if (index < 0) return;
        // hooks/contextPolicy 的行类型是窄化的文档形状，而抽屉按宽 Record 回传。
        const merge = (row: WorkspaceAgentBinding): WorkspaceAgentBinding => ({
            ...row,
            ...patch,
            hooks:
                patch.hooks === undefined
                    ? row.hooks
                    : (patch.hooks as WorkspaceAgentBinding["hooks"]),
            contextPolicy:
                patch.contextPolicy === undefined
                    ? row.contextPolicy
                    : (patch.contextPolicy as WorkspaceAgentBinding["contextPolicy"]),
        });
        agents.value[index] = merge(agents.value[index]!);
        if (principalDetailTarget.value?.principalId === patch.principalId) {
            principalDetailTarget.value = merge(principalDetailTarget.value);
        }
    }

    return {
        principalDetail,
        openPrincipalDetail,
        onPrincipalDetailChanged,
    };
}
