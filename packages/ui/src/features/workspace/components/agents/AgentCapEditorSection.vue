<script setup lang="ts">
import { computed, ref, toRef } from "vue";
import { useT } from "@/i18n/useT";
import type { WorkspaceAgentBinding } from "../../../../composables/api";
import type { WorkspaceAgentsPanelReactive } from "../../composables/useWorkspaceAgentsPanel";
import { validateField } from "../../../../lib/formValidation";
import { shortId } from "../../../../lib/shortId";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../../components/ui/select";

/** 权限编辑区：状态与动作全部由 `panel` 注入，本组件不自持数据源。 */
const props = defineProps<{ panel: WorkspaceAgentsPanelReactive; agent: WorkspaceAgentBinding }>();
const t = useT();
const saving = toRef(props.panel, "saving");
const editingPrincipalId = toRef(props.panel, "editingPrincipalId");
const effectiveCap = toRef(props.panel, "effectiveCap");
const effectiveCapLoading = toRef(props.panel, "effectiveCapLoading");
const effectiveCapError = toRef(props.panel, "effectiveCapError");
const capMode = toRef(props.panel, "capMode");
const roleCandidates = toRef(props.panel, "roleCandidates");
const mcpServers = toRef(props.panel, "mcpServers");
const mcpState = toRef(props.panel, "mcpState");
const mcpError = toRef(props.panel, "mcpError");
const selectedPresetId = toRef(props.panel, "selectedPresetId");
const presetImportMessage = toRef(props.panel, "presetImportMessage");
const capabilityState = toRef(props.panel, "capabilityState");
const canManageWorkspaceAgents = toRef(props.panel, "canManageWorkspaceAgents");
const effectiveCapProvenanceChips = toRef(props.panel, "effectiveCapProvenanceChips");
const effectiveCapProvenanceLabelled = toRef(props.panel, "effectiveCapProvenanceLabelled");
const capExceedsActorError = toRef(props.panel, "capExceedsActorError");
const hasMcpGrant = props.panel.hasMcpGrant;
const toggleMcpGrant = props.panel.toggleMcpGrant;
const importPresetAtoms = props.panel.importPresetAtoms;
const hasPermission = props.panel.hasPermission;
const permissionResource = props.panel.permissionResource;
const togglePermission = props.panel.togglePermission;
const setPermissionResource = props.panel.setPermissionResource;
const saveCap = props.panel.saveCap;
const atomDisplayLabel = props.panel.atomDisplayLabel;
/**
 * 权限模式是两个 radio 拼成的必选枚举（inherit / explicit）：走通用 `select.required`。
 * 取值域由 CP 契约锁定，共享表只判「有没有选」。
 */
const tried = ref(false);
const capModeValidation = computed(() =>
    validateField("select.required", capMode.value, { touched: tried.value }),
);
const actionClasses = ["read", "write", "delete", "exec", "network", "credential"] as const;

/** 保存入口：置位 tried 后交给 panel，非法值挡在提交前。 */
function saveCapChecked(): void {
    tried.value = true;
    if (capModeValidation.value.submitDisabled) return;
    saveCap(props.agent);
}
</script>

<template>
    <div class="space-y-2 border-t pt-3">
        <!-- **当前生效权限（实时）**。与列表的冻结上限快照并存、
         各自标注，不互相覆盖：实时值来自 resolveCapFor，不是快照。
         打开编辑区读一次；失败显式呈现，不静默回落到快照。 -->
        <div class="space-y-1" data-testid="workspace-agent-effective-cap">
            <div class="flex flex-wrap items-center gap-1.5">
                <span class="text-xs font-medium" data-testid="workspace-agent-effective-cap-label">
                    {{ t("workspace.agentEffectiveCapLabel") }}
                </span>
                <span
                    v-if="effectiveCap"
                    class="rounded border px-1.5 py-0.5 text-xs text-muted-foreground"
                    :data-testid="`workspace-agent-effective-cap-binding-${agent.principalId}`"
                >
                    {{
                        effectiveCap.capSource.binding === "binding-snapshot"
                            ? t("workspace.agentEffectiveCapBindingSnapshot")
                            : t("workspace.agentEffectiveCapBindingRole")
                    }}
                </span>
                <span
                    v-if="effectiveCap"
                    class="rounded border px-1.5 py-0.5 text-xs text-muted-foreground"
                    :data-testid="`workspace-agent-effective-cap-bound-${agent.principalId}`"
                >
                    {{
                        effectiveCap.bound
                            ? t("workspace.agentEffectiveCapBound")
                            : t("workspace.agentEffectiveCapUnbound")
                    }}
                </span>
            </div>
            <p
                class="text-xs text-muted-foreground"
                data-testid="workspace-agent-effective-cap-hint"
            >
                {{ t("workspace.agentEffectiveCapHint") }}
            </p>
            <p
                v-if="effectiveCapLoading"
                role="status"
                class="text-xs text-muted-foreground"
                data-testid="workspace-agent-effective-cap-loading"
            >
                {{ t("workspace.agentEffectiveCapLoading") }}
            </p>
            <p
                v-else-if="effectiveCapError"
                role="alert"
                class="text-xs text-destructive"
                data-testid="workspace-agent-effective-cap-error"
            >
                {{ effectiveCapError }}
            </p>
            <template v-else-if="effectiveCap">
                <div
                    class="flex flex-wrap gap-1.5"
                    data-testid="workspace-agent-effective-cap-atoms"
                >
                    <span
                        v-for="permission in effectiveCap.effectiveCap"
                        :key="`${permission.actionClass}:${permission.resource ?? '*'}`"
                        class="rounded border px-1.5 py-0.5 text-xs"
                    >
                        {{ atomDisplayLabel(permission.actionClass) }} ·
                        {{ permission.resource ?? "*" }}
                    </span>
                    <span
                        v-if="effectiveCap.effectiveCap.length === 0"
                        class="text-xs text-muted-foreground"
                        data-testid="workspace-agent-effective-cap-empty"
                    >
                        {{ t("workspace.agentEffectiveCapEmpty") }}
                    </span>
                </div>
                <!-- provenance：命中来源的 grant 行 id（不是原子名）。计数 + 逐个 id 都给，
                 因为「哪几行授权造成了这个结果」正是本面相对快照的新信息。 -->
                <p
                    class="text-xs text-muted-foreground"
                    data-testid="workspace-agent-effective-cap-provenance"
                >
                    {{ t("workspace.agentEffectiveCapProvenancePrincipal") }}
                    {{ effectiveCap.provenance.principalGrantIds.length }} ·
                    {{ t("workspace.agentEffectiveCapProvenanceBinding") }}
                    {{ effectiveCap.provenance.bindingGrantIds.length }} ·
                    {{
                        t(
                            "workspace.agentEffectiveCapProvenanceLabelled",
                            effectiveCapProvenanceLabelled,
                        )
                    }}
                </p>
                <div
                    class="flex flex-wrap gap-1"
                    data-testid="workspace-agent-effective-cap-provenance-ids"
                >
                    <code
                        v-for="chip in effectiveCapProvenanceChips"
                        :key="chip.grantId"
                        class="rounded bg-muted px-1 py-0.5 text-[10px] text-muted-foreground"
                        :title="chip.grantId"
                    >
                        {{ shortId(chip.grantId) }}
                        <span
                            class="ml-1 opacity-80"
                            data-testid="workspace-agent-effective-cap-provenance-source"
                        >
                            {{ chip.label }}
                        </span>
                    </code>
                </div>
                <p
                    class="text-xs text-muted-foreground"
                    data-testid="workspace-agent-effective-cap-read-face"
                >
                    {{ t("workspace.agentEffectiveCapReadFace") }}
                </p>
            </template>
        </div>
        <!-- 两态在 UI 上必须可区分，且请求体按态分支（见 saveCap）——
         继承 = 省略 permissions（baseline）；显式 = 传数组（其中 [] = 零权限）。 -->
        <p class="text-xs text-muted-foreground">{{ t("workspace.agentCapNote") }}</p>
        <div class="flex flex-wrap items-center gap-3" data-testid="agent-cap-mode">
            <label class="flex items-center gap-1.5 text-xs">
                <input
                    v-model="capMode"
                    data-form-field="select.required"
                    type="radio"
                    value="inherit"
                    :data-testid="`workspace-agent-cap-mode-inherit-${agent.principalId}`"
                />
                {{ t("workspace.agentCapInherit") }}
            </label>
            <label class="flex items-center gap-1.5 text-xs">
                <input
                    v-model="capMode"
                    data-form-field="select.required"
                    type="radio"
                    value="explicit"
                    :data-testid="`workspace-agent-cap-mode-explicit-${agent.principalId}`"
                />
                {{ t("workspace.agentCapExplicit") }}
            </label>
        </div>
        <p
            v-if="capModeValidation.showError"
            class="text-xs text-destructive"
            :data-testid="`workspace-agent-cap-mode-error-${agent.principalId}`"
        >
            {{ t(capModeValidation.primaryIssue!.messageKey) }}
        </p>
        <p
            v-if="capMode === 'inherit'"
            :data-testid="`workspace-agent-cap-inherit-hint-${agent.principalId}`"
            class="text-xs text-muted-foreground"
        >
            {{ t("workspace.agentCapInheritHint") }}
        </p>
        <template v-else>
            <div
                v-for="actionClass in actionClasses"
                :key="actionClass"
                class="grid grid-cols-[1fr_1fr] items-center gap-2"
            >
                <label class="flex items-center gap-2 text-sm">
                    <input
                        type="checkbox"
                        :checked="hasPermission(actionClass)"
                        :data-testid="`agent-cap-${actionClass}`"
                        @change="
                            togglePermission(
                                actionClass,
                                ($event.target as HTMLInputElement).checked,
                            )
                        "
                    />
                    {{ atomDisplayLabel(actionClass) }}
                </label>
                <input
                    v-if="hasPermission(actionClass)"
                    :value="permissionResource(actionClass)"
                    :data-testid="`agent-resource-${actionClass}`"
                    :aria-label="
                        t('workspace.agentResourceFor', {
                            action: atomDisplayLabel(actionClass),
                        })
                    "
                    class="min-w-0 rounded-md border bg-background px-2 py-1 text-xs"
                    @input="
                        setPermissionResource(
                            actionClass,
                            ($event.target as HTMLInputElement).value,
                        )
                    "
                />
            </div>
            <p class="text-xs text-muted-foreground">
                {{ t("workspace.agentCapZeroHint") }}
            </p>
            <!-- 勾选集超出操作者自己持有的原子 ⇒ 提交前提示并禁用保存。 -->
            <p
                v-if="capExceedsActorError"
                class="text-xs text-destructive"
                :data-testid="`workspace-agent-cap-exceeds-${agent.principalId}`"
            >
                {{ capExceedsActorError }}
            </p>

            <!-- 访问预设入口 —— 导的是**当时原子**，不是约束。
             导入后仍是草稿，可逐项删除/改资源，最后统一走「保存权限」。 -->
            <div class="space-y-2 border-t pt-3" data-testid="agent-preset-import">
                <p class="text-xs font-medium">
                    {{ t("workspace.agentPresetImportTitle") }}
                </p>
                <p class="text-xs text-muted-foreground">
                    {{ t("workspace.agentPresetImportHint") }}
                </p>
                <p
                    v-if="roleCandidates.length === 0"
                    class="text-xs text-muted-foreground"
                    data-testid="agent-preset-import-empty"
                >
                    {{ t("workspace.agentPresetImportEmpty") }}
                </p>
                <div v-else class="flex flex-wrap items-center gap-2">
                    <Select v-model="selectedPresetId">
                        <SelectTrigger
                            class="h-8 w-56"
                            data-testid="agent-preset-import-select"
                            :aria-label="t('workspace.agentPresetImportTitle')"
                        >
                            <SelectValue
                                :placeholder="t('workspace.agentPresetImportPlaceholder')"
                            />
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem
                                v-for="preset in roleCandidates"
                                :key="preset.id"
                                :value="preset.id"
                            >
                                {{ preset.displayName || preset.name }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                    <button
                        type="button"
                        class="rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                        data-testid="agent-preset-import-apply"
                        :disabled="selectedPresetId === ''"
                        @click="importPresetAtoms"
                    >
                        {{ t("workspace.agentPresetImportApply") }}
                    </button>
                </div>
                <p
                    v-if="presetImportMessage"
                    class="text-xs text-muted-foreground"
                    data-testid="agent-preset-import-message"
                >
                    {{ presetImportMessage }}
                </p>
            </div>

            <!-- 按工作区维度授 MCP 网关通道。
             勾选 = 为操作者自己持有的网关动作补 `mcp:<serverId>`；对象资源另由上方
             动作勾选约束（动作与资源同时命中才放行，AND 门）。 -->
            <div class="space-y-2 border-t pt-3" data-testid="agent-mcp-config">
                <p class="text-xs font-medium">
                    {{ t("workspace.agentMcpGrantTitle") }}
                </p>
                <p class="text-xs text-muted-foreground">
                    {{ t("workspace.agentMcpGrantHint") }}
                </p>
                <p v-if="mcpState === 'loading'" class="text-xs text-muted-foreground">
                    {{ t("workspace.agentMcpLoading") }}
                </p>
                <p
                    v-else-if="mcpState === 'failed'"
                    class="text-xs text-destructive"
                    data-testid="agent-mcp-config-failed"
                >
                    {{ mcpError }}
                </p>
                <p
                    v-else-if="mcpServers.length === 0"
                    class="text-xs text-muted-foreground"
                    data-testid="agent-mcp-config-empty"
                >
                    {{ t("workspace.agentMcpEmpty") }}
                </p>
                <ul v-else class="space-y-1.5" data-testid="agent-mcp-config-list">
                    <li
                        v-for="server in mcpServers"
                        :key="server.name"
                        class="flex items-center gap-2 text-sm"
                    >
                        <input
                            type="checkbox"
                            :checked="hasMcpGrant(server)"
                            :disabled="capabilityState !== 'ready'"
                            :data-testid="`agent-mcp-grant-${server.name}`"
                            @change="
                                toggleMcpGrant(server, ($event.target as HTMLInputElement).checked)
                            "
                        />
                        <span class="font-mono text-xs">{{ server.name }}</span>
                    </li>
                </ul>
            </div>
        </template>
        <div class="flex justify-end gap-2">
            <button
                type="button"
                class="rounded-md border px-2 py-1 text-xs"
                @click="editingPrincipalId = null"
            >
                {{ t("workspace.cancel") }}
            </button>
            <button
                type="button"
                :data-testid="`workspace-agent-save-cap-${agent.principalId}`"
                class="rounded-md bg-primary px-2 py-1 text-xs text-primary-foreground disabled:opacity-50"
                :disabled="
                    saving ||
                    canManageWorkspaceAgents !== true ||
                    !!capExceedsActorError ||
                    capModeValidation.submitDisabled
                "
                @click="saveCapChecked"
            >
                {{ t("workspace.saveAgentCap") }}
            </button>
        </div>
    </div>
</template>
