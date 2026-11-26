<script setup lang="ts">
import { toRef } from "vue";
import { useI18n } from "vue-i18n";
import type { WorkspaceAgentBinding } from "../../../../composables/api";
import type { WorkspaceAgentsPanelReactive } from "../../composables/useWorkspaceAgentsPanel";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../../components/ui/collapsible";

/** task-1098 tranche2：从 WorkspaceAgentsPanel.vue 逐字外移；只经 panel 上下文取值。 */
const props = defineProps<{
    panel: WorkspaceAgentsPanelReactive;
    agent: WorkspaceAgentBinding;
    workspaceId: string;
}>();
const { t } = useI18n();
const saving = toRef(props.panel, "saving");
const mcpServers = toRef(props.panel, "mcpServers");
const mcpState = toRef(props.panel, "mcpState");
const mcpError = toRef(props.panel, "mcpError");
const canManageWorkspaceAgents = toRef(props.panel, "canManageWorkspaceAgents");
const startEditing = props.panel.startEditing;
const atomDisplayLabel = props.panel.atomDisplayLabel;
</script>

<template>
    <div class="space-y-1" data-testid="workspace-agent-cap">
        <!-- task-417 P1-6：标题明写这是快照；来源用 CP 自己的 capSource（D-1109），
         **不由数组长度猜语义** —— baseline 的空数组是「跟随角色基线」，不是「无工具权限」。 -->
        <div class="flex flex-wrap items-center gap-1.5">
            <span
                class="text-xs font-medium text-muted-foreground"
                data-testid="workspace-agent-cap-label"
            >
                {{ t("workspace.agentCapSnapshotLabel") }}
            </span>
            <span
                v-if="agent.capSource"
                class="rounded border px-1.5 py-0.5 text-xs text-muted-foreground"
                :data-testid="`workspace-agent-cap-source-${agent.principalId}`"
            >
                {{
                    agent.capSource === "baseline"
                        ? t("workspace.agentCapInherit")
                        : t("workspace.agentCapExplicit")
                }}
            </span>
        </div>
        <div class="flex flex-wrap items-center gap-1.5">
            <!--
                task-1133 要求 2（F24 残余）：能力徽标原来把一长串「动作 · 资源」平铺在首屏。
                首屏只留摘要「已冻结 N 项」，全量收进折叠区 —— 折叠态不渲染节点
                （reka `CollapsibleContent` 用 `Presence` 卸载），展开后逐项可读，不丢信息。
            -->
            <span
                class="rounded border px-1.5 py-0.5 text-xs text-muted-foreground"
                data-testid="workspace-agent-cap-summary"
            >
                {{
                    t("workspaceAgents.frozenCapSummary", {
                        count: agent.permissionsSnapshot.length,
                    })
                }}
            </span>
            <Collapsible v-if="agent.permissionsSnapshot.length > 0">
                <CollapsibleTrigger as-child>
                    <button
                        type="button"
                        class="text-xs underline underline-offset-2"
                        :data-testid="`workspace-agent-cap-toggle-${agent.principalId}`"
                    >
                        {{ t("workspaceAgents.frozenCapToggle") }}
                    </button>
                </CollapsibleTrigger>
                <CollapsibleContent>
                    <div class="mt-1 flex w-full flex-wrap gap-1.5">
                        <span
                            v-for="permission in agent.permissionsSnapshot"
                            :key="`${permission.actionClass}:${permission.resource ?? '*'}`"
                            class="rounded border px-1.5 py-0.5 text-xs text-muted-foreground"
                        >
                            {{ atomDisplayLabel(permission.actionClass) }} ·
                            {{ permission.resource ?? "*" }}
                        </span>
                    </div>
                </CollapsibleContent>
            </Collapsible>
            <span
                v-if="agent.permissionsSnapshot.length === 0 && agent.capSource !== 'baseline'"
                class="text-xs text-muted-foreground"
                data-testid="workspace-agent-cap-empty"
            >
                {{ t("workspace.noAgentCapabilities") }}
            </span>
        </div>
        <div class="flex flex-wrap gap-1.5">
            <!--
            task-959 / R38：MCP 是工作区级资源而不是主体的跨层属性，所以它出现在
            「本工作区」这一行；读面 = `GET /workspaces/{id}/mcp-config`（成员可读）。
            实体授权仍走权限原子的 `read × mcp:<serverId>`（D-1921 网关门）。
        -->
            <div
                class="flex w-full flex-wrap items-center gap-1.5 text-xs"
                data-testid="workspace-agent-mcp"
            >
                <span class="font-medium text-muted-foreground">
                    {{ t("workspace.agentMcpTitle") }}
                </span>
                <span v-if="mcpState === 'loading'" class="text-muted-foreground">
                    {{ t("workspace.agentMcpLoading") }}
                </span>
                <span v-else-if="mcpState === 'failed'" class="text-destructive">
                    {{ mcpError }}
                </span>
                <span
                    v-else-if="mcpServers.length === 0"
                    class="text-muted-foreground"
                    data-testid="workspace-agent-mcp-empty"
                >
                    {{ t("workspace.agentMcpEmpty") }}
                </span>
                <template v-else>
                    <span
                        v-for="server in mcpServers"
                        :key="server.name"
                        class="rounded border px-1.5 py-0.5 text-muted-foreground"
                        :data-testid="`workspace-agent-mcp-server-${server.name}`"
                    >
                        {{ server.name }}
                    </span>
                </template>
                <router-link
                    :to="{
                        name: 'workspace-settings',
                        params: { workspaceId: props.workspaceId },
                        query: { tab: 'mcp' },
                    }"
                    class="ml-auto text-xs underline"
                    data-testid="workspace-agent-mcp-manage"
                >
                    {{ t("workspace.agentMcpManage") }}
                </router-link>
            </div>
            <button
                type="button"
                class="ml-auto text-xs underline disabled:opacity-50"
                :data-testid="`workspace-agent-edit-cap-${agent.principalId}`"
                :disabled="saving || canManageWorkspaceAgents !== true"
                @click="startEditing(agent)"
            >
                {{ t("workspace.editAgentCap") }}
            </button>
        </div>
    </div>
</template>
