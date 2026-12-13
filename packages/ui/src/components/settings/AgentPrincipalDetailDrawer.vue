<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import { RotateCcw } from "@lucide/vue";
import { ApiError, type AgentModelRef } from "../../composables/api";
import { presentCauseError, type ErrorPresentation } from "../../lib/errorMessages";
// 换页时的整页草稿守卫；与 widget 内 `unsavedConfirmOpen` 共用同一 dirty 真源。
import { useDraftLeaveGuard } from "../../composables/useDraftLeaveGuard";
import { formatDate } from "../../lib/dateFormat";
import { Badge } from "../ui/badge";
import { Button } from "../ui/button";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../ui/dialog";
import {
    AlertDialog,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../ui/alert-dialog";
import { Switch } from "../ui/switch";
import AgentModelBindingFields from "./AgentModelBindingFields.vue";
import AgentPrincipalGovernanceSummary from "./AgentPrincipalGovernanceSummary.vue";
import AgentPrincipalHooksSection from "./AgentPrincipalHooksSection.vue";
import AgentPrincipalRolesSection from "./AgentPrincipalRolesSection.vue";
import { useConfigStore } from "../../stores/config";
import { useAgentPrincipalRolesExec } from "./agentPrincipalDetailRoles";
import { useAgentPrincipalDetailActions, type ActionsContext } from "./agentPrincipalDetailActions";
import { chatModelNamesOf } from "../../services/providerConnectionService";
import DelegationPolicyFields from "./DelegationPolicyFields.vue";
import ErrorBlock from "./AgentPrincipalDetailErrorBlock.vue";
import { useAgentPrincipalDetailDraftState } from "./agentPrincipalDetailDraftState";
import AgentPersonaSection from "./AgentPersonaSection.vue";
import InstanceAgentSkillsDialog from "../resources/InstanceAgentSkillsDialog.vue";
import {
    buildDelegationPolicy,
    delegationPolicyDirty,
    delegationPolicyValid,
    parseDelegationPolicy,
} from "./delegationPolicyValue";
// components→features 引用有既有先例（InstanceAgentSkillsDialog 复用 agentSkillCandidates）：
// 记忆口径的唯一 SSOT 在 memoryPolicy.ts，不复制第二份判定/合并逻辑。
import {
    mergeMemoryEnabled,
    readMemoryEnabled,
    readMemoryTypesMissing,
} from "../../features/workspace/components/memoryPolicy";

/**
 * 组织成员与工作区成员共用的 **agent 主体详情抽屉**。
 *
 * <p>宿主（OrgMemberInstanceAgentSection / 工作区成员表）把各自列表行
 * 归一化成 {@link AgentPrincipalDetail} 传入；所有主体都是组织成员，写分区（模型 / 委派预算 /
 * 记忆 / 钩子）统一走同一读写门，
 * **每个分区只带自己的键**（absent = 不触碰），响应回填本地与宿主行。</p>
 * <ul>
 *  <li>persona 自可改：PATCH 只替换 systemPrompt，模板 id 与其余快照键不动；</li>
 *  <li><b>可写分区由宿主给（{@link editableSections}），`readonly` 只是宿主层的短路开关</b>。
 *  旧的「某一层整体只读」已由 <b> 作废</b>；写门始终是同一主体路由；</li>
 *  <li>`origin=SYSTEM_PRESET` 只表示内建系统预置，不改变主体身份或写门；CP 的 GUARD_* 拒写
 *  仍经错误面呈现；</li>
 *  <li>授权不做客户端判定；CP 403 经错误面映射为可操作文案。</li>
 * </ul>
 */

/** 抽屉里可写/可见的分区标识。 */
export type AgentPrincipalDetailSection = "persona" | "model" | "delegation" | "memory" | "hooks";

/** 宿主行归一化形状：AgentPrincipalView 与 WorkspaceAgentView 的交集。 */
export interface AgentPrincipalDetail {
    principalId: string;
    name: string;
    origin: "USER" | "SYSTEM_PRESET";
    templateName: string | null;
    createdAt: string;
    disabled: boolean;
    defaultModelProvider: string | null;
    defaultModelName: string | null;
    /**
     * 停用（2026-11-24 用户裁定）：Agent ↔ 模型是多对一，一个主体只绑一个
     * provider+model 意图，「允许模型白名单」概念退役。字段保留为只读兼容（存量行可能非空），
     * **抽屉不再渲染/校验/提交它**；CP 侧字段待删。
     */
    allowedModels?: AgentModelRef[] | null;
    hooks: Record<string, unknown> | null;
    contextPolicy: Record<string, unknown> | null;
    delegationPolicy: Record<string, unknown> | null;
    /** target-side spawn consent; undefined = unknown list projection. */
    acceptsDelegation?: boolean;
    /** the editable persona; null = unset/cleared. */
    systemPrompt?: string | null;
}

const props = withDefaults(
    defineProps<{
        open: boolean;
        /** 目标主体；null = 未选中（宿主用同一 ref 表达「没选中」）。 */
        principal: AgentPrincipalDetail | null;
        /** 角色读面的授权上下文（工作区层传当前工作区；组织层传 null）。 */
        workspaceId?: string | null;
        /** 宿主层整体只读短路；写分区仍由 {@link editableSections} 决定。 */
        readonly?: boolean;
        /** 宿主没有自己的 disable 入口时才渲染危险区；系统预置不渲染。 */
        showDanger?: boolean;
        /**
         * 本层可写分区。默认四区全可写（user 层：列表视图 = AgentPrincipalView 全字段）。
         * workspace 层只给 hooks：model/delegation 现值不在 WorkspaceAgentView 上（Java record
         * 实测无此字段），memory 开关已由宿主面板拥有 —— 不在抽屉里开第二个入口。
         */
        editableSections?: AgentPrincipalDetailSection[];
        /** 该层列表投影**不携带**现值的分区（显示为「到用户层配置」，而不是渲染假默认值）。 */
        unknownSections?: AgentPrincipalDetailSection[];
        /**
         * 钩子 advisor 的已注册 kind 集合（快照源：CP `HookAdvisorRegistry`）。
         * 主路径只呈现固定组合；该集合仅用于判断组合是否真实可用。
         */
        advisorKinds?: string[];
        /** 钩子 `on` 白名单（快照源：CP `HookAdvisorRegistry.ALLOWED_ACTION_CLASSES`）。 */
        advisorEvents?: string[];
        /**
         * render the instance-scope「允许执行」switch. Only the instance panel turns this on —
         * execution reach is an instance-layer fact (`WS_RUNNER` at instance scope), and the other two
         * layers would show a switch that writes into a scope they do not own.
         */
        execToggle?: boolean;
        /**
         * whether the caller may flip that switch. `false` = disabled with the atom reason;
         * the judgment is `MANAGE_AGENT_PRINCIPALS` (the panel's double gate), never a role check.
         */
        execToggleEditable?: boolean;
    }>(),
    {
        workspaceId: null,
        readonly: false,
        showDanger: false,
        editableSections: () =>
            ["persona", "model", "delegation", "memory", "hooks"] as AgentPrincipalDetailSection[],
        unknownSections: () => [] as AgentPrincipalDetailSection[],
        // 快照只能写字面量：`defineProps` 的默认值会被 hoist 到模块外层，不能引用 setup 里的局部常量
        // （vue 编译期硬约束，BaseModal 那类双 script 块才解决）。这两个字面量就是上面注释里的 CP 快照。
        advisorKinds: () => ["guard"] as string[],
        advisorEvents: () => ["approval.requested"] as string[],
        execToggle: false,
        execToggleEditable: false,
    },
);

const emit = defineEmits<{
    "update:open": [value: boolean];
    /** 持久化变更的回执，宿主据此就地更新自己的列表行（不整表重拉）。 */
    changed: [patch: Partial<AgentPrincipalDetail> & { principalId: string }];
}>();

const t = useT();
const K = "agentPrincipalDetail." as const;

const configStore = useConfigStore();

/** 可用 chat 连接 —— 与 AgentModelBindingFields 同一份来源（不建第二份连接状态）。 */
const chatConnections = computed(() =>
    configStore.providerConnections.filter((item) => item.operation === "chat" && item.enabled),
);

/** 存量 provider+model 能映射到哪条可见 chat 连接；映射不到 = 存量裸串（只警示，不改写）。 */
function resolveConnectionId(provider: string, model: string): string {
    if (!provider || !model) return "";
    const match = chatConnections.value.find(
        (item) =>
            item.providerId === provider &&
            chatModelNamesOf(item, configStore.modelCache.providers).includes(model),
    );
    return match?.id ?? "";
}

// ---- 工作副本与基准（dirty 判定用） --------------------------------------------------------

let loadRolesRef: () => Promise<void> = async () => undefined;

const draftState = useAgentPrincipalDetailDraftState({
    props,
    t: widenTranslate(t),
    K,
    chatConnections,
    resolveConnectionId,
    loadRoles: () => loadRolesRef(),
    readMemoryEnabled,
    parseDelegationPolicy,
});
const {
    acceptsDelegation,
    acceptsDelegationBaseline,
    acceptsDelegationUnknown,
    adviceReady,
    advisors,
    advisorsBaseline,
    bothOrNeitherError,
    canEdit,
    delegationBaseline,
    delegationDraft,
    delegationSaving,
    disableConfirmOpen,
    disableError,
    disabling,
    execBusy,
    execError,
    fixedAdviceEvent,
    fixedAdviceKind,
    hooksSaving,
    isUnknown,
    memoryBaseline,
    memoryEnabled,
    memoryRetryTarget,
    memorySaving,
    modelBaseline,
    modelBinding,
    modelDiagnostic,
    modelDiagnosticText,
    modelDirty,
    modelDraft,
    modelIntent,
    modelLegacyUnmapped,
    modelSaveBlocked,
    modelSaving,
    modelValid,
    parseAdvisors,
    personaDirty,
    personaSection,
    roles,
    rolesError,
    rolesLoading,
    sectionErrors,
    skillsOpen,
    skillsPrincipal,
    snapshotModel,
} = draftState;
const {
    rolesPrincipalMissing,
    retryRoles,
    loadRoles,
    execGranted,
    execSwitchDisabled,
    setExecGrant,
} = useAgentPrincipalRolesExec({
    props,
    t: widenTranslate(t),
    K,
    roles,
    rolesError,
    rolesLoading,
    execBusy,
    execError,
});
loadRolesRef = loadRoles;
// 首帧：draftState 的 watch 在工厂创建时已触发一次（当时 loadRoles 还是惰性空实现），
// 这里补一次真正的读面加载，保证打开态/切主体时角色列表不缺。
if (props.open && props.principal) void loadRoles();

const delegationDirty = computed(
    () =>
        delegationPolicyDirty(delegationBaseline.value, delegationDraft.value) ||
        (!acceptsDelegationUnknown.value &&
            acceptsDelegation.value !== acceptsDelegationBaseline.value),
);
/** 校验与子组件用同一纯函数 —— 规则只有一份，不复制第二套。 */
const delegationValid = computed(() => delegationPolicyValid(delegationDraft.value));
const delegationSaveBlocked = computed(
    () =>
        props.readonly ||
        !delegationDirty.value ||
        !delegationValid.value ||
        delegationSaving.value,
);

const memoryDirty = computed(() => memoryEnabled.value !== memoryBaseline.value);

const hooksDirty = computed(() => JSON.stringify(advisors.value) !== advisorsBaseline.value);
const hooksSaveBlocked = computed(() => props.readonly || !hooksDirty.value || hooksSaving.value);

/**
 * 模型 / 委派 / 钩子三段表单**共用一个提交点**（页脚「保存更改」），分区保存键不存在
 * （J1：apd-{model,delegation,hooks}-save 计数必须为 0）。记忆段仍是布尔即时写，不进这个组
 * —— §17.2 布尔控件的提交点就是它自己。
 * 只有「有草稿且校验通过」的段才计入待提交数：非法草稿不拦别的段，但也不被静默发出去。
 */
const pendingSectionCount = computed(() => {
    let count = 0;
    if (personaSection.value?.dirty && personaSection.value.valid) count += 1;
    if (modelDirty.value && modelValid.value) count += 1;
    if (delegationDirty.value && delegationValid.value) count += 1;
    if (hooksDirty.value) count += 1;
    return count;
});

const groupSaving = computed(
    () =>
        personaSection.value?.saving === true ||
        modelSaving.value ||
        delegationSaving.value ||
        hooksSaving.value,
);

const groupSaveBlocked = computed(
    () => props.readonly || groupSaving.value || pendingSectionCount.value === 0,
);

/** 顺序提交：三段共用同一 view 回填，串行避免后一段拿旧 view 覆盖前一段；每段错误各自落位。 */
async function saveDirtySections(): Promise<void> {
    if (personaSection.value?.dirty && personaSection.value.valid) {
        await personaSection.value.save();
    }
    if (modelDirty.value && modelValid.value) await saveModel();
    if (delegationDirty.value && delegationValid.value) await saveDelegation();
    if (hooksDirty.value) await saveHooks();
}

//  §17.4：开关类即时写不算 dirty；表单类（模型 / 委派 / 钩子）有草稿才算。
const unsavedDraft = computed(
    () => personaDirty.value || modelDirty.value || delegationDirty.value || hooksDirty.value,
);

/**
 * **路由级**离开守卫。
 *
 * <p>与抽屉自己的关闭确认（`closeDrawer` / `apd-unsaved-confirm`）是两件事：那条守「关抽屉」，
 * 这条守「换页/换路由」。原先换页直接卸载抽屉，草稿静默丢失 —— 而 `closeDrawer` 只被
 * `update:open` 调用，路由离开时压根不会经过它。</p>
 *
 * <p>两者共用 {@link unsavedDraft} 一个真源（判据只有一处），但各自持有一个 `open`：关抽屉只弹
 * 「未保存，关不关」，换页只弹「未保存，走不走」，互不串（单测各钉一例）。</p>
 */
const {
    draftLabels: routeLeaveLabels,
    promptOpen: routeLeaveOpen,
    setDrafts: setRouteDrafts,
    keepEditing: keepRouteHere,
    discardDrafts: discardAndLeave,
} = useDraftLeaveGuard();

watch(unsavedDraft, (dirty) => setRouteDrafts(dirty ? [props.principal?.name ?? ""] : []), {
    immediate: true,
});
onBeforeUnmount(() => setRouteDrafts([]));
const unsavedConfirmOpen = ref(false);

const memoryTypesMissing = computed(() => {
    if (!props.principal) return false;
    // 用「合并后的结果」判定提示：开关打开 + types 空数组 ⇒ 提示「开着但不写入」。
    return readMemoryTypesMissing(
        mergeMemoryEnabled(props.principal.contextPolicy, memoryEnabled.value),
    );
});

// ---- 错误面 --------------------------------------------------------------------------------

/**
 *  诊断面：先把错误交给统一入口（拿 copy/错误码/技术详情三态），**再**把这四个码的
 * copy 换成「怎么补救」的具体指引 —— 每个码说的事不一样（模型托管 / 钩子托管 / 记忆策略托管 /
 * 你不是它的创建者），一句通用兜底等于让用户去猜。码与技术详情保持原样（可复制给支持）。
 */
function sectionError(cause: unknown, fallback: string): ErrorPresentation {
    const presentation = presentCauseError(widenTranslate(t), cause, fallback);
    const code = cause instanceof ApiError ? cause.problem.code : undefined;
    switch (code) {
        case "GUARD_MODEL_INTENT_IMMUTABLE":
            return { ...presentation, copy: t(`${K}guardModelImmutable`) };
        case "GUARD_HOOKS_IMMUTABLE":
            return { ...presentation, copy: t(`${K}guardHooksImmutable`) };
        case "GUARD_CONTEXT_POLICY_IMMUTABLE":
            return { ...presentation, copy: t(`${K}guardContextPolicyImmutable`) };
        case "AGENT_PRINCIPAL_OWNER_MISMATCH":
            return { ...presentation, copy: t(`${K}ownerMismatch`) };
        default:
            return presentation;
    }
}

// ---- 分区保存 ------------------------------------------------------------------------------

function principalGuard(principalId: string): boolean {
    return props.open && props.principal?.principalId === principalId;
}

/** persona save lives in AgentPersonaSection; the drawer keeps the group entry. */
function onPersonaChanged(systemPrompt: string | null): void {
    const principalId = props.principal?.principalId;
    if (principalId) emit("changed", { principalId, systemPrompt });
}

const actionCtx: ActionsContext = {
    props,
    modelSaveBlocked,
    modelSaving,
    sectionErrors,
    modelBaseline,
    modelDraft,
    principalGuard,
    resolveConnectionId,
    snapshotModel,
    sectionError,
    delegationSaveBlocked,
    delegationSaving,
    buildDelegationPolicy,
    delegationDraft,
    acceptsDelegationUnknown,
    acceptsDelegation,
    acceptsDelegationBaseline,
    parseDelegationPolicy,
    delegationBaseline,
    memorySaving,
    memoryDirty,
    memoryEnabled,
    mergeMemoryEnabled,
    memoryBaseline,
    memoryRetryTarget,
    adviceReady,
    advisors,
    fixedAdviceKind,
    fixedAdviceEvent,
    hooksSaveBlocked,
    hooksSaving,
    parseAdvisors,
    advisorsBaseline,
    disabling,
    disableError,
    disableConfirmOpen,
    t: widenTranslate(t),
    K,
    emit,
};

const {
    saveModel,
    resetModel,
    saveDelegation,
    retryMemory,
    addAdvisor,
    removeAdvisor,
    saveHooks,
    confirmDisable,
} = useAgentPrincipalDetailActions(actionCtx);

function closeDrawer() {
    // §17.4 离开策略：表单类草稿未提交时不静默丢弃（开关类即时写，不进 unsavedDraft）。
    if (unsavedDraft.value) {
        unsavedConfirmOpen.value = true;
        return;
    }
    emit("update:open", false);
}

function discardAndClose() {
    unsavedConfirmOpen.value = false;
    emit("update:open", false);
}
</script>

<template>
    <Dialog :open="open" @update:open="(value: boolean) => !value && closeDrawer()">
        <DialogContent
            width="config"
            data-testid="agent-principal-detail-drawer"
            class="max-h-[85vh] overflow-y-auto"
        >
            <DialogHeader>
                <DialogTitle data-testid="agent-principal-detail-title">
                    {{
                        readonly
                            ? t(`${K}titleReadonly`, { name: principal?.name ?? "" })
                            : t(`${K}title`, { name: principal?.name ?? "" })
                    }}
                </DialogTitle>
                <DialogDescription>{{ t(`${K}desc`) }}</DialogDescription>
            </DialogHeader>

            <div v-if="principal" class="space-y-6">
                <!-- 身份（只读） -->
                <section data-testid="apd-identity" class="apd-two-col">
                    <h3 class="text-sm font-medium text-muted-foreground sm:pt-0.5">
                        {{ t(`${K}sectionIdentity`) }}
                    </h3>
                    <dl class="space-y-1 text-sm">
                        <div class="flex items-center gap-2">
                            <dt class="w-20 shrink-0 text-muted-foreground">
                                {{ t(`${K}fieldName`) }}
                            </dt>
                            <dd class="flex min-w-0 items-center gap-2">
                                <span class="truncate font-medium">{{ principal.name }}</span>
                                <Badge
                                    v-if="principal.disabled"
                                    variant="outline"
                                    data-testid="apd-disabled-badge"
                                >
                                    {{ t(`${K}stateDisabled`) }}
                                </Badge>
                                <Badge variant="outline" data-testid="apd-origin">
                                    {{
                                        t(
                                            principal.origin === "SYSTEM_PRESET"
                                                ? `${K}originSystemPreset`
                                                : `${K}originUser`,
                                        )
                                    }}
                                </Badge>
                            </dd>
                        </div>
                        <div class="flex items-center gap-2">
                            <dt class="w-20 shrink-0 text-muted-foreground">
                                {{ t(`${K}fieldCreatedAt`) }}
                            </dt>
                            <dd>{{ formatDate(principal.createdAt) }}</dd>
                        </div>
                    </dl>

                    <AgentPersonaSection
                        ref="personaSection"
                        :principal-id="principal.principalId"
                        :template-name="principal.templateName"
                        :system-prompt="principal.systemPrompt"
                        :editable="canEdit('persona')"
                        @changed="onPersonaChanged"
                    />
                </section>

                <!-- governance summary needs a workspace context; ordinary members see no 403 block. -->
                <AgentPrincipalGovernanceSummary
                    v-if="workspaceId"
                    :principal-id="principal.principalId"
                    :workspace-id="workspaceId"
                    hide-when-forbidden
                />

                <!-- 模型意图（可写；instance 层只读） -->
                <section data-testid="apd-model" class="space-y-2" :data-dirty="modelDirty">
                    <h3 class="text-sm font-medium text-muted-foreground sm:pt-0.5">
                        {{ t(`${K}sectionModel`) }}
                    </h3>
                    <div class="flex justify-end">
                        <Button
                            v-if="canEdit('model') && modelDirty"
                            type="button"
                            variant="ghost"
                            size="sm"
                            data-testid="apd-model-reset"
                            @click="resetModel"
                        >
                            <RotateCcw class="size-3.5" aria-hidden="true" />
                            {{ t(`${K}reset`) }}
                        </Button>
                    </div>
                    <div class="space-y-2">
                        <AgentModelBindingFields
                            v-model="modelBinding"
                            field-prefix="apd-model-binding"
                            hint-prefix="apd-model-binding-hint"
                            :intent="modelIntent"
                            hide-restrict
                            :disabled="!canEdit('model')"
                        />
                        <p
                            v-if="modelDiagnostic"
                            class="text-xs"
                            :class="
                                modelDiagnostic.state === 'single'
                                    ? 'text-muted-foreground'
                                    : 'text-destructive'
                            "
                            :data-state="modelDiagnostic.state"
                            data-testid="apd-model-diagnostic"
                        >
                            {{ modelDiagnosticText }}
                        </p>
                        <p
                            v-if="modelLegacyUnmapped"
                            class="text-xs text-amber-600 dark:text-amber-400"
                            data-testid="apd-model-legacy"
                        >
                            {{
                                t(`${K}modelLegacyUnmapped`, {
                                    provider: modelDraft.provider,
                                    model: modelDraft.model,
                                })
                            }}
                        </p>
                    </div>
                    <p v-if="bothOrNeitherError" class="text-xs text-destructive" role="alert">
                        {{ t(`${K}modelBothOrNeither`) }}
                    </p>
                    <!-- 白名单已退役（Agent ↔ 模型多对一）。存量行的
                         `allowedModels` 只做读取兼容，抽屉不再渲染、校验或提交它。 -->
                    <p
                        v-if="isUnknown('model')"
                        class="text-xs text-muted-foreground"
                        data-testid="apd-model-unknown"
                    >
                        {{ t(`${K}unknownSectionHint`) }}
                    </p>
                    <span
                        v-if="canEdit('model') && modelDirty"
                        class="text-xs text-amber-600 dark:text-amber-400"
                        data-testid="apd-model-unsaved"
                    >
                        {{ t(`${K}unsaved`) }}
                    </span>
                    <div v-if="sectionErrors.model" class="space-y-2">
                        <ErrorBlock :presentation="sectionErrors.model" testid="apd-model-error" />
                        <Button
                            v-if="canEdit('model')"
                            type="button"
                            variant="outline"
                            size="sm"
                            data-testid="apd-model-retry"
                            :disabled="modelSaving"
                            @click="saveModel"
                        >
                            {{ t(`${K}retry`) }}
                        </Button>
                    </div>
                </section>

                <!-- 委派预算（可写；instance 层只读） -->
                <section
                    data-testid="apd-delegation"
                    class="space-y-2"
                    :data-dirty="delegationDirty"
                >
                    <h3 class="text-sm font-medium text-muted-foreground sm:pt-0.5">
                        {{ t(`${K}sectionDelegation`) }}
                    </h3>
                    <p
                        v-if="isUnknown('delegation')"
                        class="text-xs text-muted-foreground"
                        data-testid="apd-delegation-unknown"
                    >
                        {{ t(`${K}unknownSectionHint`) }}
                    </p>
                    <DelegationPolicyFields
                        v-else
                        v-model="delegationDraft"
                        :disabled="!canEdit('delegation')"
                    />
                    <div class="flex items-center gap-2">
                        <Switch
                            v-model="acceptsDelegation"
                            :disabled="
                                !canEdit('delegation') ||
                                delegationSaving ||
                                acceptsDelegationUnknown
                            "
                            data-testid="apd-accepts-delegation"
                        />
                        <div class="min-w-0">
                            <p class="text-sm font-medium">
                                {{ t(`${K}acceptsDelegationLabel`) }}
                            </p>
                            <p
                                v-if="acceptsDelegationUnknown"
                                class="text-xs text-muted-foreground"
                                data-testid="apd-accepts-delegation-unknown"
                            >
                                {{ t(`${K}acceptsDelegationUnknown`) }}
                            </p>
                            <p v-else class="text-xs text-muted-foreground">
                                {{ t(`${K}acceptsDelegationHint`) }}
                            </p>
                        </div>
                    </div>
                    <span
                        v-if="canEdit('delegation') && delegationDirty"
                        class="text-xs text-amber-600 dark:text-amber-400"
                        data-testid="apd-delegation-unsaved"
                    >
                        {{ t(`${K}unsaved`) }}
                    </span>
                    <div v-if="sectionErrors.delegation" class="space-y-2">
                        <ErrorBlock
                            :presentation="sectionErrors.delegation"
                            testid="apd-delegation-error"
                        />
                        <Button
                            v-if="canEdit('delegation')"
                            type="button"
                            variant="outline"
                            size="sm"
                            data-testid="apd-delegation-retry"
                            :disabled="delegationSaving"
                            @click="saveDelegation"
                        >
                            {{ t(`${K}retry`) }}
                        </Button>
                    </div>
                </section>

                <!-- 记忆（可写；instance 层只读）：纯布尔 ⇒ 翻转即写，没有保存按钮。 -->
                <section data-testid="apd-memory" class="space-y-2">
                    <h3 class="text-sm font-medium text-muted-foreground">
                        {{ t(`${K}sectionMemory`) }}
                    </h3>
                    <div class="flex items-center gap-2">
                        <Switch
                            v-model="memoryEnabled"
                            :disabled="!canEdit('memory') || memorySaving"
                            data-testid="apd-memory-switch"
                        />
                        <span
                            class="text-xs text-muted-foreground"
                            data-testid="apd-memory-instant-hint"
                        >
                            {{ memorySaving ? t(`${K}saving`) : t(`${K}memoryInstantHint`) }}
                        </span>
                    </div>
                    <p v-if="memoryTypesMissing" class="text-xs text-muted-foreground">
                        {{ t(`${K}memoryTypesMissing`) }}
                    </p>
                    <div v-if="sectionErrors.memory" class="space-y-2">
                        <ErrorBlock
                            :presentation="sectionErrors.memory"
                            testid="apd-memory-error"
                        />
                        <Button
                            v-if="canEdit('memory') && memoryRetryTarget !== null"
                            type="button"
                            variant="outline"
                            size="sm"
                            data-testid="apd-memory-retry"
                            :disabled="memorySaving"
                            @click="retryMemory"
                        >
                            {{ t(`${K}retry`) }}
                        </Button>
                    </div>
                </section>

                <AgentPrincipalHooksSection
                    :editable="canEdit('hooks')"
                    :advisors="advisors"
                    :fixed-advice-kind="fixedAdviceKind"
                    :fixed-advice-event="fixedAdviceEvent"
                    :advice-ready="adviceReady"
                    :hooks-saving="hooksSaving"
                    :hooks-dirty="hooksDirty"
                    :hooks-error="sectionErrors.hooks"
                    @update:advisors="advisors = $event"
                    @add="addAdvisor"
                    @remove="removeAdvisor"
                    @retry="saveHooks"
                />
                <AgentPrincipalRolesSection
                    :workspace-id="workspaceId"
                    :exec-toggle="execToggle"
                    :exec-granted="execGranted"
                    :exec-switch-disabled="execSwitchDisabled"
                    :exec-toggle-editable="execToggleEditable"
                    :exec-busy="execBusy"
                    :exec-error="execError"
                    :roles-loading="rolesLoading"
                    :roles-error="rolesError"
                    :roles-principal-missing="rolesPrincipalMissing"
                    :roles="roles"
                    :skills-principal="Boolean(skillsPrincipal)"
                    @open-skills="skillsOpen = true"
                    @retry-roles="retryRoles"
                    @set-exec-grant="setExecGrant"
                />
                <!-- 危险区：只有宿主没有自己 disable 入口时才渲染（user 层）。
                     这一块不是语义分区，是页脚动作区 —— 用 div 承接，
                     顶级 <section> 因此只剩 6 组（form-contract F4）。 -->
                <div
                    v-if="showDanger && !readonly && !principal.disabled"
                    data-testid="apd-danger"
                    class="space-y-2 rounded-md border border-destructive/30 p-3"
                >
                    <h3 class="text-sm font-medium text-destructive">
                        {{ t(`${K}sectionDanger`) }}
                    </h3>
                    <p class="text-xs leading-5 text-muted-foreground">
                        {{ t(`${K}disableDesc`) }}
                    </p>
                    <Button
                        type="button"
                        variant="destructive"
                        size="sm"
                        data-testid="apd-disable"
                        @click="disableConfirmOpen = true"
                    >
                        {{ t(`${K}disable`) }}
                    </Button>
                    <ErrorBlock
                        v-if="disableError"
                        :presentation="disableError"
                        testid="apd-disable-error"
                    />
                </div>
                <!-- 三段表单（模型 / 委派 / 钩子）的统一提交点。粘在抽屉底部滚到哪都能提交；
                     分区保存键已删，记忆段仍即时写（它不进这个组）。
                     spacer 紧跟其前：粘性条是覆盖式的（sticky bottom-0），滚到底时会盖住最后一节
                     （真栈实测过「工作区角色」标题被盖掉一半），留一条与条等高的空白让覆盖区落在空处。 -->
                <div
                    v-if="
                        canEdit('persona') ||
                        canEdit('model') ||
                        canEdit('delegation') ||
                        canEdit('hooks')
                    "
                    class="h-14"
                    aria-hidden="true"
                    data-testid="apd-save-bar-spacer"
                />
                <DialogFooter
                    v-if="
                        canEdit('persona') ||
                        canEdit('model') ||
                        canEdit('delegation') ||
                        canEdit('hooks')
                    "
                    class="sticky bottom-0 z-10 flex-col px-4 py-3 sm:justify-end"
                    data-testid="apd-save-bar"
                >
                    <span
                        v-if="pendingSectionCount > 0"
                        class="text-xs text-muted-foreground"
                        data-testid="apd-save-all-hint"
                    >
                        {{ t(`${K}saveAllPending`, { count: pendingSectionCount }) }}
                    </span>
                    <Button
                        type="button"
                        size="sm"
                        data-testid="apd-save-all"
                        :disabled="groupSaveBlocked"
                        @click="saveDirtySections"
                    >
                        {{ groupSaving ? t(`${K}saving`) : t(`${K}saveAll`) }}
                    </Button>
                </DialogFooter>
            </div>

            <AlertDialog
                :open="disableConfirmOpen"
                @update:open="(value: boolean) => !value && (disableConfirmOpen = false)"
            >
                <AlertDialogContent
                    data-testid="apd-disable-confirm"
                    class="max-h-[85vh] overflow-y-auto"
                >
                    <AlertDialogHeader>
                        <AlertDialogTitle>
                            {{ t(`${K}disableConfirmTitle`, { name: principal?.name ?? "" }) }}
                        </AlertDialogTitle>
                        <AlertDialogDescription>
                            {{ t(`${K}disableConfirmDesc`) }}
                        </AlertDialogDescription>
                    </AlertDialogHeader>
                    <AlertDialogFooter>
                        <AlertDialogCancel :disabled="disabling">
                            {{ t(`${K}cancel`) }}
                        </AlertDialogCancel>
                        <!-- 不用 AlertDialogAction：它无条件关弹窗；失败要留在原地呈现错误面。 -->
                        <Button
                            type="button"
                            variant="destructive"
                            data-testid="apd-disable-confirm-commit"
                            :disabled="disabling"
                            @click="confirmDisable"
                        >
                            {{ disabling ? t(`${K}disabling`) : t(`${K}disable`) }}
                        </Button>
                    </AlertDialogFooter>
                </AlertDialogContent>
            </AlertDialog>

            <!--  §17.4：离开策略 —— 有未保存草稿时关抽屉要先确认。 -->
            <AlertDialog
                :open="unsavedConfirmOpen"
                @update:open="(value: boolean) => !value && (unsavedConfirmOpen = false)"
            >
                <AlertDialogContent data-testid="apd-unsaved-confirm">
                    <AlertDialogHeader>
                        <AlertDialogTitle>{{ t(`${K}unsavedConfirmTitle`) }}</AlertDialogTitle>
                        <AlertDialogDescription>
                            {{ t(`${K}unsavedConfirmDesc`) }}
                        </AlertDialogDescription>
                    </AlertDialogHeader>
                    <AlertDialogFooter>
                        <AlertDialogCancel data-testid="apd-unsaved-keep">
                            {{ t(`${K}unsavedKeep`) }}
                        </AlertDialogCancel>
                        <Button
                            type="button"
                            variant="destructive"
                            data-testid="apd-unsaved-discard"
                            @click="discardAndClose"
                        >
                            {{ t(`${K}unsavedDiscard`) }}
                        </Button>
                    </AlertDialogFooter>
                </AlertDialogContent>
            </AlertDialog>

            <!--
                **换页**用的离开确认。与上面那条（关抽屉）刻意分成两个对话框：
                动作不同（关窗 vs 换页），用户的选择也不同；共用 `unsavedDraft` 一个真源保证
                「有没有草稿」不会两条路径各判一次。两个 testid 各自独立，互不串。
            -->
            <AlertDialog
                :open="routeLeaveOpen"
                @update:open="(value: boolean) => !value && keepRouteHere()"
            >
                <AlertDialogContent data-testid="settings-leave-confirm">
                    <AlertDialogHeader>
                        <AlertDialogTitle>{{ t("settings.ia.leaveDraftTitle") }}</AlertDialogTitle>
                        <AlertDialogDescription>
                            {{
                                t("settings.ia.leaveDraftDesc", {
                                    domains: routeLeaveLabels.join(" / "),
                                })
                            }}
                        </AlertDialogDescription>
                    </AlertDialogHeader>
                    <AlertDialogFooter>
                        <AlertDialogCancel data-testid="settings-leave-keep" @click="keepRouteHere">
                            {{ t("settings.ia.leaveDraftKeep") }}
                        </AlertDialogCancel>
                        <Button
                            type="button"
                            variant="destructive"
                            data-testid="settings-leave-discard"
                            @click="discardAndLeave"
                        >
                            {{ t("settings.ia.leaveDraftDiscard") }}
                        </Button>
                    </AlertDialogFooter>
                </AlertDialogContent>
            </AlertDialog>
        </DialogContent>
    </Dialog>

    <InstanceAgentSkillsDialog
        v-if="skillsOpen && skillsPrincipal"
        :open="true"
        :principal="skillsPrincipal"
        @update:open="skillsOpen = $event"
    />
</template>

<style scoped>
/* config 档（768px）下 agent 配置弹窗改成「标签列 + 内容列」两列布局 —— 7.5rem 标签列，
   其余子项统一落第二列；<640px 仍是单列堆叠，与旧 512px 形态一致（不引入新断点语义）。 */
@media (min-width: 40rem) {
    .apd-two-col {
        display: grid;
        grid-template-columns: 7.5rem minmax(0, 1fr);
        column-gap: 1.5rem;
        row-gap: 0.5rem;
    }

    .apd-two-col > :not(h3) {
        grid-column: 2;
    }
}
</style>
