/**
 * 主体详情抽屉的**工作副本与派生态**：模型三段的草稿/基线、诊断与合法性、分区可写性。
 *
 * <p>从 `AgentPrincipalDetailDrawer.vue` 的 `<script>` 整段外移（模板一行未动）：
 * 纯函数与 computed 原样搬家，副作用（打开/切换主体时的重置 watch）一并带上，
 * 依赖通过 ctx 注入，组件仍是唯一状态宿主。</p>
 */
import { computed, reactive, ref, watch } from "vue";
import type { ComputedRef } from "vue";
import type { useI18n } from "vue-i18n";
import type { DelegationPolicyValue } from "./delegationPolicyValue";
import type { HookAdvisorDraft } from "./AgentPrincipalHooksSection.vue";
import type { AgentModelBindingDraft } from "./AgentModelBindingFields.vue";
import type {
    AgentPrincipalDetail,
    AgentPrincipalDetailSection,
} from "./AgentPrincipalDetailDrawer.vue";
import type { AgentRoleBinding } from "../../composables/api";
import type { ErrorPresentation } from "../../lib/errorMessages";

/** chat 连接的最小结构（与状态 store 的 providerConnections 元素同形）。 */
export interface ChatConnectionLike {
    id: string;
    providerId: string;
    label?: string;
    connectionKey?: string;
}

/** 抽屉 props 中本模块实际读到的字段。 */
interface DrawerProps {
    open: boolean;
    readonly?: boolean;
    editableSections: AgentPrincipalDetailSection[];
    unknownSections: AgentPrincipalDetailSection[];
    advisorKinds?: string[];
    advisorEvents?: string[];
    principal: AgentPrincipalDetail | null;
}

interface DraftStateContext {
    props: DrawerProps;
    t: ReturnType<typeof useI18n>["t"];
    K: string;
    chatConnections: ComputedRef<ChatConnectionLike[]>;
    resolveConnectionId: (provider: string, model: string) => string;
    loadRoles: () => Promise<void>;
    readMemoryEnabled: (policy: Record<string, unknown> | null) => boolean;
    parseDelegationPolicy: (doc: Record<string, unknown> | null) => DelegationPolicyValue;
}

export function useAgentPrincipalDetailDraftState(ctx: DraftStateContext) {
    const { props, t, K, chatConnections, resolveConnectionId, loadRoles } = ctx;
    const readMemoryEnabledImpl = ctx.readMemoryEnabled;
    const parseDelegationPolicyImpl = ctx.parseDelegationPolicy;

    interface ModelDraft {
        provider: string;
        /** 本地挑模型用的连接；wire 仍然只写 provider + model。 */
        connectionId: string;
        model: string;
    }

    const modelDraft = reactive<ModelDraft>({
        provider: "",
        connectionId: "",
        model: "",
    });
    const modelBaseline = ref("");
    const delegationDraft = ref<DelegationPolicyValue>({ maxCount: null, maxDepth: null });
    const delegationBaseline = ref<DelegationPolicyValue>({ maxCount: null, maxDepth: null });
    const acceptsDelegation = ref(true);
    const acceptsDelegationBaseline = ref(true);
    /** Unknown list projections must not claim the default consent is the stored value. */
    const acceptsDelegationUnknown = computed(
        () => props.principal != null && props.principal.acceptsDelegation === undefined,
    );
    const memoryEnabled = ref(false);
    const memoryBaseline = ref(false);
    const advisors = ref<HookAdvisorDraft[]>([]);
    const advisorsBaseline = ref("");
    // 固定组合的可用性只认 CP 注入的能力面，不再提供任意 kind/on 输入。
    /**
     * the current hook write contract is one fixed pair — "审批请求 →
     * 生成建议". notify_human belongs to the automation channel, not this hooks
     * document, so it is shown as unavailable instead of being written as a fake
     * subscription. The two capability sets still come from the host snapshot.
     */
    const HOOK_ADVICE_KIND = "guard";
    const HOOK_APPROVAL_EVENT = "approval.requested";
    const fixedAdviceKind = computed(() =>
        (props.advisorKinds ?? []).includes(HOOK_ADVICE_KIND) ? HOOK_ADVICE_KIND : "",
    );
    const fixedAdviceEvent = computed(() =>
        (props.advisorEvents ?? []).includes(HOOK_APPROVAL_EVENT) ? HOOK_APPROVAL_EVENT : "",
    );
    const adviceReady = computed(() => Boolean(fixedAdviceKind.value && fixedAdviceEvent.value));
    const memoryRetryTarget = ref<boolean | null>(null);
    const roles = ref<AgentRoleBinding[] | null>(null);
    const rolesError = ref<ErrorPresentation | null>(null);
    const rolesLoading = ref(false);
    const skillsOpen = ref(false);
    const skillsPrincipal = computed(() =>
        props.principal ? { id: props.principal.principalId, name: props.principal.name } : null,
    );
    const sectionErrors = reactive<{
        model: ErrorPresentation | null;
        delegation: ErrorPresentation | null;
        memory: ErrorPresentation | null;
        hooks: ErrorPresentation | null;
    }>({ model: null, delegation: null, memory: null, hooks: null });
    const disableConfirmOpen = ref(false);
    const disabling = ref(false);
    const disableError = ref<ErrorPresentation | null>(null);
    const modelSaving = ref(false);
    const delegationSaving = ref(false);
    const memorySaving = ref(false);
    const hooksSaving = ref(false);
    /** instance exec switch state (declared here so {@link resetDrafts} can clear it). */
    const execBusy = ref(false);
    const execError = ref<ErrorPresentation | null>(null);
    function isPlainRecord(raw: unknown): raw is Record<string, unknown> {
        return typeof raw === "object" && raw !== null && !Array.isArray(raw);
    }
    /** fail-closed：hooks 文档 → advisor 行（非对象/畸形行丢弃，与 CP 解析口径一致）。 */
    function parseAdvisors(doc: Record<string, unknown> | null): HookAdvisorDraft[] {
        const raw = doc?.advisors;
        if (!Array.isArray(raw)) return [];
        return raw.flatMap((entry) => {
            if (!isPlainRecord(entry) || typeof entry.kind !== "string") return [];
            const on = Array.isArray(entry.on)
                ? entry.on.filter((action): action is string => typeof action === "string")
                : [];
            return [{ kind: entry.kind, on }];
        });
    }

    function snapshotModel(draft: ModelDraft): string {
        // 连接只是挑选态，不进快照 —— 换个等价连接不算脏。
        return JSON.stringify([draft.provider.trim(), draft.model.trim()]);
    }

    function resetDrafts() {
        const principal = props.principal;
        // **不能因为「没有主体」就 early-return**。抽屉是常驻挂载的（`open=false` 时
        // 仍在 setup 里注册路由离开守卫），若基线停在初值 `""` 而工作副本是空对象快照
        // `["","",[]]`，`modelDirty` / `hooksDirty` 会恒为 true ⇒ 离开守卫以为有草稿、挂起导航，
        // 而确认框只在 `DialogContent`（抽屉打开时）里渲染 ⇒ 决策 Promise 永不 settle，整条全局
        // 导航在 /members 上全部失灵。无主体时就按「空主体」重置，工作副本与基线必须相等。
        modelDraft.provider = principal?.defaultModelProvider ?? "";
        modelDraft.model = principal?.defaultModelName ?? "";
        modelDraft.connectionId = resolveConnectionId(modelDraft.provider, modelDraft.model);
        modelBaseline.value = snapshotModel(modelDraft);
        delegationDraft.value = parseDelegationPolicyImpl(principal?.delegationPolicy ?? null);
        delegationBaseline.value = { ...delegationDraft.value };
        acceptsDelegation.value = principal?.acceptsDelegation ?? true;
        acceptsDelegationBaseline.value = acceptsDelegation.value;
        memoryEnabled.value = readMemoryEnabledImpl(principal?.contextPolicy ?? null);
        memoryBaseline.value = memoryEnabled.value;
        advisors.value = parseAdvisors(principal?.hooks ?? null);
        advisorsBaseline.value = JSON.stringify(advisors.value);
        memoryRetryTarget.value = null;
        sectionErrors.model = null;
        sectionErrors.delegation = null;
        sectionErrors.memory = null;
        sectionErrors.hooks = null;
        disableError.value = null;
        execError.value = null;
    }

    // 打开或切换目标时重置工作副本；await 后回填一律走守卫（vue skill 硬约束：抽屉可能已被关掉）。
    watch(
        [() => props.open, () => props.principal?.principalId],
        () => {
            // 关闭态/无主体也要重置一次（见 resetDrafts 注释）——工作副本与基线必须
            // 始终同源，否则 dirty 会在抽屉根本没打开时成立，离开守卫随之悬挂。
            resetDrafts();
            skillsOpen.value = false;
            if (props.open && props.principal) {
                loadRoles();
            }
        },
        { immediate: true },
    );

    // ---- 分区可写性 ---------------------------------------------------------------------------

    const canEdit = (section: AgentPrincipalDetailSection): boolean =>
        !props.readonly && props.editableSections.includes(section);

    const isUnknown = (section: AgentPrincipalDetailSection): boolean =>
        props.unknownSections.includes(section);

    // ---- 分区 dirty / 校验 --------------------------------------------------------------------

    const bothOrNeitherError = computed(() => {
        const providerBlank = modelDraft.provider.trim() === "";
        const modelBlank = modelDraft.model.trim() === "";
        return providerBlank !== modelBlank;
    });

    const modelDirty = computed(() => snapshotModel(modelDraft) !== modelBaseline.value);
    const modelValid = computed(() => !bothOrNeitherError.value);
    const modelSaveBlocked = computed(
        () => props.readonly || !modelDirty.value || !modelValid.value || modelSaving.value,
    );

    /** the child owns the persona draft/history; the drawer only asks its save state. */
    const personaSection = ref<{
        dirty: boolean;
        valid: boolean;
        saving: boolean;
        save: () => Promise<void>;
    } | null>(null);
    const personaDirty = computed(() => personaSection.value?.dirty === true);

    /** 当前 provider 名下的可用 chat 连接（诊断徽标口径，和建会话时后端现查的那组同源）。 */
    const modelProviderConnections = computed(() =>
        chatConnections.value.filter((item) => item.providerId === modelDraft.provider.trim()),
    );

    /**
     * 连接诊断三态。文案对应后端真实后果 —— 建会话时
     * SessionService.bindProviderConnection 按 provider 现查可用 chat 连接：0 条 ⇒ 400
     * 创建会话本身不再失败；恰 1 条会在发送时使用，≥2 条会在发送时产生
     * PROVIDER_CONNECTION_AMBIGUOUS。
     * （detail: "Multiple usable chat connections (N); pass providerConnectionId explicitly"）。
     */
    const modelDiagnostic = computed<null | {
        state: "none" | "single" | "ambiguous";
        count: number;
        name: string;
    }>(() => {
        const provider = modelDraft.provider.trim();
        if (!provider) return null;
        const candidates = modelProviderConnections.value;
        if (candidates.length === 0) return { state: "none", count: 0, name: "" };
        if (candidates.length === 1) {
            const only = candidates[0]!;
            return {
                state: "single",
                count: 1,
                name: only.label || only.connectionKey || provider,
            };
        }
        return { state: "ambiguous", count: candidates.length, name: "" };
    });

    const modelDiagnosticText = computed(() => {
        const diagnostic = modelDiagnostic.value;
        if (!diagnostic) return "";
        if (diagnostic.state === "single")
            return t(K + "modelDiagnosticSingle", { name: diagnostic.name });
        if (diagnostic.state === "ambiguous") {
            return t(K + "modelDiagnosticAmbiguous", { count: diagnostic.count });
        }
        return t(K + "modelDiagnosticNone", { provider: modelDraft.provider.trim() });
    });

    /** 存量裸串：有 provider+model 但映射不到任何可见连接 ⇒ 只警示（保留原值可继续保存）。 */
    const modelLegacyUnmapped = computed(
        () =>
            Boolean(modelDraft.provider.trim() && modelDraft.model.trim()) &&
            modelDraft.connectionId === "",
    );

    /** 存量意图：让组件把 provider+model 预填到三段（映射不到就留空，另显示「当前：…」）。 */
    const modelIntent = computed(() =>
        props.principal?.defaultModelProvider && props.principal?.defaultModelName
            ? {
                  provider: props.principal.defaultModelProvider,
                  model: props.principal.defaultModelName,
              }
            : null,
    );

    /** AgentModelBindingFields 草稿（restrict 在详情抽屉不使用）。 */
    const modelBinding = computed<AgentModelBindingDraft>({
        get: () => ({
            provider: modelDraft.provider,
            connectionId: modelDraft.connectionId,
            model: modelDraft.model,
            restrict: false,
        }),
        set: (value) => {
            modelDraft.provider = value.provider;
            modelDraft.connectionId = value.connectionId;
            modelDraft.model = value.model;
        },
    });

    return {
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
        modelProviderConnections,
        modelSaveBlocked,
        modelSaving,
        modelValid,
        parseAdvisors,
        personaDirty,
        personaSection,
        resetDrafts,
        roles,
        rolesError,
        rolesLoading,
        sectionErrors,
        skillsOpen,
        skillsPrincipal,
        snapshotModel,
    };
}
