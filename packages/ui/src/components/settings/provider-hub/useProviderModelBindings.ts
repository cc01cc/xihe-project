import { computed, type ComputedRef, type Ref } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { logger } from "../../../lib/logger";
import { chatModelNamesOf } from "../../../services/providerConnectionService";
import type { ProviderCatalog } from "../../../types/provider";
import type { ProviderConnection } from "../../../types/providerConnection";
import type { LlmProviderProfile } from "../../../services/llmProviderProfile";
import {
    type readTemplateConfig,
    templateKey,
    type TemplateOption,
    type TemplateRef,
} from "../../../services/apiRequestTemplates";
import { profileReadiness } from "../llmProfileNotices";

export interface ProviderModelBindingsInput {
    activeConnection: ComputedRef<ProviderConnection | undefined>;
    connections: ComputedRef<ProviderConnection[]>;
    modelCatalogs: Ref<Record<string, ProviderCatalog>>;
    modelsError: Ref<boolean>;
    modelsErrorMessage: Ref<string>;
    modelsLoadedOnce: Ref<boolean>;
    templateOptions: Ref<TemplateOption[]>;
    ownerTemplateEntries: Ref<Record<string, string>>;
    userTemplateEntries: Ref<Record<string, string>>;
    bindingBusy: Ref<boolean>;
    readonly: ComputedRef<boolean>;
    currentLayer: ComputedRef<"instance" | "user">;
    layerLlmEntries: ComputedRef<Record<string, string>>;
    storedProfile: ComputedRef<LlmProviderProfile | null>;
    profileWarning: Ref<"unverified" | "ghost" | null>;
    isDefaultConnectionActive: ComputedRef<boolean>;
    activeModels: ComputedRef<string[]>;
    readTemplateConfig: typeof readTemplateConfig;
    paramDrafts: Record<
        string,
        { maxTokens: string | number; temperature: string | number; timeout: string | number }
    >;
    expandedModel: Ref<string | null>;
    savingParams: Ref<boolean>;
    storedModelParams: ComputedRef<
        Record<string, { maxTokens?: number; temperature?: number; timeout?: number }>
    >;
    putLayerConfig: (
        layer: "instance" | "user",
        domain: string,
        write: { body: Record<string, string> },
    ) => Promise<void>;
    loadLayerDomains: (layer: "instance" | "user") => Promise<void>;
    request: <T>(path: string, init?: RequestInit) => Promise<T>;
}

export function useProviderModelBindings(input: ProviderModelBindingsInput) {
    const { t } = useI18n();

    function parseMap<T>(source?: string): Record<string, T> {
        if (!source) return {};
        try {
            return JSON.parse(source) as Record<string, T>;
        } catch (cause) {
            logger.warn("Invalid template binding configuration", cause);
            return {};
        }
    }

    const connectionDefaults = computed(() =>
        parseMap<TemplateRef>(input.ownerTemplateEntries.value.connectionDefaultTemplates),
    );
    const modelBindings = computed(() =>
        parseMap<Record<string, TemplateRef>>(
            input.userTemplateEntries.value.providerModelBindings,
        ),
    );
    const activeTemplates = computed(() =>
        input.templateOptions.value.filter(
            (item) =>
                item.apiTypeId === input.activeConnection.value?.apiTypeId &&
                item.apiTypeVersion === input.activeConnection.value?.apiTypeVersion,
        ),
    );
    const orphanModels = computed(() => {
        const connection = input.activeConnection.value;
        if (!connection) return [];
        const bound = Object.keys(modelBindings.value[connection.id] ?? {});
        const active = new Set(input.activeModels.value);
        return bound.filter((model) => !active.has(model));
    });

    function refOnly(item: TemplateRef): TemplateRef {
        return { layer: item.layer, templateId: item.templateId, version: item.version };
    }

    function currentDefaultKey() {
        const connection = input.activeConnection.value;
        const binding = connection && connectionDefaults.value[connection.id];
        return binding ? templateKey(binding) : "";
    }

    function currentModelKey(model: string) {
        const binding =
            input.activeConnection.value &&
            modelBindings.value[input.activeConnection.value.id]?.[model];
        return binding ? templateKey(binding) : "";
    }

    function templateOptionLabel(item: TemplateOption): string {
        const name = item.name.trim();
        const version = String(item.version);
        const existing = /(?:^|[\s·])v([\w.]+)$/.exec(name);
        if (existing && existing[1] === version) return name;
        return name + " v" + version;
    }

    function templateLabelFor(key: string, fallback: string) {
        if (!key) return fallback;
        const item = activeTemplates.value.find((candidate) => templateKey(candidate) === key);
        return item ? templateOptionLabel(item) : key;
    }

    const defaultTemplateLabel = computed(() =>
        templateLabelFor(currentDefaultKey(), t("settings.providerHub.builtinTemplate")),
    );

    function modelTemplateLabel(model: string) {
        return templateLabelFor(currentModelKey(model), t("settings.providerHub.inheritTemplate"));
    }

    async function saveBinding(model: string | null, value: string) {
        const connection = input.activeConnection.value;
        if (!connection || input.bindingBusy.value || input.readonly.value) return;
        const option = activeTemplates.value.find((item) => templateKey(item) === value);
        if (value && !option) return;
        input.bindingBusy.value = true;
        try {
            const layer = input.currentLayer.value;
            const entries = await input.readTemplateConfig(layer);
            if (model === null) {
                const refs = parseMap<TemplateRef>(entries.connectionDefaultTemplates);
                if (option) refs[connection.id] = refOnly(option);
                else delete refs[connection.id];
                entries.connectionDefaultTemplates = JSON.stringify(refs);
            } else {
                const refs = parseMap<Record<string, TemplateRef>>(entries.providerModelBindings);
                const models = { ...refs[connection.id] };
                if (option) models[model] = refOnly(option);
                else delete models[model];
                if (Object.keys(models).length) refs[connection.id] = models;
                else delete refs[connection.id];
                entries.providerModelBindings = JSON.stringify(refs);
            }
            await input.request(`/config/${layer}/model-config`, {
                method: "PUT",
                body: JSON.stringify(entries),
            });
            if (input.activeConnection.value?.id !== connection.id) return;
            if (model === null) input.ownerTemplateEntries.value = entries;
            else input.userTemplateEntries.value = entries;
        } catch (cause) {
            logger.warn("Template binding save failed", cause);
            toast.error(
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.toastTemplateBindingFailed"),
            );
        } finally {
            input.bindingBusy.value = false;
        }
    }

    function refreshProfileWarning(): void {
        const readiness = profileReadiness(input.storedProfile.value, input.connections.value);
        input.profileWarning.value =
            readiness === "unverified" || readiness === "ghost" ? readiness : null;
    }

    function toggleModel(model: string) {
        if (input.expandedModel.value === model) {
            input.expandedModel.value = null;
            return;
        }
        input.expandedModel.value = model;
        const stored = input.storedModelParams.value[model] ?? {};
        input.paramDrafts[model] = {
            maxTokens: stored.maxTokens?.toString() ?? "",
            temperature: stored.temperature?.toString() ?? "",
            timeout: stored.timeout?.toString() ?? "",
        };
    }

    async function saveModelParams(model: string) {
        if (input.readonly.value || input.savingParams.value) return;
        const draft = input.paramDrafts[model];
        if (!draft) return;
        input.savingParams.value = true;
        try {
            await input.putLayerConfig(input.currentLayer.value, "model-config", {
                body: {
                    ...input.layerLlmEntries.value,
                    modelParams: JSON.stringify({
                        ...input.storedModelParams.value,
                        [model]: {
                            maxTokens: parseParamValue(draft.maxTokens),
                            temperature: parseParamValue(draft.temperature),
                            timeout: parseParamValue(draft.timeout),
                        },
                    }),
                },
            });
            await input.loadLayerDomains(input.currentLayer.value);
            refreshProfileWarning();
            toast.success(t("settings.providerHub.toastParamsSaved"));
        } catch (cause) {
            logger.warn("Model params save failed", cause);
            toast.error(
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.toastParamsSaveFailed"),
            );
        } finally {
            input.savingParams.value = false;
        }
    }

    function chatModelsOf(connection: ProviderConnection): string[] {
        return chatModelNamesOf(connection, input.modelCatalogs.value);
    }

    function isDefaultModel(model: string): boolean {
        return input.isDefaultConnectionActive.value && input.storedProfile.value?.model === model;
    }

    function isDriftedDefaultModel(model: string): boolean {
        return (
            isDefaultModel(model) &&
            !!input.activeConnection.value &&
            !input.activeModels.value.includes(model)
        );
    }

    async function loadModels() {
        try {
            const data = await input.request<{
                providers?: Record<string, ProviderCatalog>;
            }>("/models");
            input.modelCatalogs.value = data.providers ?? {};
            input.modelsError.value = false;
            input.modelsErrorMessage.value = "";
            input.modelsLoadedOnce.value = true;
        } catch (cause: unknown) {
            input.modelCatalogs.value = {};
            input.modelsError.value = true;
            input.modelsErrorMessage.value =
                cause instanceof Error && cause.message
                    ? cause.message
                    : t("settings.providerHub.modelsError");
            logger.warn("Provider Hub models load failed", cause);
        }
    }

    return {
        parseMap,
        connectionDefaults,
        modelBindings,
        activeTemplates,
        refOnly,
        currentDefaultKey,
        currentModelKey,
        templateOptionLabel,
        templateLabelFor,
        defaultTemplateLabel,
        modelTemplateLabel,
        saveBinding,
        refreshProfileWarning,
        toggleModel,
        saveModelParams,
        chatModelsOf,
        isDefaultModel,
        isDriftedDefaultModel,
        orphanModels,
        loadModels,
    };
}

function parseParamValue(raw: string | number): number | undefined {
    const trimmed = String(raw).trim();
    if (!trimmed) return undefined;
    const value = Number(trimmed);
    return Number.isFinite(value) ? value : undefined;
}
