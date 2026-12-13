import { beforeEach, describe, expect, it, vi } from "vitest";
import type * as apiModule from "../../composables/api";
import {
    createProviderConnection,
    listProviderCatalog,
    listProviderConnections,
    updateProviderConnection,
    verifyProviderConnection,
} from "../providerConnectionService";
import type {
    ProviderCatalogResponse,
    ProviderConnectionListResponse,
    ProviderVerifyResponse,
} from "../providerConnectionService";
import type { ProviderConnection, ProviderConnectionInput } from "../../types/providerConnection";
import { completeFirstRunProviderSetup } from "../../components/settings/provider-hub/firstRunProviderSetup";

const requestMock = vi.hoisted(() =>
    vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
);

vi.mock("../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return { ...actual, request: requestMock };
});
vi.mock("../providerConnectionService", () => ({
    createProviderConnection:
        vi.fn<(input: ProviderConnectionInput) => Promise<ProviderConnection>>(),
    listProviderConnections: vi.fn<() => Promise<ProviderConnectionListResponse>>(),
    listProviderCatalog: vi.fn<() => Promise<ProviderCatalogResponse>>(),
    updateProviderConnection:
        vi.fn<
            (id: string, input: Partial<ProviderConnectionInput>) => Promise<ProviderConnection>
        >(),
    verifyProviderConnection: vi.fn<(id: string) => Promise<ProviderVerifyResponse>>(),
}));

const connection = {
    id: "connection-1",
    providerId: "deepseek",
    connectionKey: "default",
    operation: "chat",
    status: "READY",
};

function configStore(profileModel = "deepseek-flash") {
    const store = {
        layerConfig: {
            instance: { "model-config": { profile: "" } },
            user: { "model-config": { profile: "" } },
        },
        modelCache: {
            providers: {
                "connection-1": {
                    connectionId: "connection-1",
                    status: "ready" as const,
                    models: [{ name: "deepseek-flash", capabilities: { chat: true } }],
                },
            },
        },
        loadLayerDomains: vi.fn<(layer: "instance" | "user") => Promise<void>>(async (layer) => {
            store.layerConfig[layer]["model-config"].profile = JSON.stringify({
                providerId: "deepseek",
                connectionKey: "default",
                model: profileModel,
            });
        }),
        putLayerConfig: vi.fn<
            (
                layer: "instance" | "user",
                domain: string,
                write: { body: Record<string, string> },
            ) => Promise<void>
        >(async () => undefined),
        fetchModels: vi.fn<() => Promise<void>>(async () => undefined),
        ensureWorkspaceAgentDefaults: vi.fn<(workspaceId: string | null) => Promise<void>>(
            async () => undefined,
        ),
        invalidateWorkspaceAgentDefaults: vi.fn<(workspaceId?: string) => void>(),
    };
    return store;
}

function setup(config = configStore()) {
    return completeFirstRunProviderSetup({
        apiKey: "example-key",
        instanceAdmin: true,
        workspaceId: "workspace-1",
        configStore: config,
    });
}

beforeEach(() => {
    requestMock.mockReset();
    vi.mocked(listProviderCatalog).mockResolvedValue({
        catalogRevision: "1",
        providers: [
            {
                id: "deepseek",
                displayName: "DeepSeek",
                adapter: "native-litellm",
                modelDiscovery: "remote-models",
                credential: { type: "api-key", required: true },
                defaultBaseUrl: "https://api.deepseek.com/v1",
                defaultApiType: {
                    apiTypeId: "openai-chat-completions",
                    version: 1,
                    defaultBaseUrl: "https://api.deepseek.com/v1",
                    modelDiscovery: "remote-models",
                },
                supportedApiTypes: [],
                supports: { customBaseUrl: true, streaming: true },
            },
        ],
    });
    vi.mocked(listProviderConnections).mockResolvedValue({
        connections: [
            { ...connection, scope: "INSTANCE", revision: 1, hasKey: true, enabled: true },
        ] as never,
    });
    vi.mocked(updateProviderConnection).mockResolvedValue(connection as never);
    vi.mocked(createProviderConnection).mockResolvedValue(connection as never);
    vi.mocked(verifyProviderConnection).mockResolvedValue({
        connection: connection as never,
        models: [],
    });
});

describe("first-run provider setup completion gate", () => {
    it("returns success only after the default Lead has a model", async () => {
        requestMock.mockImplementation(async (path: string) => {
            if (path === "/bootstrap/first-run-provider/bind-agents") return {};
            if (path === "/workspaces/workspace-1/agents") {
                return {
                    agents: [
                        {
                            name: "Lead",
                            isDefault: true,
                            bound: true,
                            defaultModelProvider: "deepseek",
                            defaultModelName: "deepseek-flash",
                        },
                    ],
                };
            }
            throw new Error(`unexpected ${path}`);
        });
        const result = await setup();
        expect(result.errorCode).toBeNull();
        expect(result.model).toBe("deepseek-flash");
    });

    it("does not announce setup when the seeded Lead is still unbound", async () => {
        requestMock.mockImplementation(async (path: string) => {
            if (path === "/bootstrap/first-run-provider/bind-agents") return {};
            if (path === "/workspaces/workspace-1/agents") {
                return {
                    agents: [
                        {
                            name: "Lead",
                            isDefault: true,
                            bound: true,
                            defaultModelProvider: null,
                            defaultModelName: null,
                        },
                    ],
                };
            }
            throw new Error(`unexpected ${path}`);
        });
        const result = await setup();
        expect(result.errorCode).toBe("FIRST_RUN_LEAD_MODEL_MISSING");
    });

    it("does not announce setup when no workspace exists yet", async () => {
        requestMock.mockImplementation(async (path: string) => {
            if (path === "/bootstrap/first-run-provider/bind-agents") return {};
            if (path === "/workspaces") return [];
            throw new Error(`unexpected ${path}`);
        });
        const result = await completeFirstRunProviderSetup({
            apiKey: "example-key",
            instanceAdmin: true,
            configStore: configStore(),
        });
        expect(result.errorCode).toBe("FIRST_RUN_AGENT_BINDING_FAILED");
    });
});
