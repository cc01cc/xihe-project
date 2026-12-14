import { computed, type ComputedRef, type Ref } from "vue";
import { useQueryClient } from "@tanstack/vue-query";
import { useRuntimeT, useT } from "@/i18n/useT";
import { useRoute, useRouter } from "vue-router";
import { toast } from "vue-sonner";
import { logger } from "../../../lib/logger";
import {
    PROVIDER_CATALOG_STALE_MS,
    fetchApiInputTypes,
    fetchProviderDefinitions,
    providerCatalogQueryKeys,
} from "../../../services/queries/providerQueries";

import { api } from "../../../composables/api";
import {
    inspectModelDiscoveryUrl,
    type ConnectionTypeImpact,
    type DeleteImpact,
} from "../../../services/providerConnectionService";
import { type TemplateOption } from "../../../services/apiRequestTemplates";
import type {
    ApiInputType,
    ProviderConnection,
    ProviderDefinition,
    ProviderScope,
} from "../../../types/providerConnection";
import type { ProviderCatalog } from "../../../types/provider";
import type { CredentialOwnerType, CredentialSummary } from "../../../types";

import { createProviderConnectionFormOps } from "./providerConnectionFormOps";
import { createProviderConnectionPersistence } from "./providerConnectionPersistence";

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
            write: { body: Record<string, string>; workspaceId?: string | null },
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
    const queryClient = useQueryClient();
    const t = useT();
    const runtimeT = useRuntimeT();
    const route = useRoute(),
        router = useRouter();

    /** 只取一次 `?connection=<id>`（首个字符串 trim；空/非法 null），并清 query。 */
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

    async function load() {
        input.loading.value = true;
        try {
            input.providers.value = await queryClient.query({
                queryKey: providerCatalogQueryKeys.definitions(),
                queryFn: fetchProviderDefinitions,
                staleTime: PROVIDER_CATALOG_STALE_MS,
            });
            await input.configStore.loadProviderConnections();
            const deepLinked = consumeDeepLinkConnectionId();
            try {
                // 同族的静态元数据：原先手写 request 调 /api-input-types，也收进共享键。
                input.apiInputTypes.value = await queryClient.query({
                    queryKey: providerCatalogQueryKeys.apiInputTypes(),
                    queryFn: fetchApiInputTypes,
                    staleTime: PROVIDER_CATALOG_STALE_MS,
                });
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

    const formOps = createProviderConnectionFormOps({
        input,
        t: runtimeT,
        loadCredentialOptions,
    });
    const { closeForm, validateForm } = formOps;

    const persistence = createProviderConnectionPersistence({
        input,
        t: runtimeT,
        validateForm,
        load,
        closeForm,
        watchVerifyTerminal,
        reportVerifyReady,
    });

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
        load,
        ...formOps,
        ...persistence,
    };
}

export { completeFirstRunProviderSetup } from "./firstRunProviderSetup";
export type {
    FirstRunProviderSetupInput,
    FirstRunProviderSetupResult,
} from "./firstRunProviderSetup";
