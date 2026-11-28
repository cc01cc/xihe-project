<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Trash2 } from "@lucide/vue";
import type { ApiOrgUnitMember } from "../../../composables/api";
import { useInstanceWriteGate } from "../../../composables/useInstanceWriteGate";
import { logger } from "../../../lib/logger";
import {
    listInstanceAgents,
    normalizeModelWhitelist,
    type InstanceAgent,
} from "../../../services/instanceResources";
import { useAuthStore } from "../../../stores/auth";
import InstanceAgentSkillsDialog from "../../../components/resources/InstanceAgentSkillsDialog.vue";
import AgentPrincipalDetailDrawer, {
    type AgentPrincipalDetail,
    type AgentPrincipalDetailSection,
} from "../../../components/settings/AgentPrincipalDetailDrawer.vue";
import InstanceAgentDeleteDialog from "../../../components/settings/instance-agents/InstanceAgentDeleteDialog.vue";
import InstanceAgentEditDialog from "../../../components/settings/instance-agents/InstanceAgentEditDialog.vue";
import { Button } from "../../../components/ui/button";

/**
 * task-1496：实例层「智能体管理」设置页退役后，只在该页存在的写能力搬进成员详情。
 *
 * <p>搬家清单（与设置页 `InstanceAgentsPanel` 逐条对应）：</p>
 * <ul>
 *   <li>模型意图（默认 provider/model + 白名单）→ `InstanceAgentEditDialog`；</li>
 *   <li>实例档技能绑定 → `InstanceAgentSkillsDialog`；</li>
 *   <li>四段详情 persona / model / delegation / hooks（含「允许执行」开关）→
 *       `AgentPrincipalDetailDrawer`，写门按 ownership 走实例前缀；</li>
 *   <li>退役主体 → `InstanceAgentDeleteDialog`（对话框自带不可撤销文案与二次确认）。</li>
 * </ul>
 *
 * <p><b>为什么单独成文件</b>：`OrgMemberDetailSheet.vue` 是 file-size 基线内条目，
 * 新增 300+ 行会把行数推过 error 阈值；把实例写面独立出来，抽屉只留一个挂载点。</p>
 *
 * <p><b>权限</b>与设置页同源：`useInstanceWriteGate("MANAGE_AGENT_PRINCIPALS")` 三态门
 * （CP 双门 = `instance:admin` 能力位 + 动作原子）。只有 `denied` 才说缺原子；
 * `loading` / `error` 分别给「读取中」与「读取失败 + 重试」，不把未知说成拒绝。</p>
 *
 * <p><b>数据来源</b>：成员行只带 id/name，模型意图与文档四段在 `AgentPrincipalView` 上。
 * 本组件按 id 从实例目录里挑出当前主体（`GET /instance/agent-principals` 对任何已登录用户可读），
 * 不新增按 id 的读端点，也不在客户端推断权限。</p>
 */
const props = defineProps<{
    member: ApiOrgUnitMember & { ownership?: "USER" | "INSTANCE" | null };
}>();

const emit = defineEmits<{
    /** 退役成功：宿主负责关抽屉并重拉列表。 */
    retired: [member: ApiOrgUnitMember];
}>();

const { t } = useI18n();
const auth = useAuthStore();

const INSTANCE_AGENT_ATOM = "MANAGE_AGENT_PRINCIPALS";
const {
    canWrite: canManageInstanceAgent,
    state: instanceGateState,
    retry: retryInstanceGate,
} = useInstanceWriteGate(INSTANCE_AGENT_ATOM);

/** 抽屉四个分区的写面：与设置页实例面板逐条一致（persona 自 task-974 起可改）。 */
const INSTANCE_SECTIONS: AgentPrincipalDetailSection[] = [
    "persona",
    "model",
    "delegation",
    "hooks",
];

const instanceGateTitle = computed(() => {
    if (instanceGateState.value === "allowed") return undefined;
    if (instanceGateState.value === "loading") return t("orgMembers.agentWriteGateLoading");
    if (instanceGateState.value === "error") return t("orgMembers.agentWriteGateError");
    return t("orgMembers.agentWriteAtomMissing");
});

const agent = ref<InstanceAgent | null>(null);
const agentState = ref<"idle" | "loading" | "ready" | "missing" | "error">("idle");
const editTarget = ref<InstanceAgent | null>(null);
const skillsOpen = ref(false);
const detailOpen = ref(false);
const retireTarget = ref<InstanceAgent | null>(null);

function reset(): void {
    agent.value = null;
    agentState.value = "idle";
    editTarget.value = null;
    skillsOpen.value = false;
    detailOpen.value = false;
    retireTarget.value = null;
}

async function loadAgent(): Promise<void> {
    const target = props.member;
    if (target.memberKind !== "agent_principal" || target.ownership !== "INSTANCE") return;
    agentState.value = "loading";
    try {
        const payload = await listInstanceAgents();
        const hit = payload.agents.find((row) => row.id === target.memberId) ?? null;
        agent.value = hit;
        agentState.value = hit ? "ready" : "missing";
    } catch (cause) {
        logger.warn("Failed to load the instance agent for the member detail sheet", cause);
        agentState.value = "error";
    }
}

const principal = computed<AgentPrincipalDetail | null>(() => {
    const current = agent.value;
    if (!current) return null;
    return {
        principalId: current.id,
        name: current.name,
        ownership: "INSTANCE",
        templateName: current.templateName,
        createdAt: current.createdAt ?? "",
        disabled: current.disabled,
        defaultModelProvider: current.modelProvider,
        defaultModelName: current.modelName,
        allowedModels: current.allowedModels,
        hooks: current.hooks,
        contextPolicy: current.contextPolicy,
        delegationPolicy: current.delegationPolicy,
        systemPrompt: current.systemPrompt,
    };
});

const modelLabel = computed(() => {
    const current = agent.value;
    if (!current?.modelName) return t("orgMembers.agentAbilityModelNone");
    return current.modelProvider
        ? current.modelProvider + " / " + current.modelName
        : current.modelName;
});

const skillsPrincipal = computed(() =>
    agent.value ? { id: agent.value.id, name: agent.value.name } : null,
);

/**
 * 抽屉保存的回执就地并入本地行（同 `InstanceAgentsPanel#onDetailChanged` 口径：只覆盖
 * 显式给出的键、不整表重拉）。行投影字段名是 `modelProvider/modelName`，抽屉用契约名
 * `defaultModel*`，映射只在这一处做。
 */
function onDetailChanged(patch: Partial<AgentPrincipalDetail> & { principalId: string }): void {
    const current = agent.value;
    if (!current || current.id !== patch.principalId) return;
    agent.value = {
        ...current,
        modelProvider:
            patch.defaultModelProvider === undefined
                ? current.modelProvider
                : patch.defaultModelProvider,
        modelName:
            patch.defaultModelName === undefined ? current.modelName : patch.defaultModelName,
        allowedModels: normalizeModelWhitelist(
            patch.allowedModels === undefined ? current.allowedModels : patch.allowedModels,
        ),
        hooks: patch.hooks === undefined ? current.hooks : patch.hooks,
        contextPolicy:
            patch.contextPolicy === undefined ? current.contextPolicy : patch.contextPolicy,
        delegationPolicy:
            patch.delegationPolicy === undefined
                ? current.delegationPolicy
                : patch.delegationPolicy,
        systemPrompt: patch.systemPrompt === undefined ? current.systemPrompt : patch.systemPrompt,
    };
}

/**
 * 退役成功：本地立刻清空，再交给宿主重拉列表（主体不该继续出现在成员表里）。
 * 对话框自己负责二次确认与「不可撤销」文案，本函数只处理成功后的收口。
 */
function onRetired(): void {
    retireTarget.value = null;
    agent.value = null;
    agentState.value = "missing";
    emit("retired", props.member);
}

watch(
    () => [props.member.memberId, props.member.memberKind, props.member.ownership] as const,
    () => {
        reset();
        // 写门与设置页同源：权限投影没到就一直是 loading，绝不冒充「缺原子」。
        void auth.ensureSelfPermissions();
        void loadAgent();
    },
    { immediate: true },
);
</script>

<template>
    <section class="border-t pt-4" data-testid="org-member-detail-instance-agent">
        <h3 class="text-sm font-semibold">{{ t("orgMembers.agentAbilityTitle") }}</h3>
        <p class="mt-1 text-xs text-muted-foreground">
            {{ t("orgMembers.agentAbilityDesc") }}
        </p>
        <p
            v-if="agentState === 'loading'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-instance-agent-loading"
        >
            {{ t("orgMembers.agentAbilityLoading") }}
        </p>
        <p
            v-else-if="agentState === 'error'"
            class="mt-2 text-sm text-destructive"
            data-testid="org-member-detail-instance-agent-error"
        >
            {{ t("orgMembers.agentAbilityError") }}
            <Button
                variant="link"
                size="sm"
                class="h-auto p-0 align-baseline text-xs"
                data-testid="org-member-detail-instance-agent-retry"
                @click="void loadAgent()"
            >
                {{ t("orgMembers.agentAbilityRetry") }}
            </Button>
        </p>
        <p
            v-else-if="agentState === 'missing'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-instance-agent-missing"
        >
            {{ t("orgMembers.agentAbilityMissing") }}
        </p>
        <template v-else-if="agent">
            <dl class="mt-3 grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-xs">
                <dt class="text-muted-foreground">{{ t("orgMembers.agentAbilityModelLabel") }}</dt>
                <dd class="min-w-0 truncate" data-testid="org-member-detail-instance-agent-model">
                    {{ modelLabel }}
                </dd>
                <dt class="text-muted-foreground">
                    {{ t("orgMembers.agentAbilityTemplateLabel") }}
                </dt>
                <dd class="min-w-0 truncate">{{ agent.templateName ?? "—" }}</dd>
            </dl>
            <div class="mt-3 flex flex-wrap items-center gap-2">
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="org-member-detail-instance-agent-model-edit"
                    :disabled="!canManageInstanceAgent"
                    :title="instanceGateTitle"
                    @click="editTarget = agent"
                >
                    {{ t("orgMembers.agentAbilityModel") }}
                </Button>
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="org-member-detail-instance-agent-skills"
                    :disabled="!canManageInstanceAgent"
                    :title="instanceGateTitle"
                    @click="skillsOpen = true"
                >
                    {{ t("orgMembers.agentAbilitySkills") }}
                </Button>
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="org-member-detail-instance-agent-detail"
                    :disabled="!canManageInstanceAgent"
                    :title="instanceGateTitle"
                    @click="detailOpen = true"
                >
                    {{ t("orgMembers.agentAbilityDetail") }}
                </Button>
                <Button
                    type="button"
                    variant="destructive"
                    size="sm"
                    data-testid="org-member-detail-instance-agent-retire"
                    :disabled="!canManageInstanceAgent"
                    :title="instanceGateTitle"
                    @click="retireTarget = agent"
                >
                    <Trash2 class="mr-1 size-3" aria-hidden="true" />
                    {{ t("orgMembers.agentAbilityRetire") }}
                </Button>
            </div>
            <p
                class="mt-2 text-xs text-muted-foreground"
                data-testid="org-member-detail-instance-agent-retire-hint"
            >
                {{ t("orgMembers.agentAbilityRetireHint") }}
            </p>
        </template>
        <p
            v-if="instanceGateState !== 'allowed'"
            class="mt-2 text-xs text-muted-foreground"
            data-testid="org-member-detail-instance-agent-gate"
            :data-gate-state="instanceGateState"
        >
            <template v-if="instanceGateState === 'loading'">
                {{ t("orgMembers.agentWriteGateLoading") }}
            </template>
            <template v-else-if="instanceGateState === 'error'">
                {{ t("orgMembers.agentWriteGateError") }}
                <Button
                    variant="link"
                    size="sm"
                    class="h-auto p-0 align-baseline text-xs"
                    data-testid="org-member-detail-instance-agent-gate-retry"
                    @click="void retryInstanceGate()"
                >
                    {{ t("orgMembers.agentWriteGateRetry") }}
                </Button>
            </template>
            <template v-else>
                {{ t("orgMembers.agentWriteAtomMissing") }}
            </template>
        </p>
    </section>

    <!-- 写面复用设置页原组件；本组件只做选目标与权限门，不复制表单逻辑。 -->
    <InstanceAgentEditDialog v-model:agent="editTarget" @updated="void loadAgent()" />
    <InstanceAgentSkillsDialog
        :open="skillsOpen"
        :principal="skillsPrincipal"
        @update:open="skillsOpen = $event"
    />
    <AgentPrincipalDetailDrawer
        v-model:open="detailOpen"
        :principal="principal"
        :workspace-id="null"
        :editable-sections="INSTANCE_SECTIONS"
        :exec-toggle="true"
        :exec-toggle-editable="canManageInstanceAgent"
        @changed="onDetailChanged"
    />
    <InstanceAgentDeleteDialog v-model:target="retireTarget" @deleted="onRetired" />
</template>
