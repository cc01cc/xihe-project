<script setup lang="ts">
import { toRef } from "vue";
import { useI18n } from "vue-i18n";
import type { WorkspaceAgentBinding } from "../../../../composables/api";
import type { WorkspaceAgentsPanelReactive } from "../../composables/useWorkspaceAgentsPanel";
import { DisclosureChevron } from "../../../../components/ui/disclosure";
import { shortId } from "../../../../lib/shortId";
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
const agentRoles = toRef(props.panel, "agentRoles");
const rbacState = toRef(props.panel, "rbacState");
const rbacError = toRef(props.panel, "rbacError");
const roleCandidates = toRef(props.panel, "roleCandidates");
const selectedRoleId = toRef(props.panel, "selectedRoleId");
const rbacBusy = toRef(props.panel, "rbacBusy");
const rbacActionError = toRef(props.panel, "rbacActionError");
const capabilityState = toRef(props.panel, "capabilityState");
const canBindRbac = toRef(props.panel, "canBindRbac");
const roleChoiceLabel = props.panel.roleChoiceLabel;
const toggleRbac = props.panel.toggleRbac;
const loadRbac = props.panel.loadRbac;
const bindSelectedRole = props.panel.bindSelectedRole;
const unbindRole = props.panel.unbindRole;
</script>

<template>
    <div class="border-t pt-3" data-testid="agent-roles-section">
        <div class="flex flex-wrap items-center gap-2">
            <button
                type="button"
                class="flex items-center gap-1 text-xs font-medium"
                :data-testid="`agent-roles-toggle-${agent.principalId}`"
                :aria-expanded="rbacPrincipalId === agent.principalId"
                :aria-controls="`agent-roles-panel-${agent.principalId}`"
                @click="toggleRbac(agent)"
            >
                <DisclosureChevron :expanded="rbacPrincipalId === agent.principalId" />
                <span>{{ t("workspace.agentRolesTitle") }}</span>
            </button>
            <span
                v-if="canBindRbac !== true"
                class="rounded-full border px-1.5 py-0.5 text-xs text-muted-foreground"
            >
                {{
                    canBindRbac === false
                        ? t("workspace.agentRbacReadonlyBadge")
                        : capabilityState === "loading"
                          ? t("workspace.agentPermissionLoading")
                          : t("workspace.agentPermissionUnavailable")
                }}
            </span>
        </div>
        <div
            v-if="rbacPrincipalId === agent.principalId"
            :id="`agent-roles-panel-${agent.principalId}`"
            class="mt-2 space-y-2"
            :data-testid="`agent-roles-panel-${agent.principalId}`"
        >
            <p
                v-if="rbacState === 'loading'"
                role="status"
                class="text-xs text-muted-foreground"
                data-testid="agent-rbac-loading"
            >
                {{ t("workspace.agentRbacLoading") }}
            </p>
            <div
                v-else-if="rbacState === 'failed'"
                class="space-y-1"
                data-testid="agent-rbac-failed"
            >
                <p role="alert" class="text-xs text-destructive">{{ rbacError }}</p>
                <button
                    type="button"
                    class="rounded-md border px-2 py-1 text-xs"
                    data-testid="agent-rbac-retry"
                    @click="loadRbac(agent.principalId)"
                >
                    {{ t("workspace.agentRbacRetry") }}
                </button>
            </div>
            <template v-else>
                <p
                    v-if="agentRoles.length === 0"
                    class="rounded-md border border-dashed p-2 text-xs text-muted-foreground"
                    data-testid="agent-roles-empty"
                >
                    {{ t("workspace.agentRolesEmpty") }}
                </p>
                <ul v-else class="space-y-1.5" data-testid="agent-roles-list">
                    <li
                        v-for="binding in agentRoles"
                        :key="binding.bindingId"
                        class="rounded-md border p-2"
                        :data-testid="`agent-role-item-${binding.bindingId}`"
                    >
                        <div class="flex flex-wrap items-center gap-1.5 text-xs">
                            <span class="text-xs font-medium">{{
                                binding.displayName || binding.name
                            }}</span>
                            <span
                                v-if="binding.scopeName || binding.scopeType"
                                class="rounded-full border px-1.5 py-0.5 text-muted-foreground"
                                :data-testid="`agent-role-scope-${binding.bindingId}`"
                            >
                                {{ binding.scopeName || binding.scopeType }}
                            </span>
                            <span
                                v-if="binding.isSystem"
                                class="rounded-full border px-1.5 py-0.5 text-muted-foreground"
                                :data-testid="`agent-role-system-${binding.bindingId}`"
                            >
                                {{ t("workspace.agentRoleSystemBadge") }}
                            </span>
                            <button
                                v-if="!binding.isSystem"
                                type="button"
                                class="ml-auto rounded-md border px-2 py-0.5 text-xs disabled:opacity-50"
                                :disabled="rbacBusy || canBindRbac !== true"
                                :data-testid="`agent-role-unbind-${binding.bindingId}`"
                                @click="unbindRole(agent, binding)"
                            >
                                {{ t("workspace.agentRbacUnbind") }}
                            </button>
                        </div>
                        <p
                            v-if="binding.atomSummary.length > 0"
                            class="mt-1 text-xs text-muted-foreground"
                            :data-testid="`agent-role-atoms-${binding.bindingId}`"
                        >
                            {{
                                t("workspace.agentRoleAtomsSummary", {
                                    atoms: binding.atomSummary.join(" · "),
                                    count: binding.atomCount,
                                })
                            }}
                        </p>
                        <p
                            v-if="binding.grantedBy"
                            class="mt-0.5 text-xs text-muted-foreground"
                            :data-testid="`agent-role-granted-by-${binding.bindingId}`"
                        >
                            {{
                                t("workspace.agentRoleGrantedBy", {
                                    id: shortId(binding.grantedBy),
                                })
                            }}
                        </p>
                    </li>
                </ul>
                <p
                    class="mt-1 text-xs text-muted-foreground"
                    :data-testid="`agent-role-cap-hint-${agent.principalId}`"
                >
                    {{ t("workspace.agentRoleCapHint") }}
                </p>
                <div v-if="canBindRbac === true" class="flex flex-wrap items-center gap-2">
                    <Select
                        :model-value="selectedRoleId"
                        @update:model-value="(value) => (selectedRoleId = String(value))"
                    >
                        <SelectTrigger
                            class="h-7 rounded-md border bg-background px-2 text-xs"
                            :data-testid="`agent-role-select-${agent.principalId}`"
                        >
                            <SelectValue>{{ roleChoiceLabel() }}</SelectValue>
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem
                                v-for="role in roleCandidates"
                                :key="role.id"
                                :value="role.id"
                            >
                                {{ role.displayName || role.name }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                    <button
                        type="button"
                        class="rounded-md bg-primary px-2 py-1 text-xs text-primary-foreground disabled:opacity-50"
                        :disabled="rbacBusy || !selectedRoleId"
                        :data-testid="`agent-role-bind-${agent.principalId}`"
                        @click="bindSelectedRole(agent)"
                    >
                        {{ t("workspace.agentRbacBind") }}
                    </button>
                </div>
                <p
                    v-else
                    class="text-xs text-muted-foreground"
                    data-testid="agent-rbac-readonly-hint"
                >
                    {{
                        canBindRbac === false
                            ? t("workspace.agentRbacReadonlyHint")
                            : capabilityState === "loading"
                              ? t("workspace.agentPermissionLoading")
                              : t("workspace.agentPermissionUnavailable")
                    }}
                </p>
                <p
                    v-if="rbacActionError"
                    role="alert"
                    class="text-xs text-destructive"
                    data-testid="agent-rbac-action-error"
                >
                    {{ rbacActionError }}
                </p>
            </template>
        </div>
    </div>
</template>
