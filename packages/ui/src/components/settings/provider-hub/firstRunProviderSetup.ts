import {
    createProviderConnection,
    listProviderCatalog,
    listProviderConnections,
    updateProviderConnection,
    verifyProviderConnection,
} from "../../../services/providerConnectionService";
import { request } from "../../../composables/api";
import type { ProviderCatalog } from "../../../types/provider";
import type {
    ProviderConnection,
    ProviderDefinition,
    ProviderScope,
} from "../../../types/providerConnection";

export interface FirstRunProviderSetupInput {
    apiKey: string;
    instanceAdmin: boolean;
    workspaceId?: string | null;
    configStore: {
        loadLayerDomains: (layer: "instance" | "user") => Promise<void>;
        putLayerConfig: (
            layer: "instance" | "user",
            domain: string,
            write: { body: Record<string, string> },
        ) => Promise<void>;
        layerConfig: Record<"instance" | "user", Record<string, Record<string, string>>>;
        fetchModels: () => Promise<void>;
        modelCache: {
            providers?: Record<string, ProviderCatalog | undefined>;
        };
        ensureWorkspaceAgentDefaults?: (workspaceId: string | null) => Promise<void>;
        invalidateWorkspaceAgentDefaults?: (workspaceId?: string) => void;
    };
}

export interface FirstRunProviderSetupResult {
    connection: ProviderConnection;
    model: string | null;
    models: string[];
    errorCode: string | null;
    workspaceId?: string | null;
}

/**
 * one-page first-install credential path. It deliberately reuses the existing
 * catalog / connection / verify / config services instead of introducing a second credential
 * or model store. The connection layer decides the profile layer: an instance administrator
 * updates the shared INSTANCE row, every other user writes their own USER override.
 */
export async function completeFirstRunProviderSetup(
    input: FirstRunProviderSetupInput,
): Promise<FirstRunProviderSetupResult> {
    const apiKey = input.apiKey.trim();
    if (!apiKey) throw new Error("PROVIDER_KEY_REQUIRED");

    const catalog = await listProviderCatalog();
    const provider = catalog.providers.find((item) => item.id === "deepseek");
    if (!provider) throw new Error("PROVIDER_CATALOG_MISSING");

    const targetScope: ProviderScope = input.instanceAdmin ? "INSTANCE" : "USER";
    const targetLayer = input.instanceAdmin ? ("instance" as const) : ("user" as const);
    const visible = await listProviderConnections();
    const sameLayer = (visible.connections ?? []).filter(
        (connection) => connection.providerId === provider.id && connection.scope === targetScope,
    );
    const defaultConnection = sameLayer.find(
        (connection) => connection.connectionKey === "default",
    );
    if (!defaultConnection && sameLayer.length > 1) {
        return {
            connection: sameLayer[0],
            model: null,
            models: [],
            errorCode: "PROVIDER_CONNECTION_AMBIGUOUS",
        };
    }
    const existing = defaultConnection ?? sameLayer[0];
    let connection: ProviderConnection;
    if (existing) {
        connection = await updateProviderConnection(existing.id, {
            apiKey,
            expectedRevision: existing.revision,
        });
    } else {
        const pair = provider.defaultApiType;
        connection = await createProviderConnection({
            providerId: provider.id,
            label: "DeepSeek",
            scope: targetScope,
            connectionKey: "default",
            apiKey,
            apiTypeId: pair.apiTypeId,
            apiTypeVersion: pair.version,
            baseUrl: pair.defaultBaseUrl ?? provider.defaultBaseUrl ?? undefined,
            modelDiscovery: pair.modelDiscovery ?? provider.modelDiscovery,
        });
    }

    const verified = await verifyProviderConnection(connection.id);
    let current = verified.connection;
    const deadline = Date.now() + 30_000;
    while (current.status === "VERIFYING" && Date.now() <= deadline) {
        await new Promise((resolve) => setTimeout(resolve, 400));
        const list = await listProviderConnections();
        current = (list.connections ?? []).find((item) => item.id === connection.id) ?? current;
    }
    if (current.status !== "READY") {
        return {
            connection: current,
            model: null,
            models: [],
            errorCode: current.lastErrorCode ?? "PROVIDER_VERIFY_FAILED",
        };
    }

    // The verify endpoint only flips lifecycle state; model discovery is the separate
    // `/models` projection (`configStore.fetchModels`). The catalog also declares a
    // default, which keeps the wizard usable while the discovery cache catches up.
    await input.configStore.fetchModels();
    const discovered = (input.configStore.modelCache.providers?.[current.id]?.models ?? [])
        .filter((model) => model.capabilities?.chat)
        .map((model) => model.name);
    const declared = (provider as ProviderDefinition & { models?: string[] }).models ?? [];
    const preferred =
        (provider as ProviderDefinition & { defaultModel?: string }).defaultModel ??
        "deepseek-flash";
    const models = discovered.length
        ? discovered
        : declared.length
          ? declared
          : preferred
            ? [preferred]
            : [];
    const model =
        models.find((name) => name === "deepseek-flash") ??
        models.find((name) => name === preferred) ??
        models[0] ??
        null;
    if (!model) {
        return {
            connection: current,
            model: null,
            models,
            errorCode: "PROVIDER_MODEL_MISSING",
        };
    }

    await input.configStore.loadLayerDomains(targetLayer);
    const currentConfig = input.configStore.layerConfig[targetLayer]?.["model-config"] ?? {};
    await input.configStore.putLayerConfig(targetLayer, "model-config", {
        body: {
            ...currentConfig,
            profile: JSON.stringify({
                providerId: current.providerId,
                connectionKey: current.connectionKey,
                model,
            }),
        },
    });
    // the effective profile is not enough for a new Session. The seeded Agent's own
    // model intent is resolved first, so leave the same catalog-declared model on those subjects.
    // The server owns the owner check and the seeded-subject filter; the browser sends no ids.
    try {
        await request("/bootstrap/first-run-provider/bind-agents", {
            method: "POST",
            body: JSON.stringify({ providerId: current.providerId }),
        });
        const workspaceId = input.workspaceId ?? (await firstWorkspaceId());
        if (!workspaceId) throw new Error("FIRST_RUN_WORKSPACE_MISSING");
        await verifySeededLeadBinding(workspaceId, input.configStore);
    } catch (cause) {
        const code =
            cause instanceof Error && cause.message === "FIRST_RUN_LEAD_MODEL_MISSING"
                ? "FIRST_RUN_LEAD_MODEL_MISSING"
                : "FIRST_RUN_AGENT_BINDING_FAILED";
        return {
            connection: current,
            model,
            models,
            errorCode: code,
        };
    }
    return { connection: current, model, models, errorCode: null };
}

/**
 * The provider step is only complete when the next Session can actually resolve
 * the seeded Lead's model. A READY provider profile is not enough: the Agent
 * binding is a second write, and a partial failure there previously let the
 * wizard announce success before the first "Agent unbound" screen.
 */
async function verifySeededLeadBinding(
    workspaceId: string,
    configStore: FirstRunProviderSetupInput["configStore"],
): Promise<void> {
    configStore.invalidateWorkspaceAgentDefaults?.(workspaceId);
    if (configStore.ensureWorkspaceAgentDefaults) {
        await configStore.ensureWorkspaceAgentDefaults(workspaceId);
    }
    const agents = await request<{
        agents?: Array<{
            principalId?: string;
            name?: string;
            isDefault?: boolean;
            bound?: boolean;
            disabled?: boolean;
            defaultModelProvider?: string | null;
            defaultModelName?: string | null;
        }>;
    }>(`/workspaces/${encodeURIComponent(workspaceId)}/agents`);
    const lead = (agents.agents ?? []).find((agent) => agent.isDefault === true);
    const hasModel =
        Boolean((lead?.defaultModelProvider ?? "").trim()) &&
        Boolean((lead?.defaultModelName ?? "").trim());
    if (lead && lead.bound !== false && lead.disabled !== true && hasModel) return;
    throw new Error("FIRST_RUN_LEAD_MODEL_MISSING");
}

async function firstWorkspaceId(): Promise<string | null> {
    const workspaces = await request<Array<{ id?: string }>>("/workspaces");
    return workspaces.length === 1 && workspaces[0]?.id ? workspaces[0].id : null;
}
