<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Trash2 } from "@lucide/vue";
import {
    api,
    ApiError,
    type AgentPrincipalSummary,
    type ApiOrgUnitMember,
} from "../../../composables/api";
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
 * <p><b>权限</b>：实例主体文档使用实例写门；技能绑定接口只检查管理动作原子，
 * 权限投影未就绪时不展示技能操作，并区分读取中、读取失败与确定无权。</p>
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
const skillsGateState = computed(() => {
    if (auth.selfPermissionsStatus === "error") return "error";
    if (auth.selfPermissionsStatus !== "ready") return "loading";
    return auth.hasInstanceAtom(INSTANCE_AGENT_ATOM) ? "allowed" : "denied";
});

/** 抽屉四个分区的写面：与设置页实例面板逐条一致（persona 自 task-974 起可改）。 */
const INSTANCE_SECTIONS: AgentPrincipalDetailSection[] = [
    "persona",
    "model",
    "delegation",
    "hooks",
];

/**
 * USER 归属主体的可写分区，**不含 persona**：`PATCH /api/v1/agent-principals/{pid}` 的 body
 * 是 `additionalProperties: false` 且不收 `systemPrompt`（`updateAgentPrincipalDocuments`），
 * 抽屉的 `savePersona` 也 `if (!usesInstanceWriteDoor()) return` ⇒ 开了必然写不进去。
 */
const USER_SECTIONS: AgentPrincipalDetailSection[] = ["model", "delegation", "hooks"];

/**
 * 归属与行数据只取服务端事实，绝不从 `memberKind` 推导（task-1570 要求 3 P0）。
 * `missing` = 确定为 INSTANCE 但实例目录已无该行；`undetermined` = 两个权威读面都取不到归属
 * ⇒ 显示「归属取不到」并禁用编辑，绝不默认成 USER 或 INSTANCE（猜错就是把权限面判宽）。
 */
type SectionState = "loading" | "ready" | "missing" | "undetermined";

const instanceGateTitle = computed(() => {
    if (instanceGateState.value === "allowed") return undefined;
    if (instanceGateState.value === "loading") return t("orgMembers.agentWriteGateLoading");
    if (instanceGateState.value === "error") return t("orgMembers.agentWriteGateError");
    return t("orgMembers.agentWriteAtomMissing");
});

const agent = ref<InstanceAgent | null>(null);
/** USER 归属主体的行：来自 `GET /api/v1/agent-principals/{pid}`（同一份主体文档，不用实例投影）。 */
const principalRow = ref<AgentPrincipalSummary | null>(null);
const ownership = ref<"USER" | "INSTANCE" | null>(null);
const sectionState = ref<SectionState>("loading");
const editTarget = ref<InstanceAgent | null>(null);
const skillsOpen = ref(false);
watch(skillsGateState, (state) => {
    if (state !== "allowed") skillsOpen.value = false;
});
const detailOpen = ref(false);
const retireTarget = ref<InstanceAgent | null>(null);

/** 只有确定为 INSTANCE 才走实例前缀；USER 走主体自己的用户门（`AgentPrincipalDetailDrawer` 内部分流）。 */
const isInstance = computed(() => ownership.value === "INSTANCE");

/** 404 `AGENT_PRINCIPAL_NOT_FOUND` = 「这个前缀没有这行」，与网络/5xx 的「读不到」必须分开。 */
function isPrincipalNotFound(cause: unknown): boolean {
    return cause instanceof ApiError && cause.problem.code === "AGENT_PRINCIPAL_NOT_FOUND";
}

function reset(): void {
    agent.value = null;
    principalRow.value = null;
    ownership.value = null;
    sectionState.value = "loading";
    editTarget.value = null;
    skillsOpen.value = false;
    detailOpen.value = false;
    retireTarget.value = null;
}

/** 从实例目录取该主体；命中即把归属定为 INSTANCE（服务端读面给的事实，不是前端推断）。 */
async function loadFromInstanceDoor(memberId: string): Promise<boolean> {
    const payload = await listInstanceAgents();
    const hit = payload.agents.find((row) => row.id === memberId) ?? null;
    if (!hit) return false;
    ownership.value = "INSTANCE";
    agent.value = hit;
    return true;
}

/**
 * 从主体读面取权威归属与服务端现值。**读成功不等于 USER**：N1（`MANAGE_AGENT_PRINCIPALS`）
 * 在该前缀可读任意行（`getAgentPrincipal` 契约），所以必须把响应里的 `ownership` 当事实返回，
 * 绝不因为「走的是用户前缀」就判成 USER。`null` = 该前缀 404；其它错误照旧上抛。
 */
async function readPrincipalDoor(memberId: string): Promise<AgentPrincipalSummary | null> {
    try {
        return await api.getAgentPrincipal(memberId);
    } catch (cause) {
        if (!isPrincipalNotFound(cause)) throw cause;
        return null;
    }
}

/** 命中即把该行作为 USER 档渲染（归属来自响应，不是推断）。 */
function usePrincipalRowAsUser(row: AgentPrincipalSummary): void {
    ownership.value = "USER";
    principalRow.value = row;
}

async function loadAgent(): Promise<void> {
    const target = props.member;
    if (target.memberKind !== "agent_principal") return;
    sectionState.value = "loading";
    // 成员行已带权威值时才信它（task-1577 的 CP 投影落地后走这条）；`null`/缺失一律靠探针。
    const trusted =
        target.ownership === "USER" || target.ownership === "INSTANCE" ? target.ownership : null;
    try {
        if (trusted === "INSTANCE") {
            sectionState.value = (await loadFromInstanceDoor(target.memberId))
                ? "ready"
                : "missing";
            return;
        }
        // USER 与「归属未知」都先走主体读面：**响应里的 ownership 才是事实**，
        // 走到这条前缀不代表它就是 USER（N1 在此面可读任意行）。
        const row = await readPrincipalDoor(target.memberId);
        if (row && row.ownership !== "INSTANCE") {
            usePrincipalRowAsUser(row);
            sectionState.value = "ready";
            return;
        }
        if (row) {
            // 读面说是 INSTANCE ⇒ 行数据改从实例目录取（那里才是实例档投影的权威面）。
            sectionState.value = (await loadFromInstanceDoor(target.memberId))
                ? "ready"
                : "undetermined";
            return;
        }
        // 该前缀 404：未知归属再试实例目录；已确定为 USER 却不读 ⇒ 报「取不到」，
        // 不能报 `missing`（那条说的是「该实例主体已被删除」，指错对象又断言不存在）。
        if (trusted === "USER") {
            sectionState.value = "undetermined";
            return;
        }
        sectionState.value = (await loadFromInstanceDoor(target.memberId))
            ? "ready"
            : "undetermined";
    } catch (cause) {
        logger.warn("Failed to load the agent principal for the member detail sheet", cause);
        sectionState.value = "undetermined";
    }
}

const principal = computed<AgentPrincipalDetail | null>(() => {
    const currentOwnership = ownership.value;
    if (currentOwnership === "INSTANCE") {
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
    }
    if (currentOwnership === "USER") {
        const row = principalRow.value;
        if (!row) return null;
        // 投影字段名与实例档不同（`defaultModel*` 就是契约名），此处不做任何名字推断。
        return {
            principalId: row.principalId,
            name: row.name,
            ownership: "USER",
            templateName: row.templateName,
            createdAt: row.createdAt,
            disabled: row.disabled,
            defaultModelProvider: row.defaultModelProvider ?? null,
            defaultModelName: row.defaultModelName ?? null,
            allowedModels: row.allowedModels ?? null,
            // 用户门行的这些键是可选的（契约上列表投影必带，解析器仍可能给 undefined），
            // 而抽屉的行形状要求显式 null ⇒ 只在这里收口，不改抽屉契约。
            hooks: row.hooks ?? null,
            contextPolicy: row.contextPolicy ?? null,
            delegationPolicy: row.delegationPolicy ?? null,
        };
    }
    return null;
});

/** 两档行的现值读取：INSTANCE 用投影名 `modelProvider/modelName`，USER 用契约名。 */
const modelLabel = computed(() => {
    const view = principal.value;
    if (!view?.defaultModelName) return t("orgMembers.agentAbilityModelNone");
    return view.defaultModelProvider
        ? view.defaultModelProvider + " / " + view.defaultModelName
        : view.defaultModelName;
});

const templateLabel = computed(() => principal.value?.templateName ?? "—");

const skillsPrincipal = computed(() =>
    principal.value ? { id: principal.value.principalId, name: principal.value.name } : null,
);

/**
 * 抽屉保存的回执就地并入本地行（同 `InstanceAgentsPanel#onDetailChanged` 口径：只覆盖
 * 显式给出的键、不整表重拉）。行投影字段名是 `modelProvider/modelName`，抽屉用契约名
 * `defaultModel*`，映射只在这一处做。
 */
function onDetailChanged(patch: Partial<AgentPrincipalDetail> & { principalId: string }): void {
    if (isInstance.value) {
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
            systemPrompt:
                patch.systemPrompt === undefined ? current.systemPrompt : patch.systemPrompt,
        };
        return;
    }
    const row = principalRow.value;
    if (!row || row.principalId !== patch.principalId) return;
    principalRow.value = {
        ...row,
        defaultModelProvider:
            patch.defaultModelProvider === undefined
                ? row.defaultModelProvider
                : patch.defaultModelProvider,
        defaultModelName:
            patch.defaultModelName === undefined ? row.defaultModelName : patch.defaultModelName,
        hooks: patch.hooks === undefined ? row.hooks : patch.hooks,
        contextPolicy: patch.contextPolicy === undefined ? row.contextPolicy : patch.contextPolicy,
        delegationPolicy:
            patch.delegationPolicy === undefined ? row.delegationPolicy : patch.delegationPolicy,
    };
}

/**
 * 退役成功：本地立刻清空，再交给宿主重拉列表（主体不该继续出现在成员表里）。
 * 对话框自己负责二次确认与「不可撤销」文案，本函数只处理成功后的收口。
 */
function onRetired(): void {
    retireTarget.value = null;
    agent.value = null;
    sectionState.value = "missing";
    emit("retired", props.member);
}

watch(
    () => [props.member.memberId, props.member.memberKind, props.member.ownership] as const,
    () => {
        reset();
        void auth.ensureSelfPermissions();
        void loadAgent();
    },
    { immediate: true },
);
</script>

<template>
    <section class="border-t pt-4" data-testid="org-member-detail-instance-agent">
        <!--
            标题按归属分词：`agentAbilityTitle` 的原文是「实例主体」，用在 USER 归属上是错的话。
            task-1570 只被授权新增一条文案（归属取不到），所以这里复用既有键，不自扩写域。
        -->
        <h3 class="text-sm font-semibold">
            {{ isInstance ? t("orgMembers.agentAbilityTitle") : t("orgMembers.kindAgent") }}
        </h3>
        <p v-if="isInstance" class="mt-1 text-xs text-muted-foreground">
            {{ t("orgMembers.agentAbilityDesc") }}
        </p>
        <!-- 文案按归属选键：`agentAbilityLoading` 原文是「正在读取实例主体」，用在 USER 行上是错话。 -->
        <p
            v-if="sectionState === 'loading'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-instance-agent-loading"
        >
            {{ isInstance ? t("orgMembers.agentAbilityLoading") : t("orgMembers.membersLoading") }}
        </p>
        <p
            v-else-if="sectionState === 'undetermined'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-agent-ownership-undetermined"
        >
            {{ t("orgMembers.agentAbilityOwnershipUndetermined") }}
            <Button
                variant="link"
                size="sm"
                class="h-auto p-0 align-baseline text-xs"
                data-testid="org-member-detail-agent-ownership-retry"
                @click="void loadAgent()"
            >
                {{ t("orgMembers.agentAbilityRetry") }}
            </Button>
        </p>
        <p
            v-else-if="sectionState === 'missing'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-instance-agent-missing"
        >
            {{ t("orgMembers.agentAbilityMissing") }}
        </p>
        <template v-else-if="principal">
            <dl class="mt-3 grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-xs">
                <dt class="text-muted-foreground">{{ t("orgMembers.agentAbilityModelLabel") }}</dt>
                <dd class="min-w-0 truncate" data-testid="org-member-detail-instance-agent-model">
                    {{ modelLabel }}
                </dd>
                <dt class="text-muted-foreground">
                    {{ t("orgMembers.agentAbilityTemplateLabel") }}
                </dt>
                <dd class="min-w-0 truncate">{{ templateLabel }}</dd>
            </dl>
            <div class="mt-3 flex flex-wrap items-center gap-2">
                <!-- 实例档的「改模型意图」小窗只写实例前缀 ⇒ 只给 INSTANCE 归属。 -->
                <Button
                    v-if="isInstance"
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
                    v-if="skillsGateState === 'allowed'"
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="org-member-detail-instance-agent-skills"
                    @click="skillsOpen = true"
                >
                    {{ t("orgMembers.agentAbilitySkills") }}
                </Button>
                <!--
                    四段详情是两种归属共用的入口：抽屉内部按 ownership 选写前缀
                    （INSTANCE ⇒ /instance/agent-principals，USER ⇒ /agent-principals），
                    可写分区由上面的 INSTANCE_SECTIONS / USER_SECTIONS 给。
                    USER 归属主体的模型绑定此前无任何生产入口，本卡补的就是这一条。
                -->
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="org-member-detail-instance-agent-detail"
                    :disabled="isInstance ? !canManageInstanceAgent : sectionState !== 'ready'"
                    :title="isInstance ? instanceGateTitle : undefined"
                    @click="detailOpen = true"
                >
                    {{ t("orgMembers.agentAbilityDetail") }}
                </Button>
                <Button
                    v-if="isInstance"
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
                v-if="skillsGateState !== 'allowed'"
                class="mt-2 text-xs text-muted-foreground"
                data-testid="org-member-detail-agent-skills-gate"
                :data-gate-state="skillsGateState"
            >
                <template v-if="skillsGateState === 'loading'">
                    {{ t("orgMembers.agentWriteGateLoading") }}
                </template>
                <template v-else-if="skillsGateState === 'error'">
                    {{ t("orgMembers.agentSkillsGateError") }}
                    <Button
                        variant="link"
                        size="sm"
                        class="h-auto p-0 text-xs"
                        @click="void retryInstanceGate()"
                    >
                        {{ t("orgMembers.agentWriteGateRetry") }}
                    </Button>
                </template>
                <template v-else>{{ t("orgMembers.agentSkillsForbidden") }}</template>
            </p>
            <p
                v-if="isInstance"
                class="mt-2 text-xs text-muted-foreground"
                data-testid="org-member-detail-instance-agent-retire-hint"
            >
                {{ t("orgMembers.agentAbilityRetireHint") }}
            </p>
        </template>
        <p
            v-if="isInstance && instanceGateState !== 'allowed'"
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
        :editable-sections="isInstance ? INSTANCE_SECTIONS : USER_SECTIONS"
        :exec-toggle="isInstance"
        :exec-toggle-editable="isInstance && canManageInstanceAgent"
        @changed="onDetailChanged"
    />
    <InstanceAgentDeleteDialog v-model:target="retireTarget" @deleted="onRetired" />
</template>
