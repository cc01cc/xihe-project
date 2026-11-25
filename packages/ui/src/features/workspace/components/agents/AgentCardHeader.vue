<script setup lang="ts">
import { toRef } from "vue";
import { useI18n } from "vue-i18n";
import { formatDateTime } from "../../../../lib/dateFormat";
import type { WorkspaceAgentBinding } from "../../../../composables/api";
import type { WorkspaceAgentsPanelReactive } from "../../composables/useWorkspaceAgentsPanel";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../../components/ui/collapsible";

/** task-1098 tranche2：智能体卡片头部（从 WorkspaceAgentsPanel.vue 逐字外移）。 */
const props = defineProps<{
    panel: WorkspaceAgentsPanelReactive;
    agent: WorkspaceAgentBinding;
    workspaceId: string;
}>();
const { t } = useI18n();
const saving = toRef(props.panel, "saving");
const defaultAgentBusy = toRef(props.panel, "defaultAgentBusy");
const unbindConfirmationId = toRef(props.panel, "unbindConfirmationId");
const disableConfirmationId = toRef(props.panel, "disableConfirmationId");
const canManageWorkspaceAgents = toRef(props.panel, "canManageWorkspaceAgents");
const agentDefaultModel = props.panel.agentDefaultModel;
const canDisable = props.panel.canDisable;
const hookKinds = props.panel.hookKinds;
const hookActionClasses = props.panel.hookActionClasses;
const setDefaultAgent = props.panel.setDefaultAgent;
const clearDefaultAgent = props.panel.clearDefaultAgent;
const disableAgent = props.panel.disableAgent;
const bindExistingAgent = props.panel.bindExistingAgent;
const unbind = props.panel.unbind;
const openPrincipalDetail = props.panel.openPrincipalDetail;
const hookActionLabel = props.panel.hookActionLabel;
</script>

<template>
    <div class="flex items-start justify-between gap-3">
        <div class="min-w-0">
            <h4 class="truncate text-sm font-semibold">{{ agent.name }}</h4>
            <p class="mt-1 flex flex-wrap items-center gap-1.5">
                <!-- PLAN-0622 D26：未绑定的行必须显式标注，否则用户以为它已经能用。 -->
                <span
                    v-if="agent.bound === false"
                    class="rounded border border-amber-500/40 px-1.5 py-0.5 text-xs text-amber-600"
                    :data-testid="`agent-unbound-badge-${agent.principalId}`"
                >
                    {{ t("workspace.agentUnboundBadge") }}
                </span>
                <span
                    v-if="agent.disabled"
                    class="rounded border border-destructive/40 px-1.5 py-0.5 text-xs text-destructive"
                    :data-testid="`agent-disabled-badge-${agent.principalId}`"
                >
                    {{ t("workspace.agentDisabledBadge") }}
                </span>
                <!-- task-116：默认标记来自列表读面（isDefault），不是本地选中态。 -->
                <span
                    v-if="agent.isDefault === true"
                    class="rounded border border-primary/40 px-1.5 py-0.5 text-xs text-primary"
                    :data-testid="`workspace-agent-default-badge-${agent.principalId}`"
                >
                    {{ t("workspaceAgents.defaultBadge") }}
                </span>
            </p>
            <p
                v-if="agentDefaultModel(agent)"
                class="mt-1 text-xs text-muted-foreground"
                :data-testid="`agent-default-model-${agent.principalId}`"
            >
                {{ t("workspace.agentDefaultModelLabel") }}:
                {{ agentDefaultModel(agent) }}
            </p>
            <!-- task-1026 F24：首屏只留人话字段；裸 UUID / 模板 ID / 工作区 ID
 收进技术详情，避免每张卡重复同一个 workspaceId。 -->
            <Collapsible class="mt-1">
                <CollapsibleTrigger as-child>
                    <button
                        type="button"
                        class="rounded-md border px-2 py-0.5 text-xs"
                        :data-testid="`workspace-agent-tech-details-${agent.principalId}`"
                    >
                        {{ t("workspace.agentCardTechnicalDetails") }}
                    </button>
                </CollapsibleTrigger>
                <CollapsibleContent
                    :data-testid="`workspace-agent-tech-content-${agent.principalId}`"
                >
                    <dl class="mt-1 space-y-1 text-xs text-muted-foreground">
                        <div class="flex gap-1">
                            <dt>{{ t("workspace.agentPrincipalId") }}:</dt>
                            <dd class="break-all font-mono">
                                {{ agent.principalId }}
                            </dd>
                        </div>
                        <!-- PLAN-0625 M3：hook 订阅只读展示（null/无订阅 ⇒ 整行不渲染）。 -->
                        <div
                            v-if="hookKinds(agent).length > 0"
                            :data-testid="`agent-hooks-${agent.principalId}`"
                        >
                            {{ t("workspace.agentHooksLabel") }}:
                            {{ hookKinds(agent).join("、") }}
                            <template v-if="hookActionClasses(agent).length">
                                ·
                                {{ hookActionClasses(agent).map(hookActionLabel).join("、") }}
                            </template>
                        </div>
                        <div>
                            {{ agent.templateName ?? t("workspace.defaultAgentTemplate") }}
                            · {{ t("workspace.agentTemplateId") }}: {{ agent.templateId ?? "—" }} ·
                            {{ t("workspace.agentWorkspaceId") }}: {{ workspaceId }} ·
                            {{ formatDateTime(agent.createdAt) }}
                        </div>
                    </dl>
                </CollapsibleContent>
            </Collapsible>
        </div>
        <div class="flex shrink-0 flex-col items-end gap-1">
            <button
                type="button"
                class="rounded-md border px-2 py-1 text-xs"
                :data-testid="`workspace-agent-details-${agent.principalId}`"
                @click="openPrincipalDetail(agent)"
            >
                {{ t("agentPrincipalDetail.details") }}
            </button>
            <!-- task-116：默认智能体的唯一写入口就在行内；已有默认时给「取消」，
 否则给「设为默认」。无权限时保持可见但禁用，并写明原因（fail-closed）。
 task-949 / R77：未绑定行不能成为默认主体 ⇒ 整组默认动作只对已绑定行渲染。 -->
            <button
                v-if="agent.bound !== false && agent.isDefault === true"
                type="button"
                class="rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                :data-testid="`workspace-agent-default-clear-${agent.principalId}`"
                :disabled="
                    saving ||
                    canManageWorkspaceAgents !== true ||
                    defaultAgentBusy === agent.principalId
                "
                @click="clearDefaultAgent(agent)"
            >
                {{ t("workspaceAgents.clearDefault") }}
            </button>
            <button
                v-else-if="agent.bound !== false"
                type="button"
                class="rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                :data-testid="`workspace-agent-default-set-${agent.principalId}`"
                :disabled="
                    saving ||
                    canManageWorkspaceAgents !== true ||
                    defaultAgentBusy === agent.principalId
                "
                @click="setDefaultAgent(agent)"
            >
                {{ t("workspaceAgents.setDefault") }}
            </button>
            <p
                v-if="agent.bound !== false && canManageWorkspaceAgents !== true"
                class="max-w-[12rem] text-right text-xs text-muted-foreground"
                :data-testid="`workspace-agent-default-disabled-${agent.principalId}`"
            >
                {{ t("workspaceAgents.actionDisabled") }}
            </p>
            <!--
task-949 / R77：行状态与动作集合互斥 —— 已绑定行只给
「详情 / 默认 / 编辑上限 / 解绑 / 禁用」，绑定按钮只属于未绑定行。
              `bound === false` 是唯一可绑定状态；`undefined`（读面未透出）按已绑定处理，
              避免把已绑定主体再显示一次「绑定到此工作区」。
            -->
            <button
                v-if="agent.bound === false"
                type="button"
                class="rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                :data-testid="`agent-bind-row-${agent.principalId}`"
                :disabled="saving || canManageWorkspaceAgents !== true"
                @click="bindExistingAgent(agent)"
            >
                {{ t("workspace.bindAgent") }}
            </button>
            <button
                v-if="agent.bound !== false"
                type="button"
                class="rounded-md border px-2 py-1 text-xs"
                :data-testid="`workspace-agent-unbind-${agent.principalId}`"
                @click="unbind(agent)"
            >
                {{
                    unbindConfirmationId === agent.principalId
                        ? t("workspace.confirmAgentUnbind")
                        : t("workspace.unbindAgent")
                }}
            </button>
            <!-- PLAN-0622：禁用需二次确认；无权限/投影未就绪时**点击前**就禁用。 -->
            <button
                type="button"
                class="rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                :class="
                    disableConfirmationId === agent.principalId
                        ? 'text-destructive'
                        : 'text-muted-foreground hover:text-foreground'
                "
                :data-testid="`workspace-agent-disable-${agent.principalId}`"
                :disabled="saving || !canDisable() || agent.disabled === true"
                @click="disableAgent(agent)"
            >
                {{
                    disableConfirmationId === agent.principalId
                        ? t("workspace.confirmAgentDisable")
                        : t("workspace.disableAgent")
                }}
            </button>
            <p class="max-w-[12rem] text-right text-xs text-muted-foreground">
                {{ t("workspace.agentDisableConsequence") }}
            </p>
        </div>
    </div>
</template>
