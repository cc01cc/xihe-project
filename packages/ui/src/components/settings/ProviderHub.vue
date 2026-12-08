<script setup lang="ts">
import ProviderConnectionDetail from "./ProviderConnectionDetail.vue";
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { createProviderHubLabels, createVerifyTimeoutWatcher } from "./providerHubUx";
import { request } from "../../composables/api";
import { toast } from "vue-sonner";
import { logger } from "../../lib/logger";
import type { ProviderCatalog, CatalogModel } from "../../types/provider";
import { parseLlmProfileValue } from "../../services/llmProviderProfile";
import { Alert, AlertAction, AlertDescription } from "../ui/alert";
import type { CredentialSummary } from "../../types";
import { Button } from "../ui/button";
import { AlertTriangle, Search } from "@lucide/vue";
import {
    chatModelNamesOf,
    inspectModelDiscoveryUrl,
    type ConnectionTypeImpact,
    type DeleteImpact,
} from "../../services/providerConnectionService";
import { useConfigStore } from "../../stores/config";
import {
    listVisibleTemplates,
    readTemplateConfig,
    type TemplateOption,
} from "../../services/apiRequestTemplates";
import {
    discoveryLabelOf as discoveryOptionLabelOf,
    providerHubDiscoveryOptions,
} from "./provider-hub/providerHubDisplay";
import ProviderModelPickerDialog from "./provider-hub/ProviderModelPickerDialog.vue";
import ProviderConnectionFormDialog from "./provider-hub/ProviderConnectionFormDialog.vue";
import type { ProviderResourceLimitsDraft } from "./provider-hub/ProviderConnectionFormDialog.vue";
import ProviderConnectionList from "./provider-hub/ProviderConnectionList.vue";
import ProviderDeleteDialog from "./provider-hub/ProviderDeleteDialog.vue";
import { useProviderModelBindings } from "./provider-hub/useProviderModelBindings";
import { useProviderConnections } from "./provider-hub/useProviderConnections";
import type {
    ProviderConnection,
    ProviderDefinition,
    ProviderScope,
} from "../../types/providerConnection";

const props = withDefaults(
    defineProps<{
        /** 连接归属层：用户层建 USER、实例层建 INSTANCE。 */
        scope: ProviderScope;
        /**
         * 本组件读写哪一层 `model-config` 配置（默认身份 `profile`、按模型采样参数、
         * 连接默认模板与按模型绑定）。
         *
         * <p>task-284（D-1140）：默认 `user` 保持既有挂载不变；实例层显式传 `"instance"`，
         * 于是两层共用<b>同一个组件与同一套数据流</b>，差别只在两处词表（层 / 连接归属三态）。</p>
         *
         * <p>只允许这两个值：`model-config` 域的设置层矩阵里本来就只有 instance / user
         * （`lib/settingsIa.ts`）；类型收窄在这里，比在调用点做 `as` 更能挡住「顺手接到
         * workspace-default」。</p>
         */
        layer?: "instance" | "user";
        workspaceId?: string;
        readonly?: boolean;
    }>(),
    {
        layer: "user",
        readonly: false,
    },
);

const emit = defineEmits<{
    /**
     * task-26：接进设置页离开守卫的**同一套**域级 dirty 通道（`ConfigLayerPanels.onDomainDirty`
     * 聚合表），不是第二套 dirty 状态。本组件只在「按模型采样参数草稿」存在时发 true。
     */
    dirty: [dirty: boolean];
}>();

const { t } = useI18n();
const { statusLabel, statusClass } = createProviderHubLabels(t);

/**
 * BL-476 L1 pilot: options for the `Select` that replaced the native select
 * bound to `form.modelDiscovery`. reka's `SelectValue` can only read
 * labels from items that have been mounted (i.e. after the popup opened once),
 * so the trigger renders its label from this same list through the
 * `SelectValue` slot — one source for both the options and the closed state.
 */
const discoveryOptions = computed<ReturnType<typeof providerHubDiscoveryOptions>>(() =>
    providerHubDiscoveryOptions(t),
);

/** F-07：`modelDiscovery` 是 CP 机器值（curated/...），展示必须走同一份选项标签。 */
function discoveryLabelOf(mode: ProviderDefinition["modelDiscovery"]): string {
    return discoveryOptionLabelOf(discoveryOptions.value, mode);
}

const discoveryLabel = computed(() => discoveryLabelOf(form.modelDiscovery));

// PLAN-0523 T3.5: single-source connection list lives in the config store.
const configStore = useConfigStore(),
    providers = ref<ProviderDefinition[]>([]),
    connections = computed<ProviderConnection[]>(() => configStore.providerConnections),
    search = ref("");

// PLAN-0523 T3.2: layer-scope default identity (profile) and per-model
// sampling params, both read/written on the current scope layer's
// model-config domain. The default connection is pinned to the top of the
// list; a stored profile whose connection is no longer visible renders as an
// amber "kept" entry (drift, spec/ui-surfaces.md S2).
/**
 * task-284（D-1140）：本组件在用户层与实例层**同一个挂载点**（ConfigLayerPanels 一处 `ProviderHub`）。
 * `layer` 由父组件按当前设置层传入，读写都落该层 —— 原来这里硬编码 `"user"`，实例层因此只能挂一个
 * 3 字段面板（D-1140 判定的缺陷原始形态）。
 *
 * 注意两根轴别混：连接自身的 `scope`（ProviderConnection.scope = USER/WORKSPACE/INSTANCE）描述
 * 「这条连接属于谁」，`layer` 描述「这份配置写在哪一层」。
 */
const currentLayer = computed(() => props.layer),
    layerLlmEntries = computed<Record<string, string>>(
        () => configStore.layerConfig[currentLayer.value]?.["model-config"] ?? {},
    ),
    storedProfile = computed(() => parseLlmProfileValue(layerLlmEntries.value.profile)),
    defaultConnection = computed(() => {
        const profile = storedProfile.value;
        if (!profile) return null;
        return (
            connections.value.find(
                (item) =>
                    item.providerId === profile.providerId &&
                    item.connectionKey === profile.connectionKey,
            ) ?? null
        );
    }),
    driftedProfile = computed(() =>
        storedProfile.value && !defaultConnection.value ? storedProfile.value : null,
    );
const loading = ref(false),
    modalOpen = ref(false),
    formOpen = ref(false);
const selectedProvider = ref<ProviderDefinition | null>(null),
    editingConnection = ref<ProviderConnection | null>(null);
/**
 * PLAN-0622：连接级资源限额由 `ConnectionResourceLimits` 组件收集（它从 `editingConnection`
 * 初始化并上抛变更），保存时随 PATCH 合并；`null` = 还没收到组件值（新建连接时为 null）。
 */
const resourceLimits = ref<{
    maxInflight: number | null;
    maxQueue: number | null;
    windowTokenBudget: number | null;
    windowSeconds: number | null;
    modelLimits: Array<{
        provider: string;
        model: string;
        maxInflight?: number | null;
        windowTokenBudget?: number | null;
        windowSeconds?: number | null;
    }>;
} | null>(null);
/** 限额表单的校验结论由子组件暴露（`hasError`），保存前读一次，非法就不发请求。 */
const limitsRef = ref<InstanceType<typeof ProviderConnectionFormDialog> | null>(null);
const formScope = ref<ProviderScope>(props.scope),
    saving = ref(false),
    savingConnection = ref(false),
    verifyingId = ref<string | null>(null);
const pickerSearch = ref("");
const selectedConnectionId = ref<string | null>(null);
const detailRef = ref<InstanceType<typeof ProviderConnectionDetail> | null>(null);
const modelCatalogs = ref<Record<string, ProviderCatalog>>({});
const modelsError = ref(false);
const modelsErrorMessage = ref("");
const modelsLoadedOnce = ref(false);
const storedModelParams = computed<
    Record<string, { maxTokens?: number; temperature?: number; timeout?: number }>
>(() => {
    try {
        const parsed: unknown = JSON.parse(layerLlmEntries.value.modelParams ?? "{}");
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return {};
        return parsed as Record<
            string,
            { maxTokens?: number; temperature?: number; timeout?: number }
        >;
    } catch {
        return {};
    }
});
const templateOptions = ref<TemplateOption[]>([]);
const ownerTemplateEntries = ref<Record<string, string>>({});
const userTemplateEntries = ref<Record<string, string>>({});
const bindingBusy = ref(false);
const typeImpact = ref<ConnectionTypeImpact | null>(null);
const confirmedTypeChange = ref(false);
const targetDefaultKey = ref("");
const credentialChoice = ref<"keep" | "bind" | "inline">("inline");
const credentialOptions = ref<CredentialSummary[]>([]);
const credentialsLoading = ref(false);
const credentialsError = ref("");
const verifyingForm = ref(false);
const verifyTimeouts = createVerifyTimeoutWatcher();
// PLAN-0505: 删除走「预览 → 二次确认（展示数量）→ 删除 → 回显」流。
const deleteTarget = ref<ProviderConnection | null>(null),
    deleteImpact = ref<DeleteImpact | null>(null),
    deleteImpactLoading = ref(false),
    deleting = ref(false),
    deleteError = ref("");
const form = reactive({
    label: "",
    apiKey: "",
    credentialId: "",
    baseUrl: "",
    connectionKey: "default",
    modelDiscovery: "remote-models" as ProviderDefinition["modelDiscovery"],
    modelDiscoveryUrl: "",
    manualModels: "",
    apiType: "",
    proxySelection: "system" as "system" | "direct",
});
const modelDiscoveryUrlState = computed(() =>
    inspectModelDiscoveryUrl(form.baseUrl, form.modelDiscoveryUrl),
);
const modelDiscoveryFallbackUrl = computed(
    () => inspectModelDiscoveryUrl(form.baseUrl, "").effective,
);
const formType = computed(() =>
    selectedProvider.value?.supportedApiTypes.find(
        (item) => item.apiTypeId + "@" + item.version === form.apiType,
    ),
);
const formOperation = computed(
    () =>
        apiInputTypes.value.find(
            (item) =>
                item.apiTypeId === formType.value?.apiTypeId &&
                item.version === formType.value?.version,
        )?.operation,
);
const apiInputTypes = ref<import("../../types/providerConnection").ApiInputType[]>([]);
const formTemplates = computed(() =>
    templateOptions.value.filter(
        (item) =>
            item.apiTypeId === formType.value?.apiTypeId &&
            item.apiTypeVersion === formType.value?.version,
    ),
);
// PLAN-0523 T3.2: in-place default identity + per-model sampling params.
/**
 * task-385（D-1233）：保存 profile 时连接未就绪 / ghost ⇒ **inline 警示，不阻断保存**。
 * 纯前端判据（D-1203：不加 HTTP warning 字段、服务端行为不变）；两个写 profile 的入口
 * （setAsDefault / saveModelParams）成功后按「当前 profile + 可见连接列表」重算。
 * 判据②：READY 连接保存 ⇒ 重算为 null ⇒ 无警示；判据③：可关闭，且不禁用任何后续操作。
 */
const profileWarning = ref<"unverified" | "ghost" | null>(null);
const savingDefault = ref(false),
    savingParams = ref(false),
    expandedModel = ref<string | null>(null),
    paramDrafts = reactive<
        Record<
            string,
            { maxTokens: string | number; temperature: string | number; timeout: string | number }
        >
    >({});

const connectedProviderIds = computed(
    () => new Set(connections.value.map((connection) => connection.providerId)),
);

const connectionGroups = computed(() => {
    const query = search.value.trim().toLowerCase();
    const groups = new Map<string, ProviderConnection[]>();
    for (const connection of connections.value) {
        if (defaultConnection.value && connection.id === defaultConnection.value.id) continue;
        if (
            query &&
            !`${connection.providerId} ${connection.connectionKey} ${connection.label} ${connection.scope}`
                .toLowerCase()
                .includes(query)
        )
            continue;
        const items = groups.get(connection.providerId) ?? [];
        items.push(connection);
        groups.set(connection.providerId, items);
    }
    return Array.from(groups, ([providerId, items]) => ({ providerId, items }));
});
const activeConnection = computed(() => {
    const visible = connectionGroups.value.flatMap((group) => group.items),
        pinned = defaultConnection.value,
        pool = pinned ? [pinned, ...visible] : visible;
    return pool.find((connection) => connection.id === selectedConnectionId.value) ?? pool[0];
});
const activeProvider = computed(
    () =>
        providers.value.find((provider) => provider.id === activeConnection.value?.providerId) ??
        null,
);
const activeModelCatalog = computed(() => {
    const connection = activeConnection.value;
    if (!connection) return null;
    const catalog = modelCatalogs.value[connection.id];
    return catalog?.connectionId === connection.id ? catalog : null;
});
const activeModelCount = computed(() => activeModelCatalog.value?.models.length ?? 0);
const activeModels = computed(() => {
    const connection = activeConnection.value;
    if (!connection) return [];
    const catalog = modelCatalogs.value[connection.id];
    if (catalog?.connectionId === connection.id) return catalog.models.map((model) => model.name);
    return connection.modelDiscovery === "manual" ? connection.manualModels : [];
});
const activeHasChatModels = computed(
    () => !!activeConnection.value && (activeModelCatalog.value?.models.length ?? 0) > 0,
);
const isDefaultConnectionActive = computed(
    () => !!defaultConnection.value && activeConnection.value?.id === defaultConnection.value.id,
);
const displayModels = computed(() => {
    const models = [...activeModels.value];
    if (!isDefaultConnectionActive.value) return models;
    const pinnedModel = storedProfile.value?.model,
        index = models.indexOf(pinnedModel ?? "");
    if (pinnedModel && index > 0) {
        models.splice(index, 1);
        models.unshift(pinnedModel);
    } else if (pinnedModel && index === -1) {
        models.unshift(pinnedModel);
    }
    return models;
});
function parseParamValue(raw: string | number): number | undefined {
    const trimmed = String(raw).trim();
    if (!trimmed) return undefined;
    const value = Number(trimmed);
    return Number.isFinite(value) ? value : undefined;
}
const draftDirty = computed(() =>
    Object.entries(paramDrafts).some(([model, draft]) => {
        if (!draft) return false;
        const stored = storedModelParams.value[model] ?? {};
        return (
            parseParamValue(draft.maxTokens) !== stored.maxTokens ||
            parseParamValue(draft.temperature) !== stored.temperature ||
            parseParamValue(draft.timeout) !== stored.timeout
        );
    }),
);
watch(draftDirty, (dirty) => emit("dirty", dirty), { immediate: true });
onBeforeUnmount(() => {
    emit("dirty", false);
    verifyTimeouts.clearAll();
});
watch(
    () => activeConnection.value?.id,
    async (id) => {
        const connection = activeConnection.value;
        if (!id || !connection) return;
        try {
            const [options, owner, user] = await Promise.all([
                listVisibleTemplates(),
                readTemplateConfig("user"),
                readTemplateConfig("user"),
            ]);
            if (activeConnection.value?.id !== id) return;
            templateOptions.value = options;
            ownerTemplateEntries.value = owner;
            userTemplateEntries.value = user;
        } catch (cause) {
            logger.warn("Connection templates load failed", cause);
            toast.error(t("settings.providerHub.toastTemplatesLoadFailed"));
        }
    },
);
const activeModelDetails = computed<Record<string, CatalogModel>>(() => {
    const connection = activeConnection.value;
    if (!connection) return {};
    const catalog = modelCatalogs.value[connection.id];
    if (catalog?.connectionId !== connection.id) return {};
    return Object.fromEntries(catalog.models.map((model) => [model.name, model]));
});
const orphanNotice = computed(() => {
    if (modelsError.value) return t("settings.providerHub.orphanNoticeError");
    return activeConnection.value?.operation === "chat"
        ? t("settings.providerHub.orphanNoticeChat")
        : t("settings.providerHub.orphanNoticeOther");
});
const pullingModels = ref(false);
const pulledModelCount = computed(() => {
    const connection = editingConnection.value;
    if (!connection) return 0;
    const catalog = modelCatalogs.value[connection.id];
    if (catalog?.connectionId !== connection.id) return 0;
    return catalog.models.length;
});

const needsKeyConnections = computed(() =>
    connections.value.filter((connection) => {
        const provider = providers.value.find((item) => item.id === connection.providerId);
        const credential = provider?.credential;
        const required =
            !!credential && credential.type !== "none" && credential.required !== false;
        return required && !connection.hasKey && !connection.credentialId;
    }),
);

function chatModelsOf(connection: ProviderConnection): string[] {
    return chatModelNamesOf(connection, modelCatalogs.value);
}

async function pullModels() {
    if (pullingModels.value) return;
    pullingModels.value = true;
    try {
        await loadModels();
    } finally {
        pullingModels.value = false;
    }
}

const {
    connectionDefaults,
    activeTemplates,
    currentDefaultKey,
    currentModelKey,
    defaultTemplateLabel,
    modelTemplateLabel,
    saveBinding,
    refreshProfileWarning,
    toggleModel,
    saveModelParams,
    isDefaultModel,
    isDriftedDefaultModel,
    orphanModels,
    loadModels,
} = useProviderModelBindings({
    activeConnection,
    connections,
    modelCatalogs,
    modelsError,
    modelsErrorMessage,
    modelsLoadedOnce,
    templateOptions,
    ownerTemplateEntries,
    userTemplateEntries,
    bindingBusy,
    readonly: computed(() => props.readonly),
    currentLayer,
    layerLlmEntries,
    storedProfile,
    profileWarning,
    isDefaultConnectionActive,
    activeModels,
    readTemplateConfig,
    putLayerConfig: (layer, domain, entries) => configStore.putLayerConfig(layer, domain, entries),
    loadLayerDomains: (layer) => configStore.loadLayerDomains(layer),
    request,
    paramDrafts,
    expandedModel,
    savingParams,
    storedModelParams,
});

/**
 * 一条连接下可用于对话的模型名。**task-284（D-1140 同构判据）：改为委托唯一口径**
 * `providerConnectionService.chatModelNamesOf`（task-401 抽出，`AgentModelBindingFields` 已在用，
 * 且有专门 spec `providerConnectionService.chatModels.spec.ts` 钉住）。此前本组件持一份**逐字同逻辑的副本**，
 * 该 helper 的注释里就写着「迁移到本 helper 是后续项」—— 同构判据要的是「同一套数据流」，
 * 两份副本迟早漂（例如目录校验或 manual 回落条件改一处忘另一处）。行为不变：入参仍是本组件的
 * `modelCatalogs`（`GET /models` 的 providers 映射），只是算法不再重复实现。
 */
/**
 * 连接归属层的展示文案（三态）。task-284 之前只有 WORKSPACE/USER 两态，且实例层的连接在 mock 里是小写
 * `"instance"` ⇒ 落到 else 分支被渲染成「User」。词表唯一来源是 `ProviderScope`，这里穷举它，
 * 未知名不再静默降级成「个人」。
 */
function setFormField(field: string, value: string) {
    (form as Record<string, unknown>)[field] = value;
}

function setResourceLimits(value: ProviderResourceLimitsDraft | null) {
    resourceLimits.value = value;
}

const {
    providerName,
    scopeLabel,
    connectionNeedsKey,
    impactSummary,
    previewTypeChange,
    openPicker,
    openConnect,
    configureFirstMissingKey,
    closeForm,
    save,
    saveConnectionInput,
    saveDetailKey,
    verifyOnly,
    verify,
    setAsDefault,
    remove,
    cancelDelete,
    confirmDelete,
} = useProviderConnections({
    propsReadonly: computed(() => props.readonly),
    propsScope: props.scope,
    workspaceId: props.workspaceId,
    t,
    statusLabel,
    providers,
    connections,
    activeConnection,
    loading,
    selectedProvider,
    editingConnection,
    selectedConnectionId,
    search,
    form,
    formScope,
    formType,
    formOperation,
    formTemplates,
    apiInputTypes,
    modelDiscoveryUrlState,
    modelDiscoveryFallbackUrl,
    templateOptions,
    typeImpact,
    confirmedTypeChange,
    targetDefaultKey,
    credentialChoice,
    credentialOptions,
    credentialsLoading,
    credentialsError,
    verifyingForm,
    verifyingId,
    saving,
    savingConnection,
    savingDefault,
    savingParams,
    resourceLimits,
    deleteTarget,
    deleteImpact,
    deleteImpactLoading,
    deleting,
    deleteError,
    modalOpen,
    formOpen,
    pickerSearch,
    modelCatalogs,
    configStore,
    currentLayer,
    layerLlmEntries,
    storedProfile,
    needsKeyConnections,
    chatModelsOf,
    loadModels,
    refreshProfileWarning,
    verifyTimeouts,
    focusDetailCredential: () => detailRef.value?.focusCredential(),
    limitsHasError: () => limitsRef.value?.limitsHasError() ?? false,
    onMounted,
});
</script>

<template>
    <!-- task-1457：外层 ModelProviderPartition 已提供唯一卡片框与分节标题，这里只渲染内容。 -->
    <section data-testid="provider-hub" class="space-y-6">
        <div v-if="loading" class="py-10 text-center text-sm text-muted-foreground">
            {{ t("settings.providerHub.loading") }}
        </div>

        <template v-else>
            <div class="flex flex-col gap-2.5 sm:flex-row sm:items-center">
                <label
                    class="flex flex-1 items-center gap-2.5 rounded-lg border bg-background px-3.5 py-2.5"
                >
                    <Search class="size-4 shrink-0 text-muted-foreground" aria-hidden="true" />
                    <!-- task-794: a placeholder is not an accessible name. Keep a real label
                         (sr-only) plus an explicit aria-label so AX cannot read an empty textbox. -->
                    <span class="sr-only">{{ t("settings.providerHub.searchLabel") }}</span>
                    <input
                        v-model="search"
                        data-testid="provider-connection-search"
                        class="min-w-0 flex-1 bg-transparent text-sm outline-none placeholder:text-muted-foreground"
                        :aria-label="t('settings.providerHub.searchLabel')"
                        :placeholder="t('settings.providerHub.searchPlaceholder')"
                    />
                </label>
                <button
                    v-if="!props.readonly"
                    data-testid="provider-hub-connect"
                    class="shrink-0 rounded-lg bg-primary px-4 py-2.5 text-sm font-semibold text-primary-foreground transition-opacity hover:opacity-90 disabled:opacity-50"
                    :disabled="providers.length === 0"
                    @click="openPicker"
                >
                    {{ t("settings.providerHub.connect") }}
                </button>
            </div>

            <!-- D-2034：MVP 只有“跟随系统 / 直连”两档，按连接配置；这里给出 IA 级说明，
                 避免把实例页的 Node 运行时下载代理误当成全局出网代理。 -->
            <p
                data-testid="provider-proxy-egress-note"
                class="text-xs leading-relaxed text-muted-foreground"
            >
                {{ t("settings.providerHub.proxyEgressNote") }}
            </p>

            <div
                v-if="needsKeyConnections.length > 0"
                data-testid="provider-needs-key-banner"
                role="status"
                class="flex flex-wrap items-center gap-2 rounded-lg border border-amber-300 bg-amber-50 px-3 py-2 text-xs text-amber-900"
            >
                <AlertTriangle class="size-4 shrink-0" aria-hidden="true" />
                <span class="mr-auto">{{
                    t("settings.providerHub.needsKeyBanner", { count: needsKeyConnections.length })
                }}</span>
                <!-- task-1401（P1）：改前这块是**纯文本**（零交互控件）⇒ 用户被通知「有 N 条要配」
                     但既不知道是哪条、也不知道要点进右侧详情卡的凭据区才有按钮。
                     task-1464：出口改为选中第一条缺凭据连接并滚动/聚焦详情凭据块，
                     已选中该连接时也执行同样的定位与聚焦。 -->
                <button
                    v-if="!props.readonly"
                    type="button"
                    data-testid="provider-needs-key-configure"
                    class="ml-2 rounded-md border border-amber-400 px-2 py-0.5 font-semibold transition-colors hover:bg-amber-100"
                    @click="configureFirstMissingKey"
                >
                    {{ t("settings.providerHub.addKey") }}
                </button>
            </div>

            <!-- task-385（D-1233）：inline 警示不阻断 —— 保存已成功，这里只说明「现在解析不了」。
                 配色沿用本组件既有 amber 提示块（drift/kept 同族），不引入第二套设计语言。 -->
            <Alert
                v-if="profileWarning"
                data-testid="provider-profile-warning"
                class="mb-3 border-amber-300 bg-amber-50 text-amber-900"
            >
                <AlertDescription data-testid="provider-profile-warning-text">
                    {{
                        profileWarning === "ghost"
                            ? t("settings.providerHub.profileWarningGhost")
                            : t("settings.providerHub.profileWarningUnverified")
                    }}
                </AlertDescription>
                <AlertAction>
                    <Button
                        variant="ghost"
                        size="sm"
                        data-testid="provider-profile-warning-dismiss"
                        @click="profileWarning = null"
                    >
                        {{ t("settings.providerHub.profileWarningDismiss") }}
                    </Button>
                </AlertAction>
            </Alert>

            <ProviderConnectionList
                :state="{
                    connections,
                    connectionGroups,
                    defaultConnection,
                    driftedProfile,
                    activeConnection,
                    activeProvider,
                    activeHasChatModels,
                    activeModelCount,
                    activeModels,
                    activeModelDetails,
                }"
                :callbacks="{
                    providerName,
                    scopeLabel,
                    statusLabel,
                    statusClass,
                    connectionNeedsKey,
                    selectConnection: (id: string) => (selectedConnectionId = id),
                }"
                :detail="{
                    apiInputTypes,
                    workspaceId: props.workspaceId,
                    readonly: props.readonly,
                    savingConnection,
                    verifyingId,
                    savingDefault,
                    loading,
                    pullingModels,
                    modelsErrorMessage,
                    modelsLoadedOnce,
                    modelsError,
                }"
                :model-state="{
                    expandedModel,
                    isDefaultConnectionActive,
                    savingDefault,
                    savingParams,
                    bindingBusy,
                    readonly: props.readonly,
                }"
                :model-lookup="{
                    discoveryLabelOf,
                    modelsError,
                    displayModels,
                    activeModelDetails,
                    orphanModels,
                    orphanNotice,
                    isDefaultModel,
                    isDriftedDefaultModel,
                    currentModelKey,
                    modelTemplateLabel,
                }"
                :model-catalog="{ activeConnection }"
                :model-binding="{ activeTemplates, paramDrafts }"
                :default-template-label="defaultTemplateLabel"
                :active-templates="activeTemplates"
                :current-default-key="currentDefaultKey"
                :connection-defaults="connectionDefaults"
                @select-connection="selectedConnectionId = $event"
                @save-connection="saveConnectionInput"
                @save-detail-key="saveDetailKey"
                @pull-models="pullModels"
                @verify="activeConnection && verify(activeConnection)"
                @set-default="activeConnection && setAsDefault(activeConnection)"
                @delete="activeConnection && remove(activeConnection)"
                @save-default-binding="(value: string) => saveBinding(null, value)"
                @toggle-model="toggleModel"
                @set-model-default="
                    (model: string) => activeConnection && setAsDefault(activeConnection, model)
                "
                @save-model-params="saveModelParams"
                @save-model-binding="(model: string, value: string) => saveBinding(model, value)"
                @update-param="
                    (
                        model: string,
                        field: 'maxTokens' | 'temperature' | 'timeout',
                        value: string | number,
                    ) => {
                        if (paramDrafts[model]) paramDrafts[model][field] = value;
                    }
                "
            />
            <ProviderDeleteDialog
                :target="deleteTarget"
                :impact="deleteImpact"
                :impact-loading="deleteImpactLoading"
                :deleting="deleting"
                :error="deleteError"
                :impact-summary="impactSummary"
                @update:open="(value) => !value && cancelDelete()"
                @cancel="cancelDelete"
                @confirm="confirmDelete"
            />

            <div
                class="flex items-start gap-3 rounded-lg border-l-[3px] border-primary bg-muted/40 px-4 py-3 text-xs leading-relaxed text-muted-foreground"
            >
                <span
                    class="mt-0.5 grid size-4 shrink-0 place-items-center rounded-full bg-primary text-xs font-bold leading-none text-primary-foreground"
                    >i</span
                >
                <div>
                    <strong class="font-semibold text-foreground">{{
                        t("settings.providerHub.scopeNoteTitle")
                    }}</strong
                    ><br />
                    {{ t("settings.providerHub.scopeNoteBody") }}
                </div>
            </div>

            <ProviderModelPickerDialog
                v-model:open="modalOpen"
                v-model:search="pickerSearch"
                :providers="providers"
                :connected-provider-ids="connectedProviderIds"
                :readonly="props.readonly"
                @select="openConnect"
            />

            <ProviderConnectionFormDialog
                ref="limitsRef"
                :open="formOpen"
                :selected-provider="selectedProvider"
                :editing-connection="editingConnection"
                :readonly="props.readonly"
                :form="form"
                :form-scope-label="
                    formScope === 'WORKSPACE'
                        ? t('settings.providerHub.scopeWorkspace')
                        : formScope === 'INSTANCE'
                          ? t('settings.providerHub.scopeInstance')
                          : t('settings.providerHub.scopeUser')
                "
                :form-operation="formOperation"
                :form-templates="formTemplates"
                :discovery-options="discoveryOptions"
                :discovery-label="discoveryLabel"
                :credential-choice="credentialChoice"
                :credential-options="credentialOptions"
                :credentials-loading="credentialsLoading"
                :credentials-error="credentialsError"
                :type-impact="typeImpact"
                :confirmed-type-change="confirmedTypeChange"
                :target-default-key="targetDefaultKey"
                :saving="saving"
                :verifying-form="verifyingForm"
                :pulling-models="pullingModels"
                :pulled-model-count="pulledModelCount"
                :models-error="modelsError"
                :model-discovery-fallback-url="modelDiscoveryFallbackUrl"
                :model-discovery-url-state="modelDiscoveryUrlState"
                @update:open="(value) => !value && closeForm()"
                @close="closeForm"
                @save="save"
                @verify-only="verifyOnly"
                @pull-models="pullModels"
                @update:form="setFormField"
                @update:api-type="
                    (value) => {
                        form.apiType = value;
                        previewTypeChange();
                    }
                "
                @update:target-default-key="targetDefaultKey = $event"
                @update:confirmed-type-change="confirmedTypeChange = $event"
                @update:credential-choice="credentialChoice = $event"
                @update:limits="setResourceLimits"
            />
        </template>
    </section>
</template>
