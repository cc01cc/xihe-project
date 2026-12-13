<script setup lang="ts">
import { computed, nextTick, reactive, ref, watch } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import { toast } from "vue-sonner";
import { AlertTriangle, MoreHorizontal } from "@lucide/vue";
import Loader2 from "@/components/MotionStateIcon.vue";
import { api } from "../../composables/api";
import { formatApiType } from "../../lib/apiTypeLabels";
import { validateField } from "../../lib/formValidation";
import { logger } from "../../lib/logger";
import type { ResourceLayer } from "../../lib/settingsIa";
import type { CredentialOwnerType, CredentialSummary } from "../../types";
import type {
    ApiInputType,
    ConnectionModelLimit,
    ProviderConnection,
    ProviderConnectionInput,
    ProviderDefinition,
    ProviderProxySelection,
    ProviderScope,
} from "../../types/providerConnection";
import { Button } from "../ui/button";
import { DisclosureChevron } from "../ui/disclosure";
import {
    DropdownMenu,
    DropdownMenuContent,
    DropdownMenuItem,
    DropdownMenuTrigger,
} from "../ui/dropdown-menu";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../ui/select";
import ApiTypeDetail from "./ApiTypeDetail.vue";
import ConnectionResourceLimits from "./ConnectionResourceLimits.vue";
import ProviderCredentialSource from "./ProviderCredentialSource.vue";
import ResourceDetailLink from "../resources/ResourceDetailLink.vue";
import { createProviderHubLabels } from "./providerHubUx";
import {
    normalizeProviderProxySelection,
    providerProxyOptions,
} from "./provider-hub/providerHubDisplay";

const props = defineProps<{
    connection: ProviderConnection;
    provider?: ProviderDefinition | null;
    /** 由 ProviderHub 的同一「缺凭据」判定传入。 */
    needsKey: boolean;
    apiInputTypes: ApiInputType[];
    workspaceId?: string;
    readonly: boolean;
    saving: boolean;
    verifying: boolean;
    savingDefault: boolean;
    canSetDefault: boolean;
    /** 模型目录拉取状态。 */
    modelsLoading: boolean;
    modelsError: string;
    modelsCount: number;
    modelsFetched: boolean;
}>();

const emit = defineEmits<{
    save: [input: ProviderConnectionInput];
    verify: [];
    delete: [];
    "set-default": [];
    "save-key": [apiKey: string];
    "pull-models": [];
}>();

const t = useT();
const { statusLabel, statusClass, formatVerifiedAt } = createProviderHubLabels(widenTranslate(t));

type CredentialChoice = "keep" | "bind" | "inline";
interface ResourceLimits {
    maxInflight: number | null;
    maxQueue: number | null;
    windowTokenBudget: number | null;
    windowSeconds: number | null;
    modelLimits: ConnectionModelLimit[];
}

const draft = reactive({
    label: "",
    baseUrl: "",
    modelDiscovery: "remote-models" as ProviderDefinition["modelDiscovery"],
    manualModels: "",
    proxySelection: "system" as ProviderProxySelection,
});
const credentialChoice = ref<CredentialChoice>("keep");
const apiKey = ref("");
const credentialId = ref("");
const credentialEditorOpen = ref(false);
const credentialOptions = ref<CredentialSummary[]>([]);
const credentialsLoading = ref(false);
const credentialsError = ref("");
const resourceLimits = ref<ResourceLimits | null>(null);
const limitsRef = ref<{ hasError: boolean } | null>(null);
const apiTypeExpanded = ref(false);
/**
 * 提交门控：三个字段接入共享校验器。
 * - `label` 用 `provider.label`（trim 后 1–40 码点、禁控制字符）—— 与本文件既有的 toast 预检同口径；
 * - `baseUrl` 标注为可选，因此用 `url.optional`（空值合法，只拦非 http(s) 的写法）；
 * - `manualModels` 是多行清单，用 textarea 族（text.* 会把换行判成非法）。
 */
const tried = ref(false);
const labelValidation = computed(() =>
    validateField("provider.label", draft.label, { touched: tried.value }),
);
const baseUrlValidation = computed(() =>
    validateField("url.optional", draft.baseUrl, { touched: tried.value }),
);
const manualModelsValidation = computed(() =>
    validateField("textarea.optional.2000", draft.manualModels, { touched: tried.value }),
);
const formDisabled = computed(
    () =>
        !labelValidation.value.valid ||
        !baseUrlValidation.value.valid ||
        !manualModelsValidation.value.valid,
);
const credentialSectionRef = ref<HTMLElement | null>(null);

const discoveryOptions = computed<
    Array<{ value: ProviderDefinition["modelDiscovery"]; label: string }>
>(() => [
    { value: "auto", label: t("settings.providerHub.discoveryAuto") },
    { value: "remote-models", label: t("settings.providerHub.discoveryRemote") },
    { value: "curated", label: t("settings.providerHub.discoveryCurated") },
    { value: "manual", label: t("settings.providerHub.discoveryManual") },
]);
const proxyOptions = computed(() => providerProxyOptions(widenTranslate(t)));
const discoveryLabel = computed(
    () =>
        discoveryOptions.value.find((option) => option.value === draft.modelDiscovery)?.label ??
        draft.modelDiscovery,
);
const providerName = computed(() => props.provider?.displayName ?? props.connection.providerId);
const typeSummary = computed(() =>
    formatApiType(props.connection.apiTypeId, props.connection.apiTypeVersion, widenTranslate(t)),
);
const credentialRequired = computed(() => {
    const credential = props.provider?.credential;
    return !!credential && credential.type !== "none" && credential.required !== false;
});
const hasCredential = computed(() => props.connection.hasKey || !!props.connection.credentialId);
const linkedCredentialId = computed(() => (props.connection.credentialId ?? "").trim());
const credentialLayer = computed<ResourceLayer>(() =>
    props.connection.scope === "INSTANCE"
        ? "INSTANCE"
        : props.connection.scope === "WORKSPACE"
          ? "WORKSPACE"
          : "USER",
);
const linkedCredentialLabel = computed(
    () =>
        credentialOptions.value.find((option) => option.id === linkedCredentialId.value)?.label ||
        linkedCredentialId.value,
);

/** 横幅出口的落点 —— 滚到凭据块，把焦点交给「添加凭据」。 */
async function focusCredential() {
    await nextTick();
    const section = credentialSectionRef.value;
    if (!section) return;
    section.scrollIntoView?.({ behavior: "smooth", block: "center" });
    const target = section.querySelector<HTMLElement>(
        '[data-testid="provider-credential-empty-add"], [data-testid="provider-credential-api-key"]',
    );
    target?.focus({ preventScroll: true });
}

defineExpose({ focusCredential });

function scopeLabel(scope: ProviderScope): string {
    if (scope === "INSTANCE") return t("settings.providerHub.scopeInstance");
    if (scope === "WORKSPACE") return t("settings.providerHub.scopeWorkspace");
    return t("settings.providerHub.scopeUser");
}

function operationLabel(operation: string): string {
    if (operation === "chat") return t("settings.providerHub.operationChat");
    if (operation === "embedding") return t("settings.providerHub.operationEmbedding");
    return operation;
}

function onApiTypeToggle(event: Event) {
    apiTypeExpanded.value = (event.target as HTMLDetailsElement).open;
}

function resetDraft(connection: ProviderConnection) {
    draft.label = connection.label;
    draft.baseUrl = connection.baseUrl ?? "";
    draft.modelDiscovery = connection.modelDiscovery;
    draft.manualModels = connection.manualModels.join("\n");
    draft.proxySelection = normalizeProviderProxySelection(connection.proxySelection);
    credentialChoice.value = "keep";
    apiKey.value = "";
    credentialId.value = "";
    credentialEditorOpen.value = false;
    resourceLimits.value = null;
    void loadCredentialOptions(connection);
}

async function loadCredentialOptions(connection: ProviderConnection) {
    const connectionId = connection.id;
    const ownerType: CredentialOwnerType =
        connection.scope === "INSTANCE"
            ? "INSTANCE"
            : connection.scope === "WORKSPACE"
              ? "WORKSPACE"
              : "USER";
    const ownerId = ownerType === "WORKSPACE" ? (props.workspaceId ?? "") : "";
    if (ownerType === "WORKSPACE" && !ownerId) {
        credentialOptions.value = [];
        credentialsError.value = t("settings.providerHub.credentialWorkspaceMissing");
        credentialsLoading.value = false;
        return;
    }
    credentialsLoading.value = true;
    credentialsError.value = "";
    try {
        const response = await api.listCredentials({
            ownerType,
            ...(ownerId ? { ownerId } : {}),
        });
        if (props.connection.id !== connectionId) return;
        credentialOptions.value = response.credentials ?? [];
    } catch (cause) {
        if (props.connection.id !== connectionId) return;
        credentialOptions.value = [];
        credentialsError.value =
            cause instanceof Error ? cause.message : t("settings.providerHub.credentialLoadFailed");
        logger.warn("Provider connection detail credential options failed", cause);
    } finally {
        if (props.connection.id === connectionId) credentialsLoading.value = false;
    }
}

function beginCredential() {
    credentialChoice.value = "inline";
    credentialEditorOpen.value = true;
    apiKey.value = "";
    credentialId.value = "";
}

function saveCredentialKey() {
    if (props.readonly || props.saving) return;
    const key = apiKey.value.trim();
    if (!key) {
        toast.error(t("settings.providerHub.toastApiKeyRequired"));
        return;
    }
    emit("save-key", key);
}

function save() {
    tried.value = true;
    if (props.readonly || props.saving) return;
    const label = draft.label.trim();
    if (!label) {
        toast.error(t("settings.providerHub.toastLabelRequired"));
        return;
    }
    if ([...label].length > 40) {
        toast.error(t("settings.providerHub.toastLabelTooLong"));
        return;
    }
    // oxlint-disable-next-line no-control-regex -- 有意匹配控制字符
    if (/[\u0000-\u001f\u007f-\u009f\u2028\u2029]/.test(label)) {
        toast.error(t("settings.providerHub.toastLabelControl"));
        return;
    }
    if (limitsRef.value?.hasError) {
        toast.error(t("settings.providerHub.limitsPositiveInteger"));
        return;
    }
    const proxySelection = validateField("provider.proxySelection", draft.proxySelection);
    if (!proxySelection.valid) {
        toast.error(t(proxySelection.primaryIssue?.messageKey ?? "validation.fieldRequired"));
        return;
    }
    if (credentialRequired.value && !hasCredential.value) {
        const hasDraft =
            credentialChoice.value === "bind" ? !!credentialId.value.trim() : !!apiKey.value.trim();
        if (!hasDraft) {
            toast.error(t("settings.providerHub.toastApiKeyRequired"));
            return;
        }
    }
    // 既有 label toast 先走；url / 多行清单的新判据由共享校验器兜住。
    if (formDisabled.value) return;
    const input: ProviderConnectionInput = {
        providerId: props.connection.providerId,
        label,
        scope: props.connection.scope,
        connectionKey: props.connection.connectionKey,
        apiTypeId: props.connection.apiTypeId,
        apiTypeVersion: props.connection.apiTypeVersion,
        expectedRevision: props.connection.revision,
        baseUrl: draft.baseUrl.trim(),
        modelDiscovery: draft.modelDiscovery,
        proxySelection: proxySelection.normalizedValue as ProviderProxySelection,
        manualModels: draft.manualModels
            .split(/[,\n]/)
            .map((item) => item.trim())
            .filter(Boolean),
        ...(credentialChoice.value === "bind" && credentialId.value.trim()
            ? { credentialId: credentialId.value.trim() }
            : {}),
        ...(credentialChoice.value === "inline" && apiKey.value.trim()
            ? { apiKey: apiKey.value.trim() }
            : {}),
        ...(resourceLimits.value ?? {}),
    };
    emit("save", input);
}

watch(() => props.connection, resetDraft, { immediate: true });
</script>

<template>
    <div class="space-y-5" data-testid="provider-connection-detail-form">
        <header class="flex flex-wrap items-start justify-between gap-3">
            <div class="min-w-0">
                <h4 class="break-all text-sm font-semibold">
                    {{ providerName }} · {{ connection.connectionKey }}
                </h4>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ scopeLabel(connection.scope) }} · {{ connection.label }}
                </p>
            </div>
            <div class="flex flex-wrap items-center gap-2">
                <Button
                    size="sm"
                    data-testid="provider-connection-detail-save"
                    :disabled="readonly || saving || (tried && formDisabled)"
                    @click="save"
                >
                    {{ saving ? t("settings.providerHub.saving") : t("common.save") }}
                </Button>
                <Button
                    variant="outline"
                    size="sm"
                    data-testid="provider-connection-detail-verify"
                    :disabled="readonly || verifying"
                    @click="emit('verify')"
                >
                    {{
                        verifying
                            ? t("settings.providerHub.verifying")
                            : t("settings.providerHub.verify")
                    }}
                </Button>
                <DropdownMenu>
                    <DropdownMenuTrigger as-child>
                        <Button
                            variant="outline"
                            size="icon-sm"
                            :disabled="readonly"
                            :aria-label="t('settings.providerHub.manage')"
                            data-testid="provider-connection-detail-actions"
                        >
                            <MoreHorizontal class="size-4" aria-hidden="true" />
                        </Button>
                    </DropdownMenuTrigger>
                    <DropdownMenuContent class="w-40">
                        <DropdownMenuItem
                            :disabled="!canSetDefault || savingDefault"
                            data-testid="provider-connection-detail-set-default"
                            @select="emit('set-default')"
                        >
                            {{ t("settings.providerHub.setAsDefault") }}
                        </DropdownMenuItem>
                        <DropdownMenuItem
                            variant="destructive"
                            :disabled="readonly"
                            data-testid="provider-connection-detail-delete"
                            @select="emit('delete')"
                        >
                            {{ t("settings.providerHub.delete") }}
                        </DropdownMenuItem>
                    </DropdownMenuContent>
                </DropdownMenu>
            </div>
        </header>

        <div class="flex flex-wrap items-center gap-x-2 gap-y-1 text-xs">
            <span class="font-semibold" :class="statusClass(connection.status)">
                {{ statusLabel(connection.status) }}
            </span>
            <span class="text-muted-foreground">
                · {{ formatVerifiedAt(connection.lastVerifiedAt) }}
            </span>
            <span v-if="connection.lastErrorCode" class="break-all text-destructive">
                {{ t("settings.providerHub.verifyError", { code: connection.lastErrorCode }) }}
            </span>
        </div>

        <details
            class="rounded-md border bg-muted/20"
            data-testid="provider-api-type-details"
            @toggle="onApiTypeToggle"
        >
            <summary
                class="flex cursor-pointer list-none items-center justify-between gap-2 px-3 py-2 text-xs"
            >
                <span class="min-w-0 truncate">
                    <span class="font-medium">{{ typeSummary }}</span>
                    <span class="text-muted-foreground">
                        · {{ t("settings.providerHub.apiTypeReadonly") }}
                    </span>
                </span>
                <DisclosureChevron :expanded="apiTypeExpanded" />
            </summary>
            <dl class="border-t px-3 py-2 text-xs">
                <dt class="sr-only">{{ t("settings.providerHub.apiTypeReadonly") }}</dt>
                <ApiTypeDetail
                    :connection="connection"
                    :input-types="apiInputTypes"
                    :operation-label="operationLabel(connection.operation)"
                    :show-type="false"
                />
            </dl>
        </details>

        <div class="grid gap-3 sm:grid-cols-2">
            <label class="block">
                <span class="mb-1.5 block text-xs font-semibold">{{
                    t("settings.providerHub.fieldLabel")
                }}</span>
                <input
                    v-model="draft.label"
                    data-form-field="provider.label"
                    :aria-label="t('settings.providerHub.fieldLabel')"
                    data-testid="provider-connection-detail-label"
                    class="w-full rounded-md border bg-background px-3 py-2 text-sm outline-none focus:ring-2 focus:ring-primary/30"
                    maxlength="40"
                    :disabled="readonly"
                />
                <p v-if="labelValidation.showError" class="text-xs text-destructive">
                    {{ t(labelValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label v-if="provider?.supports.customBaseUrl" class="block">
                <span class="mb-1.5 block text-xs font-semibold">
                    {{ t("settings.providerHub.fieldBaseUrl") }}
                    <span class="font-normal text-muted-foreground">{{
                        t("settings.providerHub.optional")
                    }}</span>
                </span>
                <input
                    v-model="draft.baseUrl"
                    data-form-field="url.optional"
                    :aria-label="t('settings.providerHub.fieldBaseUrl')"
                    data-testid="provider-connection-detail-base-url"
                    class="w-full rounded-md border bg-background px-3 py-2 text-sm outline-none focus:ring-2 focus:ring-primary/30"
                    type="url"
                    :placeholder="provider.defaultBaseUrl || 'https://...'"
                    :disabled="readonly"
                />
                <p v-if="baseUrlValidation.showError" class="text-xs text-destructive">
                    {{ t(baseUrlValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
        </div>

        <fieldset data-testid="provider-connection-detail-proxy">
            <legend class="mb-1.5 block text-xs font-semibold">
                {{ t("settings.providerHub.fieldProxySelection") }}
            </legend>
            <div class="flex flex-wrap gap-2">
                <label
                    v-for="option in proxyOptions"
                    :key="option.value"
                    class="flex items-center gap-2 rounded-md border bg-background px-3 py-2 text-sm"
                    :class="draft.proxySelection === option.value ? 'border-primary' : ''"
                >
                    <input
                        v-model="draft.proxySelection"
                        type="radio"
                        name="provider-detail-proxy-selection"
                        data-form-field="provider.proxySelection"
                        :value="option.value"
                        :disabled="readonly"
                        :data-testid="`provider-detail-proxy-${option.value}`"
                        class="size-3.5 accent-primary"
                    />
                    <span>{{ option.label }}</span>
                </label>
            </div>
            <p class="mt-1.5 text-xs text-muted-foreground">
                {{ t("settings.providerHub.proxySelectionHint") }}
            </p>
        </fieldset>

        <section v-if="provider" ref="credentialSectionRef" class="space-y-2">
            <h5 class="text-sm font-semibold">{{ t("settings.providerHub.credential") }}</h5>
            <div
                v-if="!credentialRequired"
                class="rounded-md border bg-muted/20 px-3 py-2 text-xs text-muted-foreground"
            >
                {{ t("settings.providerHub.credentialNotRequired") }}
            </div>
            <div
                v-else-if="needsKey && !credentialEditorOpen"
                class="rounded-lg border border-amber-300 bg-amber-50 p-4 text-amber-900"
                data-testid="provider-credential-empty-state"
            >
                <div class="flex items-start gap-2">
                    <AlertTriangle class="mt-0.5 size-4 shrink-0" aria-hidden="true" />
                    <div class="min-w-0">
                        <p class="text-sm font-semibold">
                            {{ t("settings.providerHub.credentialMissingTitle") }}
                        </p>
                        <p class="mt-1 text-xs text-amber-800">
                            {{ t("settings.providerHub.credentialInlineHint") }}
                        </p>
                        <Button
                            size="sm"
                            class="mt-3 border-amber-400 bg-amber-100 text-amber-900 hover:bg-amber-200"
                            data-testid="provider-credential-empty-add"
                            :disabled="readonly"
                            @click="beginCredential"
                        >
                            {{ t("settings.providerHub.addKey") }}
                        </Button>
                    </div>
                </div>
            </div>
            <template v-else>
                <ProviderCredentialSource
                    :provider="provider"
                    :connection="connection"
                    :choice="credentialChoice"
                    :api-key="apiKey"
                    :credential-id="credentialId"
                    :options="credentialOptions"
                    :options-loading="credentialsLoading"
                    :options-error="credentialsError"
                    :readonly="readonly"
                    :saving="saving"
                    @update:choice="credentialChoice = $event"
                    @update:api-key="apiKey = $event"
                    @update:credential-id="credentialId = $event"
                    @save-key="saveCredentialKey"
                />
                <ResourceDetailLink
                    v-if="linkedCredentialId"
                    resource-id="credentials"
                    :layer="credentialLayer"
                    :pk="linkedCredentialId"
                    :name="linkedCredentialLabel"
                />
            </template>
        </section>

        <div class="grid gap-3 sm:grid-cols-2">
            <div class="block">
                <span class="mb-1.5 block text-xs font-semibold">{{
                    t("settings.providerHub.fieldDiscovery")
                }}</span>
                <div class="flex flex-col gap-2 sm:flex-row sm:items-center">
                    <div class="min-w-0 flex-1">
                        <Select v-model="draft.modelDiscovery" :disabled="readonly">
                            <SelectTrigger
                                class="w-full"
                                :aria-label="t('settings.providerHub.fieldDiscovery')"
                            >
                                <SelectValue>{{ discoveryLabel }}</SelectValue>
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem
                                    v-for="option in discoveryOptions"
                                    :key="option.value"
                                    :value="option.value"
                                >
                                    {{ option.label }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                    </div>
                    <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        class="w-full sm:w-auto sm:shrink-0"
                        data-testid="provider-connection-detail-pull-models"
                        :disabled="readonly || modelsLoading"
                        @click="emit('pull-models')"
                    >
                        <Loader2 v-if="modelsLoading" class="size-3.5" aria-hidden="true" />
                        {{
                            modelsLoading
                                ? t("settings.providerHub.modelsFetching")
                                : t("settings.providerHub.fetchModels")
                        }}
                    </Button>
                </div>
            </div>
            <label v-if="draft.modelDiscovery === 'manual'" class="block">
                <span class="mb-1.5 block text-xs font-semibold">{{
                    t("settings.providerHub.fieldManualModels")
                }}</span>
                <textarea
                    v-model="draft.manualModels"
                    data-form-field="textarea.optional.2000"
                    :aria-label="t('settings.providerHub.fieldManualModels')"
                    data-testid="provider-connection-detail-manual-models"
                    class="min-h-20 w-full rounded-md border bg-background px-3 py-2 text-sm outline-none focus:ring-2 focus:ring-primary/30"
                    :placeholder="t('settings.providerHub.manualModelsPlaceholder')"
                    :disabled="readonly"
                />
                <p v-if="manualModelsValidation.showError" class="text-xs text-destructive">
                    {{ t(manualModelsValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
        </div>
        <div v-if="modelsError || modelsFetched" class="flex flex-wrap items-center gap-2">
            <span
                v-if="modelsError"
                data-testid="provider-connection-detail-models-error"
                class="text-xs text-destructive"
            >
                {{ modelsError }}
            </span>
            <span
                v-else-if="modelsFetched"
                data-testid="provider-connection-detail-models-count"
                class="text-xs text-muted-foreground"
            >
                {{ t("settings.providerHub.modelsFetchedCount", { count: modelsCount }) }}
            </span>
        </div>

        <ConnectionResourceLimits
            ref="limitsRef"
            :connection="connection"
            :readonly="readonly"
            @update:limits="resourceLimits = $event"
        />
    </div>
</template>
