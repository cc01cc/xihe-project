/**
 * 主体详情抽屉的**分区保存动作**：模型 / 委派 / 记忆 / 钩子的保存与重置、危险区的禁用确认。
 *
 * <p>从 `AgentPrincipalDetailDrawer.vue` 的 `<script>` 整段外移（模板一行未动）：
 * 草稿 state 仍由组件持有并通过 ctx 传入，判定顺序（脏 → 合法 → 提交 → 重读）原样搬家。</p>
 */
import { watch } from "vue";
import type { ComputedRef, Ref } from "vue";
import { toast } from "vue-sonner";
import type { RuntimeTranslate } from "../../i18n/useT";
import { api, type AgentPrincipalUpdateBody } from "../../composables/api";
import type { ErrorPresentation } from "../../lib/errorMessages";
import type { DelegationPolicyValue } from "./delegationPolicyValue";
import type { HookAdvisorDraft } from "./AgentPrincipalHooksSection.vue";

/** 与 `.vue` 内 `interface ModelDraft` 同形（结构类型，直接兼容）。 */
interface ModelDraft {
    provider: string;
    connectionId: string;
    model: string;
}

/** 抽屉 props 中本模块实际读到的字段。 */
interface DrawerProps {
    open: boolean;
    principal: {
        principalId: string;
        hooks?: { advisors?: unknown[] } | null;
        memoryEnabled?: boolean | null;
        capabilitySource?: string | null;
        delegationPolicy?: unknown;
        contextPolicy?: Record<string, unknown> | null;
    } | null;
    workspaceId?: string | null;
    readonly?: boolean;
    advisorKinds?: string[];
    advisorEvents?: string[];
    editableSections?: string[];
}

export interface ActionsContext {
    props: DrawerProps;
    t: RuntimeTranslate;
    K: string;
    emit(event: "changed", payload: unknown): void;
    modelDraft: ModelDraft;
    modelBaseline: Ref<string>;
    modelSaving: Ref<boolean>;
    modelSaveBlocked: ComputedRef<boolean>;
    sectionErrors: {
        model: ErrorPresentation | null;
        delegation: ErrorPresentation | null;
        memory: ErrorPresentation | null;
        hooks: ErrorPresentation | null;
    };
    delegationDraft: Ref<DelegationPolicyValue>;
    delegationBaseline: Ref<DelegationPolicyValue>;
    delegationSaving: Ref<boolean>;
    delegationSaveBlocked: ComputedRef<boolean>;
    acceptsDelegation: Ref<boolean>;
    acceptsDelegationBaseline: Ref<boolean>;
    acceptsDelegationUnknown: ComputedRef<boolean>;
    memoryEnabled: Ref<boolean>;
    memoryBaseline: Ref<boolean>;
    memorySaving: Ref<boolean>;
    memoryDirty: ComputedRef<boolean>;
    memoryRetryTarget: Ref<boolean | null>;
    advisors: Ref<HookAdvisorDraft[]>;
    advisorsBaseline: Ref<string>;
    hooksSaving: Ref<boolean>;
    hooksSaveBlocked: ComputedRef<boolean>;
    fixedAdviceKind: ComputedRef<string>;
    fixedAdviceEvent: ComputedRef<string>;
    adviceReady: ComputedRef<boolean>;
    disabling: Ref<boolean>;
    disableError: Ref<ErrorPresentation | null>;
    disableConfirmOpen: Ref<boolean>;
    principalGuard: (principalId: string) => boolean;
    resolveConnectionId: (provider: string, model: string) => string;
    snapshotModel: (draft: ModelDraft) => string;
    parseAdvisors: (doc: Record<string, unknown> | null) => HookAdvisorDraft[];
    parseDelegationPolicy: (doc: Record<string, unknown> | null) => DelegationPolicyValue;
    buildDelegationPolicy: (value: DelegationPolicyValue) => Record<string, unknown> | null;
    mergeMemoryEnabled: (
        policy: Record<string, unknown> | null,
        next: boolean,
    ) => Record<string, unknown>;
    sectionError: (cause: unknown, fallback: string) => ErrorPresentation;
}

export function useAgentPrincipalDetailActions(ctx: ActionsContext) {
    const {
        props,
        t,
        K,
        emit,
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
    } = ctx;

    async function saveModel() {
        const principalId = props.principal?.principalId;
        if (!principalId || modelSaveBlocked.value) return;
        modelSaving.value = true;
        sectionErrors.model = null;
        const baseline = JSON.parse(modelBaseline.value) as [string, string];
        try {
            const provider = modelDraft.provider.trim();
            const model = modelDraft.model.trim();
            const body: AgentPrincipalUpdateBody = {
                ...(provider !== baseline[0] ? { defaultModelProvider: provider || null } : {}),
                ...(model !== baseline[1] ? { defaultModelName: model || null } : {}),
            };
            const view = await api.updateAgentPrincipal(principalId, body);
            // 守卫：等待期间可能已关闭抽屉/切换主体 —— 不回填就能把旧抽屉复活（vue skill 硬约束）。
            if (!principalGuard(principalId)) return;
            modelDraft.provider = view.defaultModelProvider ?? "";
            modelDraft.model = view.defaultModelName ?? "";
            modelDraft.connectionId = resolveConnectionId(modelDraft.provider, modelDraft.model);
            modelBaseline.value = snapshotModel(modelDraft);
            emit("changed", {
                principalId,
                defaultModelProvider: view.defaultModelProvider,
                defaultModelName: view.defaultModelName,
            });
            toast.success(t(K + "modelSaved"));
        } catch (cause) {
            if (principalGuard(principalId)) {
                sectionErrors.model = sectionError(cause, t(K + "saveFailed"));
            }
        } finally {
            modelSaving.value = false;
        }
    }

    function resetModel() {
        const baseline = JSON.parse(modelBaseline.value) as [string, string];
        modelDraft.provider = baseline[0];
        modelDraft.model = baseline[1];
        modelDraft.connectionId = resolveConnectionId(modelDraft.provider, modelDraft.model);
        sectionErrors.model = null;
    }

    async function saveDelegation() {
        const principalId = props.principal?.principalId;
        if (!principalId || delegationSaveBlocked.value) return;
        delegationSaving.value = true;
        sectionErrors.delegation = null;
        try {
            const body: AgentPrincipalUpdateBody = {
                delegationPolicy: buildDelegationPolicy(delegationDraft.value),
            };
            // PATCH is additionalProperties:false with absent = untouched. Send consent only when
            // the projection carried it and the user actually changed it; an unknown row must not
            // overwrite the stored value with the UI default.
            if (
                !acceptsDelegationUnknown.value &&
                acceptsDelegation.value !== acceptsDelegationBaseline.value
            ) {
                body.acceptsDelegation = acceptsDelegation.value;
            }
            const view = await api.updateAgentPrincipal(principalId, body);
            if (!principalGuard(principalId)) return;
            delegationDraft.value = parseDelegationPolicy(view.delegationPolicy);
            delegationBaseline.value = { ...delegationDraft.value };
            acceptsDelegation.value = view.acceptsDelegation;
            acceptsDelegationBaseline.value = view.acceptsDelegation;
            emit("changed", {
                principalId,
                delegationPolicy: view.delegationPolicy,
                acceptsDelegation: view.acceptsDelegation,
            });
            toast.success(t(K + "delegationSaved"));
        } catch (cause) {
            if (principalGuard(principalId)) {
                sectionErrors.delegation = sectionError(cause, t(K + "saveFailed"));
            }
        } finally {
            delegationSaving.value = false;
        }
    }

    /**
     * 记忆是**纯布尔**开关，翻转即写，没有保存按钮（§17.2 布尔控件的提交点就是它自己）。
     * 失败必须回滚开关并留下重试入口 —— 否则界面显示的值和库里的值会分叉。
     */
    async function commitMemory() {
        const principalId = props.principal?.principalId;
        if (!principalId || props.readonly || memorySaving.value || !memoryDirty.value) return;
        const attempted = memoryEnabled.value;
        memorySaving.value = true;
        sectionErrors.memory = null;
        try {
            // PATCH 是整对象替换 ⇒ 必须与现值合并后发送（memoryPolicy.mergeMemoryEnabled 是唯一口径）。
            const merged = mergeMemoryEnabled(props.principal?.contextPolicy ?? null, attempted);
            const body: AgentPrincipalUpdateBody = { contextPolicy: merged };
            const view = await api.updateAgentPrincipal(principalId, body);
            if (!principalGuard(principalId)) return;
            memoryBaseline.value = attempted;
            memoryRetryTarget.value = null;
            emit("changed", { principalId, contextPolicy: view.contextPolicy });
            toast.success(t(K + "memorySaved"));
        } catch (cause) {
            if (principalGuard(principalId)) {
                memoryEnabled.value = memoryBaseline.value;
                memoryRetryTarget.value = attempted;
                sectionErrors.memory = sectionError(cause, t(K + "saveFailed"));
            }
        } finally {
            memorySaving.value = false;
        }
    }

    function retryMemory() {
        const target = memoryRetryTarget.value;
        memoryRetryTarget.value = null;
        if (target === null) return;
        memoryEnabled.value = target;
    }

    // 基线回填与开关写入同 tick ⇒ dirty 立刻归零，watch 不会自激成死循环。
    watch(memoryEnabled, () => {
        void commitMemory();
    });

    function addAdvisor() {
        if (!adviceReady.value) return;
        if (advisors.value.some((advisor) => advisor.kind === fixedAdviceKind.value)) return;
        advisors.value.push({ kind: fixedAdviceKind.value, on: [fixedAdviceEvent.value] });
    }

    function removeAdvisor(index: number) {
        advisors.value = advisors.value.filter((_, current) => current !== index);
    }

    async function saveHooks() {
        const principalId = props.principal?.principalId;
        if (!principalId || hooksSaveBlocked.value) return;
        hooksSaving.value = true;
        sectionErrors.hooks = null;
        try {
            const body: AgentPrincipalUpdateBody = {
                hooks: advisors.value.length ? { advisors: advisors.value } : null,
            };
            const view = await api.updateAgentPrincipal(principalId, body);
            if (!principalGuard(principalId)) return;
            advisors.value = parseAdvisors(view.hooks);
            advisorsBaseline.value = JSON.stringify(advisors.value);
            emit("changed", { principalId, hooks: view.hooks });
            toast.success(t(K + "hooksSaved"));
        } catch (cause) {
            if (principalGuard(principalId)) {
                sectionErrors.hooks = sectionError(cause, t(K + "saveFailed"));
            }
        } finally {
            hooksSaving.value = false;
        }
    }

    async function confirmDisable() {
        const principalId = props.principal?.principalId;
        if (!principalId || disabling.value) return;
        disabling.value = true;
        disableError.value = null;
        try {
            await api.disableAgentPrincipal(principalId);
            if (!principalGuard(principalId)) return;
            emit("changed", { principalId, disabled: true });
            toast.success(t(K + "disabled"));
            disableConfirmOpen.value = false;
        } catch (cause) {
            if (principalGuard(principalId)) {
                disableError.value = sectionError(cause, t(K + "disableFailed"));
            }
        } finally {
            disabling.value = false;
        }
    }

    return {
        addAdvisor,
        commitMemory,
        confirmDisable,
        removeAdvisor,
        resetModel,
        retryMemory,
        saveDelegation,
        saveHooks,
        saveModel,
    };
}
