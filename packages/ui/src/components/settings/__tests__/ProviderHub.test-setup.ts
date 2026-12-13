import { beforeEach, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { config, flushPromises, mount } from "@vue/test-utils";
import { createMemoryHistory, createRouter } from "vue-router";
import ProviderHub from "../ProviderHub.vue";
import type { ProviderConnection, ProviderDefinition } from "../../../types/providerConnection";
import {
    createProviderConnection,
    listProviderCatalog,
    listProviderConnections,
    updateProviderConnection,
    verifyProviderConnection,
} from "../../../services/providerConnectionService";
import { api, request } from "../../../composables/api";
import { listVisibleTemplates, readTemplateConfig } from "../../../services/apiRequestTemplates";
import { useConfigStore } from "../../../stores/config";
import { i18n } from "../../../i18n";
import { createQueryClientPlugin } from "../../../lib/queryClient";
import type * as apiRequestTemplatesModule from "../../../services/apiRequestTemplates";
import type * as providerConnectionServiceModule from "../../../services/providerConnectionService";
import type * as apiModule from "../../../composables/api";

// install the real i18n plugin so template strings resolve.
config.global.plugins = [createQueryClientPlugin(), i18n];

vi.mock("../../../services/apiRequestTemplates", async (importOriginal) => ({
    ...(await importOriginal<typeof apiRequestTemplatesModule>()),
    listVisibleTemplates: vi.fn<typeof listVisibleTemplates>(),
    readTemplateConfig: vi.fn<typeof readTemplateConfig>(),
}));

// 改为 spread importOriginal —— `chatModelNamesOf` **保持真实现**（它是「一条连接下可用于
// 对话的模型」的唯一口径，ProviderHub 现在委托它而不是持副本）。先前是 factory-only mock，只列了网络
// 函数 ⇒ 组件一旦用到未列出的导出就是 undefined，渲染直接抛（本次迁移实测 8 条红）。与
// InstanceAgentsPanel.spec.ts 同口径：只换需要断言的网络面，纯函数留真。
vi.mock("../../../services/providerConnectionService", async (importOriginal) => ({
    ...(await importOriginal<typeof providerConnectionServiceModule>()),
    listProviderCatalog: vi.fn<typeof providerConnectionServiceModule.listProviderCatalog>(),
    listProviderConnections:
        vi.fn<typeof providerConnectionServiceModule.listProviderConnections>(),
    createProviderConnection:
        vi.fn<typeof providerConnectionServiceModule.createProviderConnection>(),
    updateProviderConnection:
        vi.fn<typeof providerConnectionServiceModule.updateProviderConnection>(),
    verifyProviderConnection:
        vi.fn<typeof providerConnectionServiceModule.verifyProviderConnection>(),
    deleteProviderConnection:
        vi.fn<typeof providerConnectionServiceModule.deleteProviderConnection>(),
    getDeleteImpact: vi.fn<typeof providerConnectionServiceModule.getDeleteImpact>(),
}));
vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof request>(),
        // ProviderHub 的凭据候选走 api.listCredentials。其余 api 面保持真实现
        // （既有断言只看 request 的调用），只把这一个方法换成替身，避免 jsdom 里打真网络。
        api: { ...actual.api, listCredentials: vi.fn<typeof actual.api.listCredentials>() },
    };
});
vi.mock("../../../lib/logger", () => ({ logger: { warn: vi.fn<(...args: unknown[]) => void>() } }));
vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
        warning: vi.fn<(message: string) => void>(),
    },
}));

export const provider: ProviderDefinition = {
    id: "example",
    displayName: "Example",
    adapter: "openai-compatible",
    defaultBaseUrl: "https://example.test/v1",
    modelDiscovery: "remote-models",
    credential: { type: "api-key", required: true },
    supports: { customBaseUrl: true, streaming: true },
    supportedApiTypes: [{ apiTypeId: "openai-chat-completions", version: 1 }],
    defaultApiType: { apiTypeId: "openai-chat-completions", version: 1 },
};
export const user: ProviderConnection = {
    id: "user-connection",
    providerId: provider.id,
    connectionKey: "primary",
    apiTypeId: "openai-chat-completions",
    apiTypeVersion: 1,
    operation: "chat",
    label: "User connection",
    scope: "USER",
    baseUrl: "https://example.test/v1",
    modelDiscovery: "curated",
    manualModels: ["preserved-manual-model"],
    hasKey: true,
    enabled: true,
    status: "READY",
    revision: 1,
};
export const workspace: ProviderConnection = {
    ...user,
    id: "workspace-connection",
    scope: "WORKSPACE",
    label: "Workspace connection",
    apiTypeId: "other-type",
};

export async function mountHub(readonly = false) {
    const wrapper = mount(ProviderHub, { props: { scope: "USER", readonly } });
    await flushPromises();
    // `ProviderHub` 不再在 mount 时自己取层配置（子组件不回写全局 loading 状态）。
    // 取数由**页面**负责 —— 测试里显式扮演这个角色，否则 `layerConfig` 恒空、profile 派生不出来。
    try {
        await useConfigStore().loadLayerDomains("user");
    } catch {
        // 少数用例不给 /config/* 的 mock 响应；取数失败不影响它们要断言的行为。
    }
    await flushPromises();
    return wrapper;
}

/**
 * Current product contract is master-detail. "Manage" and "verify" live in
 * the connection detail, not on each card. These helpers intentionally bypass
 * the reka dropdown overlay (its content teleports to body and needs a real
 * pointer) while still emitting through the same component contract.
 */
export type Hub = Awaited<ReturnType<typeof mountHub>>;

export async function openDetailActions(wrapper: Hub) {
    wrapper.get('[data-testid="provider-connection-detail"]');
    return wrapper.get('[data-testid="provider-connection-detail-actions"]');
}

export async function triggerDetailAction(wrapper: Hub, event: "delete" | "set-default") {
    await openDetailActions(wrapper);
    // The real action is a reka dropdown item that teleports to body. The
    // unit contract is the detail component's same named event; emit it on
    // the component instance instead of faking portal DOM.
    const detailComponent = wrapper.findComponent({ name: "ProviderConnectionDetail" });
    if (!detailComponent.exists()) throw new Error("provider detail component is missing");
    if (event === "delete") detailComponent.vm.$emit("delete");
    else detailComponent.vm.$emit("set-default");
    await flushPromises();
}

export async function openDetailApiType(wrapper: Hub) {
    const details = wrapper.get('[data-testid="provider-api-type-details"]');
    (details.element as HTMLDetailsElement).open = true;
    await details.trigger("toggle");
    await wrapper.vm.$nextTick();
    await flushPromises();
    await flushPromises();
}

export async function selectCurrentConnection(wrapper: Hub, connection: ProviderConnection) {
    const connectionRows = wrapper.findAll(
        '[data-testid="provider-connection-example"], [data-testid="provider-connection-other"]',
    );
    const defaultRow = wrapper.find('[data-testid="provider-default-connection"]');
    const defaultMatches =
        defaultRow.exists() &&
        defaultRow.attributes("data-connection-key") === connection.connectionKey;
    if (defaultMatches && defaultRow.text().includes(connection.label)) {
        await defaultRow.get("button[aria-pressed]").trigger("click");
        await flushPromises();
        return;
    }
    const row = connectionRows.find(
        (candidate) =>
            candidate.attributes("data-connection-key") === connection.connectionKey &&
            candidate.text().includes(connection.label),
    );
    if (!row) throw new Error(`connection row not found: ${connection.label}`);
    await row.get("button[aria-pressed]").trigger("click");
    await flushPromises();
}

beforeEach(() => {
    // ProviderHub reads connections from the config store — give
    // each test an isolated pinia so the store cache never leaks between cases.
    setActivePinia(createPinia());
    // ProviderHub consumes `?connection=` through useRoute; without a router
    // plugin the load chain stops before api-input-types and /models.
    const router = createRouter({ history: createMemoryHistory(), routes: [] });
    config.global.plugins = [createQueryClientPlugin(), i18n, router];
    vi.restoreAllMocks();
    vi.resetAllMocks();
    vi.mocked(listVisibleTemplates).mockResolvedValue([]);
    vi.mocked(readTemplateConfig).mockResolvedValue({});
    vi.mocked(listProviderCatalog).mockResolvedValue({
        catalogRevision: "1",
        providers: [provider],
    });
    vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, workspace] });
    vi.mocked(request).mockResolvedValue({
        providers: {
            [user.id]: { connectionId: user.id, models: [{ name: "user-model" }] },
            [workspace.id]: { connectionId: workspace.id, models: [{ name: "workspace-model" }] },
        },
    });
    vi.mocked(createProviderConnection).mockResolvedValue(user);
    vi.mocked(api.listCredentials).mockResolvedValue({ credentials: [], count: 0 });
    vi.mocked(updateProviderConnection).mockResolvedValue(user);
    vi.mocked(verifyProviderConnection).mockResolvedValue({ connection: user, models: [] });
});
