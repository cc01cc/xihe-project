/**
 * ProviderHub 的**目录派生**：连接分组 / 当前连接 / 模型目录（含默认连接置顶）/
 * 参数字段 dirty / 缺 key 连接 / 拉取模型。
 *
 * <p>从 `ProviderHub.vue` 抽出：这里只读组件传入的 ref/computed，不持有模板状态；
 * watch 与生命周期留在组件本体。判据与注释随实现原样搬家，行为不变。</p>
 */
import { computed, ref } from "vue";
import type { ComputedRef, Ref } from "vue";
import type { TypedTranslate } from "../../../i18n/useT";
import { chatModelNamesOf } from "../../../services/providerConnectionService";
import type { CatalogModel, ProviderCatalog } from "../../../types/provider";
import type { ProviderConnection, ProviderDefinition } from "../../../types/providerConnection";

/** 模型参数字段草稿（输入框里恒为字符串或 number）。 */
export type ModelParamDraft = {
    maxTokens: string | number;
    temperature: string | number;
    timeout: string | number;
};

/** 已存盘的模型参数（解析后）。 */
export type StoredModelParam = {
    maxTokens?: number;
    temperature?: number;
    timeout?: number;
};

export interface ProviderHubCatalogInput {
    providers: Ref<ProviderDefinition[]>;
    connections: ComputedRef<ProviderConnection[]>;
    search: Ref<string>;
    defaultConnection: ComputedRef<ProviderConnection | null>;
    storedProfile: ComputedRef<{ model?: string | null } | null>;
    selectedConnectionId: Ref<string | null>;
    editingConnection: Ref<ProviderConnection | null>;
    modelCatalogs: Ref<Record<string, ProviderCatalog>>;
    modelsError: Ref<boolean>;
    paramDrafts: Record<string, ModelParamDraft | undefined>;
    storedModelParams: ComputedRef<Record<string, StoredModelParam>>;
    t: TypedTranslate;
    loadModels: () => Promise<void>;
}

export function useProviderHubCatalog(input: ProviderHubCatalogInput) {
    const {
        providers,
        connections,
        search,
        defaultConnection,
        storedProfile,
        selectedConnectionId,
        editingConnection,
        modelCatalogs,
        modelsError,
        paramDrafts,
        storedModelParams,
        t,
        loadModels,
    } = input;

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
            providers.value.find(
                (provider) => provider.id === activeConnection.value?.providerId,
            ) ?? null,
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
        if (catalog?.connectionId === connection.id)
            return catalog.models.map((model) => model.name);
        return connection.modelDiscovery === "manual" ? connection.manualModels : [];
    });
    const activeHasChatModels = computed(
        () => !!activeConnection.value && (activeModelCatalog.value?.models.length ?? 0) > 0,
    );
    const isDefaultConnectionActive = computed(
        () =>
            !!defaultConnection.value && activeConnection.value?.id === defaultConnection.value.id,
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

    return {
        connectedProviderIds,
        connectionGroups,
        activeConnection,
        activeProvider,
        activeModelCatalog,
        activeModelCount,
        activeModels,
        activeHasChatModels,
        isDefaultConnectionActive,
        displayModels,
        parseParamValue,
        draftDirty,
        activeModelDetails,
        orphanNotice,
        pullingModels,
        pulledModelCount,
        needsKeyConnections,
        chatModelsOf,
        pullModels,
    };
}
