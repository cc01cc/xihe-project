<script setup lang="ts">
import { useI18n } from "vue-i18n";
import type {
    AgentRoleBinding,
    AgentSkillBinding,
    WorkspaceAgentBinding,
} from "../../../../composables/api";
import type { WorkspaceAgentsPanelReactive } from "../../composables/useWorkspaceAgentsPanel";
import AgentCapSnapshotSection from "./AgentCapSnapshotSection.vue";
import AgentCapEditorSection from "./AgentCapEditorSection.vue";
import AgentMemoryPartitions from "./AgentMemoryPartitions.vue";
import AgentDelegatedSection from "./AgentDelegatedSection.vue";

interface SkillPanelState {
    state: "idle" | "loading" | "ready" | "failed";
    rows: AgentSkillBinding[];
    error: string;
}

defineProps<{
    panel: WorkspaceAgentsPanelReactive | null;
    agent: WorkspaceAgentBinding;
    workspaceId: string;
    roles?: AgentRoleBinding[];
    skills: SkillPanelState;
}>();

const { t } = useI18n();
</script>

<template>
    <div
        data-testid="ws-members-expanded-card"
        class="space-y-3 py-2 max-md:my-2 max-md:rounded-lg max-md:border max-md:p-3"
    >
        <template v-if="panel">
            <AgentCapSnapshotSection
                v-if="panel.editingPrincipalId !== agent.principalId"
                :panel="panel"
                :agent="agent"
                :workspace-id="workspaceId"
            />
            <AgentCapEditorSection v-else :panel="panel" :agent="agent" />
            <AgentMemoryPartitions :panel="panel" :agent="agent" :workspace-id="workspaceId" />
            <AgentDelegatedSection :panel="panel" :agent="agent" />
        </template>

        <!-- 主体维度：只读展示 + 纯链接（裁定丁：不引入深链协议）。 -->
        <div class="space-y-2 border-t pt-3 text-xs">
            <p class="font-medium">{{ t("workspace.agentRolesTitle") }}</p>
            <p v-if="!roles" class="text-muted-foreground">
                {{ t("workspace.agentRbacLoading") }}
            </p>
            <ul
                v-else
                class="flex flex-wrap gap-1.5"
                :data-testid="`agent-roles-readonly-${agent.principalId}`"
            >
                <li
                    v-for="binding in roles"
                    :key="binding.bindingId"
                    class="rounded border px-1.5 py-0.5"
                >
                    {{ binding.displayName || binding.name }}
                </li>
                <li v-if="roles.length === 0" class="text-muted-foreground">
                    {{ t("workspace.agentRolesEmpty") }}
                </li>
            </ul>

            <p class="font-medium" :data-testid="`agent-skills-label-${agent.principalId}`">
                {{ t("workspace.agentSkillsTitle") }}
            </p>
            <p v-if="skills.state === 'loading'" class="text-muted-foreground">
                {{ t("workspace.agentRbacLoading") }}
            </p>
            <p
                v-else-if="skills.state === 'failed'"
                class="text-destructive"
                :data-testid="`agent-skills-failed-${agent.principalId}`"
            >
                {{ skills.error }}
            </p>
            <ul
                v-else
                class="flex flex-wrap gap-1.5"
                :data-testid="`agent-skills-readonly-${agent.principalId}`"
            >
                <li
                    v-for="binding in skills.rows"
                    :key="binding.bindingId"
                    class="rounded border px-1.5 py-0.5"
                >
                    {{ binding.name }}
                </li>
                <li
                    v-if="skills.state === 'ready' && skills.rows.length === 0"
                    class="text-muted-foreground"
                >
                    {{ t("workspace.agentSkillsEmpty") }}
                </li>
            </ul>
            <!-- 技能绑定是主体级能力，统一在组织成员详情里编辑。 -->
            <p :data-testid="`agent-skills-edit-link-${agent.principalId}`">
                <router-link to="/members" class="text-primary underline">
                    {{ t("workspace.agentCandidatesCreateLink") }}
                </router-link>
            </p>
        </div>
    </div>
</template>
