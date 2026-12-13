import { defineStore } from "pinia";
import { ref } from "vue";
import { useLocalStorage } from "@vueuse/core";
import { type ModelCache } from "../types/provider";
import type { SessionModelBinding, ModelFavorite } from "../types";
import type { ProviderConnection } from "../types/providerConnection";
import { request } from "../composables/api";
import { listProviderConnections } from "../services/providerConnectionService";
import {
    CONFIG_DOMAINS,
    LAYER_DOMAINS,
    MERGED_CONFIG_KEY,
    MODEL_CACHE_KEY,
    MODEL_FAVORITES_KEY,
    SESSION_MODELS_KEY,
    isDomainReadableWithoutAdmin,
} from "./configDomains";
import type { ConfigImportReport, ConfigKeyMeta, ConfigLayer } from "./configDomains";
import { useConfigModelLayer } from "./configModelLayer";

/**
 * 配置层：workspace-default 是部署级共享默认值，workspace 是单个工作区行集；两者并存。
 * 全局设置仍是三层，SettingsLayer 必须与 ConfigLayer 同批收窄。
 */

/** 域 / 层 常量与类型（实现见 `configDomains`；这里原样再导出，导出面不变）。 */
export {
    CONFIG_DOMAINS,
    INSTANCE_DOMAINS,
    LAYER_DOMAINS,
    MODEL_CACHE_KEY,
    isDomainReadableWithoutAdmin,
} from "./configDomains";
export type {
    ChatModelSourceResolution,
    ChatModelSourceStatus,
    ConfigDomain,
    ConfigImportReport,
    ConfigKeyBounds,
    ConfigKeyMeta,
    ConfigLayer,
    ConfigSource,
} from "./configDomains";

export const useConfigStore = defineStore("config", () => {
    const mergedConfig = useLocalStorage<Record<string, Record<string, string>>>(
        MERGED_CONFIG_KEY,
        {},
    );
    const loading = ref(false),
        error = ref<string | null>(null);

    /**
     * Per-layer raw entries. `workspace`（per-workspace 层）与
     * `workspace-default`（部署级共享默认值）是两个不同的行集，都存在这里。
     */
    const layerConfig = ref<Record<ConfigLayer, Record<string, Record<string, string>>>>({
        instance: {},
        "workspace-default": {},
        workspace: {},
        user: {},
    });
    const layerLoading = ref(false);
    /**
     * **per-layer** 加载标志。`layerLoading` 是瞬时全局标志 —— 任何一层在飞的加载都会翻转它，
     * 而「首次加载遮罩」只能看**当前层**是否在加载。否则 A 层的加载会把 B 层的面板卸载，B 层重新挂载
     * 又发一次加载 ⇒ 自持回环（`SettingsDomainView.vue:99-105` 记的是同一条回环在另一个视图上的形态）。
     */
    const layerLoadingByLayer = ref<Record<ConfigLayer, boolean>>({
        instance: false,
        "workspace-default": false,
        workspace: false,
        user: false,
    });
    /** domain -> key -> env-effective value when an env overlay wins (decision #22). */
    const envOverridden = ref<Record<string, Record<string, string>>>({});
    /** Layer -> domain -> key -> provenance metadata. */
    const layerMeta = ref<Record<ConfigLayer, Record<string, Record<string, ConfigKeyMeta>>>>({
        instance: {},
        "workspace-default": {},
        workspace: {},
        user: {},
    });

    const modelCache = useLocalStorage<ModelCache>(MODEL_CACHE_KEY, { models: {}, providers: {} }),
        sessionModels = useLocalStorage<Record<string, SessionModelBinding>>(
            SESSION_MODELS_KEY,
            {},
        ),
        modelFavorites = useLocalStorage<ModelFavorite[]>(MODEL_FAVORITES_KEY, []),
        modelError = ref<string | null>(null),
        // Single-source provider connection list; consumers
        // subscribe here instead of issuing their own listProviderConnections.
        providerConnections = ref<ProviderConnection[]>([]),
        providerConnectionsLoaded = ref(false),
        providerConnectionsError = ref(false);
    let providerConnectionsInflight: Promise<void> | null = null;

    async function loadProviderConnections(options?: { force?: boolean }): Promise<void> {
        if (providerConnectionsLoaded.value && !options?.force) return;
        if (providerConnectionsInflight) return providerConnectionsInflight;
        providerConnectionsInflight = (async () => {
            try {
                const list = await listProviderConnections();
                providerConnections.value = list.connections ?? [];
                providerConnectionsLoaded.value = true;
                providerConnectionsError.value = false;
            } catch (cause) {
                // The composer must distinguish "not loaded" from
                // "load failed" so it does not claim "no connection recorded".
                providerConnectionsError.value = true;
                throw cause;
            }
        })();
        try {
            await providerConnectionsInflight;
        } finally {
            providerConnectionsInflight = null;
        }
    }

    /** Mutation hook: create/update/delete/verify must invalidate before reload. */
    function invalidateProviderConnections() {
        providerConnectionsLoaded.value = false;
        providerConnectionsError.value = false;
    }

    function findProviderForModel(modelId: string): string | undefined {
        for (const [catalogKey, catalog] of Object.entries(modelCache.value.providers ?? {})) {
            if (
                catalog.status === "ready" &&
                catalog.models.some((entry) => entry.name === modelId && entry.capabilities.chat)
            ) {
                return catalog.providerId ?? catalogKey;
            }
        }
        return undefined;
    }

    function migrateSessionModels() {
        try {
            const raw = sessionModels.value;
            let changed = false;
            for (const [sid, val] of Object.entries(raw)) {
                if (typeof val === "string") {
                    const provider = findProviderForModel(val as unknown as string);
                    raw[sid] = { provider: provider ?? "", model: val as unknown as string };
                    changed = true;
                }
            }
            if (changed) sessionModels.value = { ...raw };
        } catch {
            sessionModels.value = {};
        }
    }

    migrateSessionModels();

    async function fetchDomain(domain: string): Promise<Record<string, string>> {
        return request<Record<string, string>>(`/config/${domain}`);
    }

    /**
     * 入参是**能否读实例内容**，判据与 CP 同源 ——
     * `config/ConfigController.java:89-90` 的 `canReadInstanceContent()`（原子 `READ_INSTANCE_CONTENT`）
     * 决定 `GET /config/{domain}` 是否放行非白名单域（`:207-220`）。**不是能力位，也不是角色**：
     * 传 `auth.isAdmin` 会让「有原子无 `cap:instance:admin`」的账号少拉几个域（UI 比 CP 严）。
     * 非持有者按白名单过滤，CP 会 403 的域一个都不请求。
     */
    async function loadAllDomains(options?: { canReadInstanceContent?: boolean }) {
        loading.value = true;
        error.value = null;
        const domains = options?.canReadInstanceContent
            ? [...CONFIG_DOMAINS]
            : CONFIG_DOMAINS.filter(isDomainReadableWithoutAdmin);
        try {
            const results = await Promise.all(
                domains.map((d) => fetchDomain(d).then((data) => ({ domain: d, data }))),
            );
            const nextConfig: Record<string, Record<string, string>> = {};
            for (const { domain, data } of results) {
                nextConfig[domain] = data;
            }
            mergedConfig.value = nextConfig;
        } catch (e) {
            error.value = e instanceof Error ? e.message : "Failed to load config";
        } finally {
            loading.value = false;
        }
    }

    /** 读写 per-layer 标志，并让全局 `layerLoading` 继续反映「是否有任何层在加载」。 */
    function setLayerLoading(layer: ConfigLayer, nextLoading: boolean): void {
        layerLoadingByLayer.value = { ...layerLoadingByLayer.value, [layer]: nextLoading };
        layerLoading.value = Object.values(layerLoadingByLayer.value).some(Boolean);
    }

    /** 设置页的首次加载遮罩只认**当前层**，不认别的层在飞的加载。 */
    function isLayerLoading(layer: ConfigLayer): boolean {
        return layerLoadingByLayer.value[layer] ?? false;
    }

    /**
     * Load one layer's entries for all writable domains of that
     * layer, together with the env-lock metadata (`includeMeta=true`).
     */
    async function loadLayerDomains(
        layer: ConfigLayer,
        options: { workspaceId?: string | null } = {},
    ): Promise<void> {
        setLayerLoading(layer, true);
        error.value = null;
        try {
            const domains = LAYER_DOMAINS[layer];
            const workspaceId = layer === "workspace" ? (options.workspaceId ?? null) : null;
            if (layer === "workspace" && !workspaceId) {
                throw new Error("Workspace context is required");
            }
            const configPath = (domain: string): string =>
                layer === "workspace"
                    ? `/workspaces/${workspaceId}/config/${domain}`
                    : `/config/${domain}`;
            // **按域隔离**。`Promise.all` 让任一个域 500 时整层 reject ⇒ `layerConfig`
            // 永不落库 ⇒ 设置页 `hasLayerData` 恒假 ⇒ 首次加载遮罩反复卸载/重挂面板（README §0 的回环）。
            // 失败域仍必须显式呈现（`error` 落文案 + 调用方照旧收到 reject），不许变成静默成功。
            const settled = await Promise.allSettled(
                domains.map(async (domain) => {
                    const [body, metaBody] = await Promise.all([
                        request<{
                            domain: string;
                            entries: Record<string, string>;
                            envOverridden?: Record<string, string>;
                        }>(
                            layer === "workspace"
                                ? `${configPath(domain)}?layer=workspace&includeMeta=true`
                                : `${configPath(domain)}?layer=${layer}&includeMeta=true`,
                        ),
                        request<{ keys?: ConfigKeyMeta[] }>(
                            layer === "workspace"
                                ? `${configPath(domain)}/meta?layer=workspace`
                                : `/config/${domain}/meta?layer=${layer}`,
                        ),
                    ]);
                    return { domain, body, metaBody };
                }),
            );
            const nextLayer: Record<string, Record<string, string>> = {
                ...layerConfig.value[layer],
            };
            const nextEnv: Record<string, Record<string, string>> = { ...envOverridden.value };
            const nextMeta: Record<string, Record<string, ConfigKeyMeta>> = {
                ...layerMeta.value[layer],
            };
            const failedDomains: string[] = [];
            settled.forEach((result, index) => {
                const domain = domains[index];
                if (result.status === "fulfilled") {
                    const { body, metaBody } = result.value;
                    nextLayer[domain] = body.entries ?? {};
                    nextEnv[domain] = body.envOverridden ?? {};
                    nextMeta[domain] = Object.fromEntries(
                        (metaBody.keys ?? []).map((item) => [item.key, item]),
                    );
                    return;
                }
                failedDomains.push(domain);
            });
            layerConfig.value = { ...layerConfig.value, [layer]: nextLayer };
            envOverridden.value = nextEnv;
            layerMeta.value = { ...layerMeta.value, [layer]: nextMeta };
            if (failedDomains.length > 0) {
                const message = `config domains failed to load: ${failedDomains.join(", ")}`;
                error.value = message;
                throw new Error(message);
            }
        } catch (e) {
            error.value ??= e instanceof Error ? e.message : "Failed to load layer config";
            throw e;
        } finally {
            setLayerLoading(layer, false);
        }
    }

    /** Write one layer/domain through the unified layer endpoint. */
    async function putLayerConfig(
        layer: ConfigLayer,
        domain: string,
        write: {
            body: Record<string, string>;
            workspaceId?: string | null;
        },
    ): Promise<void> {
        const { body, workspaceId: requestedWorkspaceId } = write;
        const workspaceId = layer === "workspace" ? (requestedWorkspaceId ?? null) : null;
        if (layer === "workspace" && !workspaceId) {
            throw new Error("Workspace context is required");
        }
        await request(
            layer === "workspace"
                ? `/workspaces/${workspaceId}/config/${domain}`
                : `/config/${layer}/${domain}`,
            {
                method: "PUT",
                body: JSON.stringify(body),
            },
        );
    }

    /**
     * 清掉某层的一个键（workspace-default 用 `DELETE /config/workspace-default/{domain}/{key}`；
     * 清空后该键回落到 user/instance/code default）。
     */
    async function deleteLayerKey(
        layer: ConfigLayer,
        target: { domain: string; key: string; workspaceId?: string | null },
    ): Promise<void> {
        const { domain, key } = target;
        const workspaceId = layer === "workspace" ? (target.workspaceId ?? null) : null;
        if (layer === "workspace" && !workspaceId) {
            throw new Error("Workspace context is required");
        }
        await request(
            layer === "workspace"
                ? `/workspaces/${workspaceId}/config/${domain}/${encodeURIComponent(key)}`
                : `/config/${layer}/${domain}/${encodeURIComponent(key)}`,
            {
                method: "DELETE",
            },
        );
    }

    /** Clear one instance-layer default (falls back to code default). */
    async function deleteInstanceKey(domain: string, key: string): Promise<void> {
        await deleteLayerKey("instance", { domain, key });
    }

    /** Admin export (instance layer). */
    async function exportConfig(includeSecrets: boolean): Promise<string> {
        const data = await request<Record<string, unknown>>(
            `/config/export?layer=instance&includeSecrets=${includeSecrets}`,
        );
        return JSON.stringify(data, null, 2);
    }

    /** Admin import (instance layer, per-domain merge; credentials are never restored). */
    async function importConfig(content: string): Promise<ConfigImportReport> {
        return request<ConfigImportReport>("/config/import?layer=instance", {
            method: "POST",
            body: content,
        });
    }

    /**
     * 工作区智能体列表里的**默认模型**，key = workspaceId。
     *
     * 为什么不用参与者 view 上的 `defaultModelProvider/Name`：那是 CP 联表直读
     * （`SessionParticipantService.java:911-912`），**没有工作区 binding 门**；而真正决定
     * dispatch 的 `AgentPrincipalService#defaultModel` 要求主体在该工作区有 active binding。
     * 用 view 会对着一个"其实没绑上"的默认模型显示来源，所以这里按工作区读一遍
     * `GET /workspaces/{id}/agents`（与 CP 的 binding 门同构），缓存按 workspaceId 隔离
     * （切工作区天然失效，不需要 watch）。
     */
    /** 模型层（绑定 / 主体默认 / 来源判定）整体在 `configModelLayer`。 */
    const {
        ensureChatModelSource,
        ensureWorkspaceAgentDefaults,
        getActiveModel,
        getChatModels,
        getChatModelSource,
        invalidateWorkspaceAgentDefaults,
        isChatModelAvailable,
        setSessionModel,
        workspaceAgentDefaults,
        workspaceAgentDefaultsFailed,
        workspaceAgentDefaultsInflight,
    } = useConfigModelLayer({ modelCache, mergedConfig, sessionModels });

    function toggleFavorite(provider: string, model: string) {
        const idx = modelFavorites.value.findIndex(
            (f) => f.provider === provider && f.model === model,
        );
        if (idx >= 0) {
            modelFavorites.value = modelFavorites.value.filter((_, i) => i !== idx);
        } else {
            modelFavorites.value = [...modelFavorites.value, { provider, model }];
        }
    }

    function isFavorite(provider: string, model: string): boolean {
        return modelFavorites.value.some((f) => f.provider === provider && f.model === model);
    }

    function clearForUserSwitch() {
        mergedConfig.value = {};
        modelCache.value = { models: {}, providers: {} };
        sessionModels.value = {};
        modelFavorites.value = [];
        modelError.value = null;
        layerConfig.value = { instance: {}, "workspace-default": {}, workspace: {}, user: {} };
        envOverridden.value = {};
        layerMeta.value = { instance: {}, "workspace-default": {}, workspace: {}, user: {} };
        providerConnections.value = [];
        providerConnectionsLoaded.value = false;
        providerConnectionsError.value = false;
        // 主体默认模型是"某个工作区里某个主体的"数据，换用户必须一起丢。
        workspaceAgentDefaults.value = {};
        workspaceAgentDefaultsFailed.value = {};
        workspaceAgentDefaultsInflight.clear();
    }

    async function fetchModels() {
        try {
            modelError.value = null;
            const data = await request<{
                models?: Record<string, string[]>;
                providers?: typeof modelCache.value.providers;
                configRevision?: string;
            }>("/models");
            modelCache.value = {
                models: data.models ?? {},
                providers: data.providers ?? {},
                configRevision: data.configRevision,
                lastFetched: Date.now(),
            };
        } catch (e) {
            modelError.value = e instanceof Error ? e.message : "Failed to fetch models";
        }
    }

    return {
        mergedConfig,
        loading,
        error,
        layerConfig,
        layerLoading,
        layerLoadingByLayer,
        isLayerLoading,
        envOverridden,
        layerMeta,
        modelError,
        modelCache,
        modelFavorites,
        providerConnections,
        providerConnectionsLoaded,
        providerConnectionsError,
        loadProviderConnections,
        invalidateProviderConnections,
        fetchDomain,
        loadAllDomains,
        loadLayerDomains,
        putLayerConfig,
        deleteInstanceKey,
        exportConfig,
        importConfig,
        getActiveModel,
        getChatModelSource,
        ensureChatModelSource,
        ensureWorkspaceAgentDefaults,
        invalidateWorkspaceAgentDefaults,
        findProviderForModel,
        isChatModelAvailable,
        getChatModels,
        setSessionModel,
        toggleFavorite,
        isFavorite,
        clearForUserSwitch,
        fetchModels,
    };
});
