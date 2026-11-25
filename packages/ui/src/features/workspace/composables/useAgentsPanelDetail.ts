import { computed } from "vue";
import { logger } from "../../../lib/logger";
import { listInstanceAgents } from "../../../services/instanceResources";
import type { WorkspaceAgentBinding } from "../../../composables/api";
import type { AgentPrincipalDetail } from "../../../components/settings/AgentPrincipalDetailDrawer.vue";
import type { AgentsPanelState } from "./agentsPanelState";

/**
 * 主体详情抽屉（task-191 / task-972）（task-1098 tranche2 外移）。
 *
 * <p>列表投影不带 `ownership`，而抽屉写门必须按主体所有权分流 ⇒ 用实例主体读面的 id 集合补齐。</p>
 */
export function useAgentsPanelDetail(opts: { state: AgentsPanelState }) {
    const { agents, principalDetailTarget, principalDetailOpen, instancePrincipalIds } = opts.state;
    let instancePrincipalsPromise: Promise<void> | null = null;
    let instancePrincipalsLoaded = false;

    async function loadInstancePrincipalIds(): Promise<void> {
        if (instancePrincipalsLoaded) return;
        if (instancePrincipalsPromise) return instancePrincipalsPromise;
        instancePrincipalsPromise = listInstanceAgents()
            .then(({ agents: instanceAgents }) => {
                instancePrincipalIds.value = new Set(
                    instanceAgents.map((agent) => agent.id).filter((id) => id !== ""),
                );
                instancePrincipalsLoaded = true;
            })
            .catch((cause) => {
                // 读面不可用时不把「未知」当成 USER；下一次打开抽屉会重试。
                logger.warn("[agents] instance principal ownership probe failed", cause);
            })
            .finally(() => {
                instancePrincipalsPromise = null;
            });
        return instancePrincipalsPromise;
    }

    const principalDetail = computed<AgentPrincipalDetail | null>(() => {
        const agent = principalDetailTarget.value;
        if (!agent) return null;
        return {
            principalId: agent.principalId,
            name: agent.name,
            ownership: instancePrincipalIds.value.has(agent.principalId) ? "INSTANCE" : "USER",
            templateName: agent.templateName,
            createdAt: agent.createdAt,
            disabled: agent.disabled,
            defaultModelProvider: agent.defaultModelProvider ?? null,
            defaultModelName: agent.defaultModelName ?? null,
            allowedModels: agent.allowedModels ?? null,
            hooks: agent.hooks ?? null,
            contextPolicy: agent.contextPolicy ?? null,
            delegationPolicy: null,
        };
    });

    async function openPrincipalDetail(agent: WorkspaceAgentBinding): Promise<void> {
        // 所有权探针必须在打开前落地：抽屉的 saveHooks 在读 ownership 时就选门。
        await loadInstancePrincipalIds();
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
        loadInstancePrincipalIds,
        principalDetail,
        openPrincipalDetail,
        onPrincipalDetailChanged,
    };
}
