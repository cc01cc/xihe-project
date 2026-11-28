<script setup lang="ts">
import { toRef } from "vue";
import { useI18n } from "vue-i18n";
import type { WorkspaceAgentBinding } from "../../../../composables/api";
import type { WorkspaceAgentsPanelReactive } from "../../composables/useWorkspaceAgentsPanel";
import { DisclosureChevron } from "../../../../components/ui/disclosure";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../../components/ui/select";

/** task-1098 tranche2：从 WorkspaceAgentsPanel.vue 逐字外移；只经 panel 上下文取值。 */
const props = defineProps<{ panel: WorkspaceAgentsPanelReactive; agent: WorkspaceAgentBinding }>();
const { t } = useI18n();
const rbacPrincipalId = toRef(props.panel, "rbacPrincipalId");
const agentSkills = toRef(props.panel, "agentSkills");
const rbacState = toRef(props.panel, "rbacState");
const skillCandidates = toRef(props.panel, "skillCandidates");
const selectedSkillId = toRef(props.panel, "selectedSkillId");
const rbacBusy = toRef(props.panel, "rbacBusy");
const capabilityState = toRef(props.panel, "capabilityState");
const canBindRbac = toRef(props.panel, "canBindRbac");
const skillChoiceLabel = props.panel.skillChoiceLabel;
const toggleRbac = props.panel.toggleRbac;
const bindSelectedSkill = props.panel.bindSelectedSkill;
const unbindSkill = props.panel.unbindSkill;
</script>

<template>
    <div class="border-t pt-3" data-testid="agent-skills-section">
        <div class="flex flex-wrap items-center gap-2">
            <button
                type="button"
                class="flex items-center gap-1 text-xs font-medium"
                :data-testid="`agent-skills-toggle-${agent.principalId}`"
                :aria-expanded="rbacPrincipalId === agent.principalId"
                @click="toggleRbac(agent)"
            >
                <DisclosureChevron :expanded="rbacPrincipalId === agent.principalId" />
                <span>{{ t("workspace.agentSkillsTitle") }}</span>
            </button>
            <span
                v-if="canBindRbac === false"
                class="rounded-full border px-1.5 py-0.5 text-xs text-muted-foreground"
            >
                {{ t("workspace.agentRbacReadonlyBadge") }}
            </span>
        </div>
        <div
            v-if="rbacPrincipalId === agent.principalId"
            class="mt-2 space-y-2"
            :data-testid="`agent-skills-panel-${agent.principalId}`"
        >
            <template v-if="rbacState === 'ready'">
                <p
                    v-if="agentSkills.length === 0"
                    class="rounded-md border border-dashed p-2 text-xs text-muted-foreground"
                    data-testid="agent-skills-empty"
                >
                    {{ t("workspace.agentSkillsEmpty") }}
                </p>
                <ul v-else class="space-y-1.5" data-testid="agent-skills-list">
                    <li
                        v-for="binding in agentSkills"
                        :key="binding.bindingId"
                        class="flex flex-wrap items-center gap-1.5 rounded-md border p-2 text-xs"
                        :data-testid="`agent-skill-item-${binding.bindingId}`"
                    >
                        <span class="text-xs font-medium">{{ binding.name }}</span>
                        <span
                            v-if="binding.scopeType"
                            class="rounded-full border px-1.5 py-0.5 text-xs"
                            :class="
                                binding.scopeType === 'workspace'
                                    ? 'bg-muted'
                                    : 'text-muted-foreground'
                            "
                            :title="binding.scopeName ?? undefined"
                            :data-testid="`agent-skill-scope-${binding.scopeType}`"
                        >
                            {{
                                t(
                                    binding.scopeType === "workspace"
                                        ? "workspace.agentSkillScopeWorkspace"
                                        : "workspace.agentSkillScopeInstance",
                                )
                            }}
                        </span>
                        <span
                            v-if="binding.sourceType"
                            class="rounded border px-1 py-0.5 text-xs text-muted-foreground"
                            :data-testid="`agent-skill-source-${binding.bindingId}`"
                            >{{
                                t(
                                    binding.sourceType === "workspace"
                                        ? "workspace.agentSkillSourceWorkspace"
                                        : "workspace.agentSkillSourceInstance",
                                )
                            }}</span
                        >
                        <span v-if="binding.sourceName" class="text-muted-foreground">{{
                            binding.sourceName
                        }}</span>
                        <span v-if="binding.tokenEstimate != null" class="text-muted-foreground">{{
                            t("workspace.agentSkillTokens", {
                                tokens: binding.tokenEstimate,
                            })
                        }}</span>
                        <button
                            type="button"
                            class="ml-auto rounded-md border px-2 py-0.5 text-xs disabled:opacity-50"
                            :disabled="rbacBusy || canBindRbac !== true"
                            :data-testid="`agent-skill-unbind-${binding.bindingId}`"
                            @click="unbindSkill(agent, binding)"
                        >
                            {{ t("workspace.agentRbacUnbind") }}
                        </button>
                    </li>
                </ul>
                <div v-if="canBindRbac === true" class="flex flex-wrap items-center gap-2">
                    <Select
                        :model-value="selectedSkillId"
                        @update:model-value="(value) => (selectedSkillId = String(value))"
                    >
                        <SelectTrigger
                            class="h-7 rounded-md border bg-background px-2 text-xs"
                            :data-testid="`agent-skill-select-${agent.principalId}`"
                        >
                            <SelectValue>{{ skillChoiceLabel() }}</SelectValue>
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem
                                v-for="skill in skillCandidates"
                                :key="skill.skillId"
                                :value="skill.skillId"
                            >
                                {{ skill.name }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                    <button
                        type="button"
                        class="rounded-md bg-primary px-2 py-1 text-xs text-primary-foreground disabled:opacity-50"
                        :disabled="rbacBusy || !selectedSkillId"
                        :data-testid="`agent-skill-bind-${agent.principalId}`"
                        @click="bindSelectedSkill(agent)"
                    >
                        {{ t("workspace.agentRbacBind") }}
                    </button>
                </div>
                <p v-else class="text-xs text-muted-foreground">
                    {{
                        canBindRbac === false
                            ? t("workspace.agentRbacReadonlyHint")
                            : capabilityState === "loading"
                              ? t("workspace.agentPermissionLoading")
                              : t("workspace.agentPermissionUnavailable")
                    }}
                </p>
            </template>
        </div>
    </div>
</template>
