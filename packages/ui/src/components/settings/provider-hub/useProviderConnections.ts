import { computed, nextTick, type ComputedRef, type Ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import { toast } from "vue-sonner";
import { logger } from "../../../lib/logger";
import { validateField } from "../../../lib/formValidation";
import { ApiError, api, request } from "../../../composables/api";
import {
    createProviderConnection,
    deleteProviderConnection,
    getConnectionTypeImpact,
    getDeleteImpact,
    inspectModelDiscoveryUrl,
    listProviderCatalog,
    updateProviderConnection,
    verifyProviderConnection,
    type ConnectionTypeImpact,
    type DeleteImpact,
} from "../../../services/providerConnectionService";
import {
    listVisibleTemplates,
    templateKey,
    type TemplateOption,
} from "../../../services/apiRequestTemplates";
import type {
    ApiInputType,
    ProviderConnection,
    ProviderConnectionInput,
    ProviderDefinition,
    ProviderScope,
} from "../../../types/providerConnection";
import type { ProviderCatalog } from "../../../types/provider";
import type { CredentialOwnerType, CredentialSummary } from "../../../types";
import { verifyFailureText } from "../providerHubUx";
import { normalizeProviderProxySelection } from "./providerHubDisplay";

type Layer = "instance" | "user";
type CredentialChoice = "keep" | "bind" | "inline";

interface FormModel {
    label: string;
    apiKey: string;
    credentialId: string;
    baseUrl: string;
    connectionKey: string;
    modelDiscovery: ProviderDefinition["modelDiscovery"];
    modelDiscoveryUrl: string;
    manualModels: string;
    apiType: string;
    proxySelection: "system" | "direct";
}

export interface UseProviderConnectionsInput {
    propsReadonly: ComputedRef<boolean>;
    propsScope: ProviderScope;
    workspaceId?: string;
    t: (key: string, named?: Record<string, unknown>) => string;
    statusLabel: (status: ProviderConnection["status"]) => string;
    providers: Ref<ProviderDefinition[]>;
    connections: ComputedRef<ProviderConnection[]>;
    activeConnection: ComputedRef<ProviderConnection | undefined>;
    loading: Ref<boolean>;
    selectedProvider: Ref<ProviderDefinition | null>;
    editingConnection: Ref<ProviderConnection | null>;
    selectedConnectionId: Ref<string | null>;
    search: Ref<string>;
    form: FormModel;
    formScope: Ref<ProviderScope>;
    formType: ComputedRef<ProviderDefinition["supportedApiTypes"][number] | undefined>;
    formOperation: ComputedRef<ApiInputType["operation"] | undefined>;
    formTemplates: ComputedRef<TemplateOption[]>;
    apiInputTypes: Ref<ApiInputType[]>;
    modelDiscoveryUrlState: ComputedRef<ReturnType<typeof inspectModelDiscoveryUrl>>;
    modelDiscoveryFallbackUrl: ComputedRef<string>;
    templateOptions: Ref<TemplateOption[]>;
    typeImpact: Ref<ConnectionTypeImpact | null>;
    confirmedTypeChange: Ref<boolean>;
    targetDefaultKey: Ref<string>;
    credentialChoice: Ref<CredentialChoice>;
    credentialOptions: Ref<CredentialSummary[]>;
    credentialsLoading: Ref<boolean>;
    credentialsError: Ref<string>;
    verifyingForm: Ref<boolean>;
    verifyingId: Ref<string | null>;
    saving: Ref<boolean>;
    savingConnection: Ref<boolean>;
    savingDefault: Ref<boolean>;
    savingParams: Ref<boolean>;
    resourceLimits: Ref<Record<string, unknown> | null>;
    deleteTarget: Ref<ProviderConnection | null>;
    deleteImpact: Ref<DeleteImpact | null>;
    deleteImpactLoading: Ref<boolean>;
    deleting: Ref<boolean>;
    deleteError: Ref<string>;
    modalOpen: Ref<boolean>;
    formOpen: Ref<boolean>;
    pickerSearch: Ref<string>;
    modelCatalogs: Ref<Record<string, ProviderCatalog>>;
    configStore: {
        loadProviderConnections: () => Promise<void>;
        invalidateProviderConnections: () => void;
        putLayerConfig: (
            layer: Layer,
            domain: string,
            entries: Record<string, string>,
        ) => Promise<void>;
        loadLayerDomains: (layer: Layer) => Promise<void>;
        providerConnections: ProviderConnection[];
    };
    currentLayer: ComputedRef<Layer>;
    layerLlmEntries: ComputedRef<Record<string, string>>;
    storedProfile: ComputedRef<{ model: string; providerId: string; connectionKey: string } | null>;
    needsKeyConnections: ComputedRef<ProviderConnection[]>;
    chatModelsOf: (connection: ProviderConnection) => string[];
    loadModels: () => Promise<void>;
    refreshProfileWarning: () => void;
    verifyTimeouts: {
        clear: (id: string) => void;
        clearAll: () => void;
        watch: (
            id: string,
            statusOf: (id: string) => ProviderConnection["status"] | undefined,
            onTimeout: (id: string) => void,
        ) => void;
    };
    focusDetailCredential: () => void;
    limitsHasError: () => boolean;
    onMounted: (fn: () => void) => void;
}

export function useProviderConnections(input: UseProviderConnectionsInput) {
    const { t } = useI18n();
    const route = useRoute(),
        router = useRouter();

    /** task-1582：只取一次 `?connection=<id>`（首个字符串 trim；空/非法 null），并清 query。 */
    function consumeDeepLinkConnectionId(): string | null {
        const raw = route.query.connection;
        if (raw !== undefined) {
            void router.replace({ query: { ...route.query, connection: undefined } });
        }
        const value = Array.isArray(raw) ? raw[0] : raw;
        return typeof value === "string" && value.trim() ? value.trim() : null;
    }

    function providerName(providerId: string): string {
        return (
            input.providers.value.find((provider) => provider.id === providerId)?.displayName ??
            providerId
        );
    }

    function scopeLabel(scope: ProviderScope): string {
        if (scope === "INSTANCE") return t("settings.providerHub.scopeInstance");
        if (scope === "WORKSPACE") return t("settings.providerHub.scopeWorkspace");
        return t("settings.providerHub.scopeUser");
    }

    function connectionNeedsKey(connection: ProviderConnection): boolean {
        const provider = input.providers.value.find((item) => item.id === connection.providerId);
        const credential = provider?.credential;
        const required =
            !!credential && credential.type !== "none" && credential.required !== false;
        return required && !connection.hasKey && !connection.credentialId;
    }

    function impactSummary(impact: DeleteImpact): string[] {
        const parts: string[] = [];
        if (impact.bindingCount > 0) {
            parts.push(
                t("settings.providerHub.impactModelBindings", {
                    count: impact.bindingCount,
                    scopes: impact.bindingUserScopes,
                }),
            );
        }
        if (impact.defaultTemplateRef) parts.push(t("settings.providerHub.impactDefaultTemplate"));
        if (impact.profileCount > 0)
            parts.push(t("settings.providerHub.impactProfiles", { count: impact.profileCount }));
        return parts;
    }

    function markVerifyTimedOut(connectionId: string) {
        toast.error(t("settingsLlm.providerHub.verifyTimeout"));
        const connection = input.configStore.providerConnections.find(
            (item) => item.id === connectionId,
        );
        if (connection && connection.status === "VERIFYING") connection.status = "UNVERIFIED";
    }

    function watchVerifyTerminal(connectionId: string) {
        input.verifyTimeouts.watch(
            connectionId,
            (id) => input.configStore.providerConnections.find((item) => item.id === id)?.status,
            markVerifyTimedOut,
        );
    }

    const credentialOwnerType = computed<CredentialOwnerType>(() => {
        if (input.formScope.value === "WORKSPACE") return "WORKSPACE";
        if (input.formScope.value === "INSTANCE") return "INSTANCE";
        return "USER";
    });
    const credentialOwnerId = computed(() =>
        credentialOwnerType.value === "WORKSPACE" ? (input.workspaceId ?? "") : "",
    );
    const modelDiscoveryUrlState = computed(() =>
        inspectModelDiscoveryUrl(input.form.baseUrl, input.form.modelDiscoveryUrl),
    );
    const modelDiscoveryFallbackUrl = computed(
        () => inspectModelDiscoveryUrl(input.form.baseUrl, "").effective,
    );

    async function loadCredentialOptions() {
        const ownerType = credentialOwnerType.value;
        const ownerId = credentialOwnerId.value;
        if (ownerType === "WORKSPACE" && !ownerId) {
            input.credentialOptions.value = [];
            input.credentialsError.value = t("settings.providerHub.credentialWorkspaceMissing");
            return;
        }
        input.credentialsLoading.value = true;
        input.credentialsError.value = "";
        try {
            const response = await api.listCredentials({
                ownerType,
                ...(ownerId ? { ownerId } : {}),
            });
            input.credentialOptions.value = response.credentials ?? [];
        } catch (cause) {
            input.credentialOptions.value = [];
            input.credentialsError.value =
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.credentialLoadFailed");
            logger.warn("Provider Hub credential options failed", cause);
        } finally {
            input.credentialsLoading.value = false;
        }
    }

    function resetForm(provider: ProviderDefinition, connection?: ProviderConnection) {
        input.selectedProvider.value = provider;
        input.editingConnection.value = connection ?? null;
        input.resourceLimits.value = null;
        input.formScope.value = connection?.scope ?? input.propsScope;
        input.form.label =
            connection?.label ??
            t("settings.providerHub.connectionNameFallback", {
                name: provider.displayName,
            });
        input.form.apiKey = "";
        input.form.credentialId = "";
        input.credentialChoice.value = connection ? "keep" : "inline";
        input.credentialsError.value = "";
        void loadCredentialOptions();
        input.form.apiType =
            (connection?.apiTypeId ?? provider.defaultApiType.apiTypeId) +
            "@" +
            (connection?.apiTypeVersion ?? provider.defaultApiType.version);
        input.typeImpact.value = null;
        input.confirmedTypeChange.value = false;
        input.targetDefaultKey.value = "";
        const pair = provider.supportedApiTypes.find(
            (item) =>
                item.apiTypeId === (connection?.apiTypeId ?? provider.defaultApiType.apiTypeId) &&
                item.version === (connection?.apiTypeVersion ?? provider.defaultApiType.version),
        );
        input.form.baseUrl =
            connection?.baseUrl ??
            (pair?.defaultBaseUrl !== undefined ? pair.defaultBaseUrl : provider.defaultBaseUrl) ??
            "";
        input.form.connectionKey = connection?.connectionKey ?? "default";
        input.form.modelDiscovery =
            connection?.modelDiscovery ?? pair?.modelDiscovery ?? provider.modelDiscovery;
        input.form.modelDiscoveryUrl = connection?.modelDiscoveryUrl ?? "";
        input.form.manualModels = connection?.manualModels.join("\n") ?? "";
        input.form.proxySelection = normalizeProviderProxySelection(connection?.proxySelection);
    }

    async function previewTypeChange() {
        const connection = input.editingConnection.value;
        const pair = input.formType.value;
        input.typeImpact.value = null;
        input.confirmedTypeChange.value = false;
        input.targetDefaultKey.value = "";
        if (!pair) return;
        input.form.baseUrl =
            pair.defaultBaseUrl ?? input.selectedProvider.value?.defaultBaseUrl ?? "";
        input.form.modelDiscovery =
            pair.modelDiscovery ?? input.selectedProvider.value?.modelDiscovery ?? "manual";
        input.form.modelDiscoveryUrl = "";
        try {
            if (connection) {
                const impact = await getConnectionTypeImpact(
                    connection.id,
                    pair.apiTypeId,
                    pair.version,
                );
                if (
                    input.editingConnection.value?.id !== connection.id ||
                    input.formType.value !== pair
                )
                    return;
                input.typeImpact.value = impact;
            }
            const options = await listVisibleTemplates();
            if (input.formType.value !== pair) return;
            input.templateOptions.value = options;
        } catch (cause) {
            logger.warn("Connection Type impact failed", cause);
            toast.error(
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.toastImpactFailed"),
            );
        }
    }

    function openPicker() {
        if (input.propsReadonly.value) return;
        input.pickerSearch.value = "";
        input.modalOpen.value = true;
    }

    function openConnect(provider: ProviderDefinition) {
        input.modalOpen.value = false;
        resetForm(provider);
        input.formOpen.value = true;
    }

    async function configureFirstMissingKey() {
        const first = input.needsKeyConnections.value[0];
        if (!first) return;
        input.search.value = "";
        input.selectedConnectionId.value = first.id;
        await nextTick();
        input.focusDetailCredential();
    }

    function closeForm() {
        if (input.saving.value) return;
        input.formOpen.value = false;
        input.selectedProvider.value = null;
        input.editingConnection.value = null;
        input.form.apiKey = "";
    }

    async function load() {
        input.loading.value = true;
        try {
            const catalog = await listProviderCatalog();
            input.providers.value = catalog.providers ?? [];
            await input.configStore.loadProviderConnections();
            const deepLinked = consumeDeepLinkConnectionId();
            try {
                const typeList = await request<{ types: ApiInputType[] }>("/api-input-types");
                input.apiInputTypes.value = typeList.types ?? [];
            } catch (cause) {
                logger.warn("API Type metadata load failed", cause);
                input.apiInputTypes.value = [];
            }
            if (deepLinked && input.connections.value.some((item) => item.id === deepLinked)) {
                input.selectedConnectionId.value = deepLinked;
            } else if (
                !input.connections.value.some(
                    (connection) => connection.id === input.selectedConnectionId.value,
                )
            ) {
                input.selectedConnectionId.value = input.connections.value[0]?.id ?? null;
            }
            await input.loadModels();
        } catch (cause: unknown) {
            logger.warn("Provider Hub load failed", cause);
            toast.error(
                cause instanceof Error ? cause.message : t("settings.providerHub.toastLoadFailed"),
            );
        } finally {
            input.loading.value = false;
        }
    }

    /**
     * A verify may have let CP's finalizer write the layer's default profile. Re-read the layer
     * before reporting success so the badge/ready state is the server's answer, not a local guess.
     */
    async function refreshDefaultsAfterVerify(connection: ProviderConnection): Promise<boolean> {
        try {
            await input.configStore.loadLayerDomains(input.currentLayer.value);
            input.refreshProfileWarning();
            const profile = input.storedProfile.value;
            return (
                !!profile &&
                profile.providerId === connection.providerId &&
                profile.connectionKey === connection.connectionKey
            );
        } catch (cause) {
            logger.warn("Provider defaults refresh after verify failed", cause);
            return false;
        }
    }

    async function reportVerifyReady(connection: ProviderConnection) {
        const defaultReady = await refreshDefaultsAfterVerify(connection);
        toast.success(
            t(
                defaultReady
                    ? "settings.providerHub.toastDefaultModelReady"
                    : "settings.providerHub.toastVerifyOk",
            ),
        );
    }

    function validateForm(): boolean {
        const provider = input.selectedProvider.value;
        if (!provider) return false;
        const pair = input.formType.value;
        if (!pair) return false;
        const existing = input.editingConnection.value;
        const label = input.form.label.trim();
        if (!label) {
            toast.error(t("settings.providerHub.toastLabelRequired"));
            return false;
        }
        if ([...label].length > 40) {
            toast.error(t("settings.providerHub.toastLabelTooLong"));
            return false;
        }
        // oxlint-disable-next-line no-control-regex -- 有意匹配控制字符（PLAN-0563 校验）
        if (/[\u0000-\u001f\u007f-\u009f\u2028\u2029]/.test(label)) {
            toast.error(t("settings.providerHub.toastLabelControl"));
            return false;
        }
        const duplicateLabel = input.connections.value.some(
            (item) =>
                item.id !== existing?.id &&
                item.providerId === provider.id &&
                item.scope === input.formScope.value &&
                item.label.trim().toLowerCase() === label.toLowerCase(),
        );
        const changedType =
            existing &&
            (existing.apiTypeId !== pair.apiTypeId || existing.apiTypeVersion !== pair.version);
        const defaultTemplate = input.formTemplates.value.find(
            (item) => templateKey(item) === input.targetDefaultKey.value,
        );
        if (
            changedType &&
            (!input.typeImpact.value ||
                !input.confirmedTypeChange.value ||
                (input.formOperation.value === "chat" && !defaultTemplate))
        ) {
            toast.error(t("settings.providerHub.toastTypePreviewRequired"));
            return false;
        }
        const inlineKey = input.form.apiKey.trim();
        const linkedCredentialId = input.form.credentialId.trim();
        const keepingBinding =
            input.credentialChoice.value === "keep" &&
            !!input.editingConnection.value?.credentialId;
        if (
            provider.credential.required &&
            !keepingBinding &&
            !input.editingConnection.value &&
            !linkedCredentialId &&
            !inlineKey
        ) {
            toast.error(t("settings.providerHub.toastApiKeyRequired"));
            return false;
        }
        const connectionKey = input.form.connectionKey.trim();
        if (!/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(connectionKey) || connectionKey.length > 64) {
            toast.error(t("settings.providerHub.toastKeyInvalid"));
            return false;
        }
        if (input.form.modelDiscovery === "remote-models" && input.form.modelDiscoveryUrl.trim()) {
            const issue = validateField(
                "provider.modelDiscoveryUrl",
                input.form.modelDiscoveryUrl,
            ).primaryIssue;
            if (issue) {
                toast.error(t(issue.messageKey));
                return false;
            }
            if (input.modelDiscoveryUrlState.value.kind === "cross-origin")
                toast.warning(t("settings.providerHub.modelDiscoveryUrlCrossOrigin"));
            toast.error(t("settings.providerHub.modelDiscoveryUrlUnsupported"));
            return false;
        }
        if (duplicateLabel) toast.warning(t("settings.providerHub.toastLabelDuplicate"));
        if (input.limitsHasError()) {
            toast.error(t("settings.providerHub.limitsPositiveInteger"));
            return false;
        }
        return true;
    }

    async function save() {
        if (!validateForm()) return;
        const provider = input.selectedProvider.value!;
        const pair = input.formType.value!;
        const existing = input.editingConnection.value;
        const label = input.form.label.trim();
        const connectionKey = input.form.connectionKey.trim();
        const inlineKey = input.form.apiKey.trim();
        const linkedCredentialId = input.form.credentialId.trim();
        const changedType =
            existing &&
            (existing.apiTypeId !== pair.apiTypeId || existing.apiTypeVersion !== pair.version);
        const defaultTemplate = input.formTemplates.value.find(
            (item) => templateKey(item) === input.targetDefaultKey.value,
        );
        input.saving.value = true;
        try {
            const payload: ProviderConnectionInput = {
                providerId: provider.id,
                label,
                scope: input.formScope.value,
                connectionKey,
                apiTypeId: pair.apiTypeId,
                apiTypeVersion: pair.version,
                ...(existing
                    ? {
                          expectedRevision:
                              input.typeImpact.value?.connectionRevision ?? existing.revision,
                      }
                    : {}),
                ...(changedType
                    ? {
                          confirmedTypeChange: true,
                          ...(defaultTemplate
                              ? {
                                    connectionDefaultTemplateRef: {
                                        layer: defaultTemplate.layer,
                                        templateId: defaultTemplate.templateId,
                                        version: defaultTemplate.version,
                                    },
                                }
                              : {}),
                      }
                    : {}),
                ...(input.credentialChoice.value === "bind" && linkedCredentialId
                    ? { credentialId: linkedCredentialId }
                    : {}),
                ...(input.credentialChoice.value === "inline" && inlineKey
                    ? { apiKey: inlineKey }
                    : {}),
                baseUrl: input.form.baseUrl.trim(),
                modelDiscovery: input.form.modelDiscovery,
                proxySelection: input.form.proxySelection,
                manualModels: input.form.manualModels
                    .split(/[,\n]/)
                    .map((item) => item.trim())
                    .filter(Boolean),
                ...(existing && input.resourceLimits.value ? input.resourceLimits.value : {}),
            };
            const connection = existing
                ? await updateProviderConnection(existing.id, payload)
                : await createProviderConnection(payload);
            input.selectedConnectionId.value = connection.id;
            input.configStore.invalidateProviderConnections();
            await load();
            toast.success(t("settings.providerHub.toastSaved"));
            if (connection.hasKey || connection.credentialId) {
                input.editingConnection.value = connection;
                input.credentialChoice.value = "keep";
                input.form.apiKey = "";
                input.form.credentialId = "";
                await verifyOnly();
            }
        } catch (cause: unknown) {
            logger.warn("Provider Hub save failed", cause);
            const problem = cause instanceof ApiError ? cause.problem : undefined;
            if (problem?.code === "PROVIDER_CONNECTION_LABEL_CONFLICT") {
                toast.error(t("settings.providerHub.toastLabelConflict"));
            } else if (
                problem?.code === "PROVIDER_CONNECTION_INVALID" &&
                problem.field === "label"
            ) {
                toast.error(t("settings.providerHub.toastLabelInvalid"));
            } else {
                toast.error(
                    cause instanceof Error
                        ? cause.message
                        : t("settings.providerHub.toastSaveFailed"),
                );
            }
            return;
        } finally {
            input.saving.value = false;
        }
        closeForm();
    }

    async function saveConnectionInput(payload: ProviderConnectionInput) {
        const connection = input.activeConnection.value;
        if (!connection || input.propsReadonly.value || input.savingConnection.value) return;
        const label = payload.label.trim();
        const duplicate = input.connections.value.some(
            (item) =>
                item.id !== connection.id &&
                item.providerId === payload.providerId &&
                item.scope === payload.scope &&
                item.label.trim().toLowerCase() === label.toLowerCase(),
        );
        if (duplicate) {
            toast.warning(t("settings.providerHub.toastLabelDuplicate"));
            return;
        }
        input.savingConnection.value = true;
        try {
            const updated = await updateProviderConnection(connection.id, payload);
            input.selectedConnectionId.value = updated.id;
            input.configStore.invalidateProviderConnections();
            await load();
            toast.success(t("settings.providerHub.toastSaved"));
        } catch (cause: unknown) {
            logger.warn("Provider Hub inline save failed", cause);
            const problem = cause instanceof ApiError ? cause.problem : undefined;
            if (problem?.code === "PROVIDER_CONNECTION_LABEL_CONFLICT") {
                toast.error(t("settings.providerHub.toastLabelConflict"));
            } else if (
                problem?.code === "PROVIDER_CONNECTION_INVALID" &&
                problem.field === "label"
            ) {
                toast.error(t("settings.providerHub.toastLabelInvalid"));
            } else {
                toast.error(
                    cause instanceof Error
                        ? cause.message
                        : t("settings.providerHub.toastSaveFailed"),
                );
            }
        } finally {
            input.savingConnection.value = false;
        }
    }

    async function saveDetailKey(apiKey: string) {
        const connection = input.activeConnection.value;
        const key = apiKey.trim();
        if (!connection || input.propsReadonly.value || input.savingConnection.value) return;
        if (!key) {
            toast.error(t("settings.providerHub.toastApiKeyRequired"));
            return;
        }
        input.savingConnection.value = true;
        try {
            const updated = await updateProviderConnection(connection.id, {
                apiKey: key,
                expectedRevision: connection.revision,
            });
            input.selectedConnectionId.value = updated.id;
            input.configStore.invalidateProviderConnections();
            await load();
            toast.success(t("settings.providerHub.credentialSaved"));
            // task-1671 ③: saving a new key must not leave the row in VERIFYING until a
            // second click. Reuse the existing verify entry, then let the terminal watcher
            // land the final READY / failure state.
            input.verifyTimeouts.clear(updated.id);
            const result = await verifyProviderConnection(updated.id);
            input.configStore.invalidateProviderConnections();
            await load();
            watchVerifyTerminal(updated.id);
            if (result.connection.status !== "READY") {
                toast.error(
                    t("settings.providerHub.toastStatus", {
                        status: input.statusLabel(result.connection.status),
                    }),
                );
            } else {
                await reportVerifyReady(result.connection);
            }
        } catch (cause: unknown) {
            logger.warn("Provider Hub credential save failed", cause);
            toast.error(
                cause instanceof Error && cause.message
                    ? cause.message
                    : t("settings.providerHub.toastSaveFailed"),
            );
        } finally {
            input.savingConnection.value = false;
        }
    }

    async function verifyOnly() {
        if (!validateForm()) return;
        const connection = input.editingConnection.value;
        if (!connection) {
            toast.error(t("settings.providerHub.verifyNeedsSave"));
            return;
        }
        const draftKey =
            input.credentialChoice.value === "inline" && input.form.apiKey.trim().length > 0;
        const storedBinding = connection.credentialId ?? "";
        const bindingChanged =
            input.credentialChoice.value === "bind" &&
            input.form.credentialId.trim() !== storedBinding;
        if (draftKey || bindingChanged) {
            toast.error(t("settings.providerHub.verifyNeedsSave"));
            return;
        }
        if (!connection.hasKey && !connection.credentialId) {
            toast.error(t("settings.providerHub.toastApiKeyRequired"));
            return;
        }
        input.verifyTimeouts.clear(connection.id);
        input.verifyingForm.value = true;
        try {
            const result = await verifyProviderConnection(connection.id);
            input.configStore.invalidateProviderConnections();
            await load();
            watchVerifyTerminal(connection.id);
            if (result.connection.status === "READY") {
                await reportVerifyReady(result.connection);
            } else {
                toast.error(
                    t("settings.providerHub.toastStatus", {
                        status: input.statusLabel(result.connection.status),
                    }),
                );
            }
        } catch (cause: unknown) {
            logger.warn("Provider Hub form verification failed", cause);
            toast.error(verifyFailureText(t, cause, t("settings.providerHub.toastVerifyFailed")));
        } finally {
            input.verifyingForm.value = false;
        }
    }

    async function verify(connection: ProviderConnection) {
        input.verifyTimeouts.clear(connection.id);
        input.verifyingId.value = connection.id;
        try {
            const result = await verifyProviderConnection(connection.id);
            input.configStore.invalidateProviderConnections();
            await load();
            watchVerifyTerminal(connection.id);
            if (result.connection.status === "READY") {
                await reportVerifyReady(result.connection);
            } else {
                toast.error(
                    t("settings.providerHub.toastStatus", {
                        status: input.statusLabel(result.connection.status),
                    }),
                );
            }
        } catch (cause: unknown) {
            logger.warn("Provider Hub verification failed", cause);
            toast.error(verifyFailureText(t, cause, t("settings.providerHub.toastVerifyFailed")));
        } finally {
            input.verifyingId.value = null;
        }
    }

    async function setAsDefault(connection: ProviderConnection, modelOverride?: string) {
        if (input.propsReadonly.value || input.savingDefault.value) return;
        const models = input.chatModelsOf(connection);
        const profile = input.storedProfile.value;
        const model =
            modelOverride ??
            (profile && models.includes(profile.model) ? profile.model : models[0]);
        if (!model) {
            toast.error(t("settings.providerHub.toastNoModel"));
            return;
        }
        input.savingDefault.value = true;
        try {
            await input.configStore.putLayerConfig(input.currentLayer.value, "model-config", {
                ...input.layerLlmEntries.value,
                profile: JSON.stringify({
                    providerId: connection.providerId,
                    connectionKey: connection.connectionKey,
                    model,
                }),
            });
            await input.configStore.loadLayerDomains(input.currentLayer.value);
            input.refreshProfileWarning();
            toast.success(
                modelOverride
                    ? t("settings.providerHub.toastDefaultModelUpdated")
                    : t("settings.providerHub.toastDefaultConnectionUpdated"),
            );
        } catch (cause) {
            logger.warn("Set default failed", cause);
            toast.error(
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.toastDefaultUpdateFailed"),
            );
        } finally {
            input.savingDefault.value = false;
        }
    }

    async function remove(connection: ProviderConnection) {
        input.deleteError.value = "";
        input.deleteImpact.value = null;
        input.deleteTarget.value = connection;
        input.deleteImpactLoading.value = true;
        try {
            input.deleteImpact.value = await getDeleteImpact(connection.id);
        } catch (cause: unknown) {
            logger.warn("Provider Hub delete impact failed", cause);
            input.deleteError.value =
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.toastDeletePreviewFailed");
        } finally {
            input.deleteImpactLoading.value = false;
        }
    }

    function closeDeleteDialog() {
        input.deleteTarget.value = null;
        input.deleteImpact.value = null;
        input.deleteError.value = "";
    }

    function cancelDelete() {
        if (input.deleting.value) return;
        closeDeleteDialog();
    }

    async function confirmDelete() {
        const target = input.deleteTarget.value;
        if (!target || input.deleting.value) return;
        input.deleting.value = true;
        input.deleteError.value = "";
        try {
            await deleteProviderConnection(target.id);
            input.configStore.invalidateProviderConnections();
            await load();
            toast.success(t("settings.providerHub.toastDeleted"));
            closeDeleteDialog();
        } catch (cause: unknown) {
            logger.warn("Provider Hub delete failed", cause);
            input.deleteError.value =
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.toastDeleteFailed");
        } finally {
            input.deleting.value = false;
        }
    }

    input.onMounted(() => {
        void load();
    });

    return {
        providerName,
        scopeLabel,
        connectionNeedsKey,
        impactSummary,
        markVerifyTimedOut,
        watchVerifyTerminal,
        credentialOwnerType,
        credentialOwnerId,
        modelDiscoveryUrlState,
        modelDiscoveryFallbackUrl,
        loadCredentialOptions,
        resetForm,
        previewTypeChange,
        openPicker,
        openConnect,
        configureFirstMissingKey,
        closeForm,
        load,
        validateForm,
        save,
        saveConnectionInput,
        saveDetailKey,
        verifyOnly,
        verify,
        setAsDefault,
        remove,
        closeDeleteDialog,
        cancelDelete,
        confirmDelete,
    };
}

export { completeFirstRunProviderSetup } from "./firstRunProviderSetup";
export type {
    FirstRunProviderSetupInput,
    FirstRunProviderSetupResult,
} from "./firstRunProviderSetup";
