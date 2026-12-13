import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { config, flushPromises, mount } from "@vue/test-utils";
import EmbeddingSettingsPanel from "../EmbeddingSettingsPanel.vue";
import { i18n } from "../../../i18n";
import type { ProviderConnection } from "../../../types/providerConnection";
import { listProviderConnections } from "../../../services/providerConnectionService";
import {
    fetchEmbeddingEffective,
    saveEmbeddingProfile,
    testEmbedding,
} from "../../../services/embeddingProfile";
import {
    openSelectAt,
    selectItemTexts,
    selectItemValues,
    selectValueAt,
    setOnlySelectValue,
} from "../../../test-utils/select";
import { toast } from "vue-sonner";
import type * as providerConnectionServiceModule from "../../../services/providerConnectionService";
import type * as embeddingProfileModule from "../../../services/embeddingProfile";
import type * as apiModule from "../../../composables/api";

vi.mock("../../../services/providerConnectionService", () => ({
    listProviderConnections:
        vi.fn<typeof providerConnectionServiceModule.listProviderConnections>(),
}));
vi.mock("../../../services/embeddingProfile", async (importOriginal) => ({
    ...(await importOriginal<typeof embeddingProfileModule>()),
    fetchEmbeddingEffective: vi.fn<typeof fetchEmbeddingEffective>(),
    saveEmbeddingProfile: vi.fn<typeof saveEmbeddingProfile>(),
    testEmbedding: vi.fn<typeof testEmbedding>(),
}));
vi.mock("../../../composables/api", () => ({
    request: vi.fn<typeof apiModule.request>(),
}));
vi.mock("../../../lib/logger", () => ({
    logger: { warn: vi.fn<(...args: unknown[]) => void>() },
}));
vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
    },
}));
/**
 * 夹具用**真实 locale**（`config.global.plugins` 注入 `../../../i18n` 的 `i18n` 实例）。
 *
 * <p>旧写法把 `useI18n` 的 `t` 替成原样回显键名：渲染结果里到处是裸键，断言又拿键名
 * 当标签比对，两边一起把「夹具缺键」锁死。用真实文案后，用例比对用户真正看到的
 * zh-Hans 文案，裸键护栏也恢复零容忍。</p>
 */
(config.global.plugins ??= []).push(i18n);

function connection(overrides: Partial<ProviderConnection>): ProviderConnection {
    return {
        id: "conn-1",
        providerId: "dashscope-qwen",
        connectionKey: "embedding",
        apiTypeId: "dashscope-multimodal-embedding",
        apiTypeVersion: 1,
        operation: "embedding",
        label: "Embedding",
        scope: "USER",
        modelDiscovery: "manual",
        manualModels: ["tongyi-embedding-vision-flash-2026-03-06"],
        hasKey: true,
        enabled: true,
        status: "READY",
        revision: 2,
        ...overrides,
    };
}

const mockedConnections = vi.mocked(listProviderConnections);
const mockedEffective = vi.mocked(fetchEmbeddingEffective);
const mockedSave = vi.mocked(saveEmbeddingProfile);
const mockedTest = vi.mocked(testEmbedding);

beforeEach(() => {
    // the panel reads connections through the config store.
    setActivePinia(createPinia());
    vi.clearAllMocks();
    mockedConnections.mockResolvedValue({ connections: [] } as never);
    mockedEffective.mockResolvedValue({ profile: null, profileScope: null, resolved: null });
    mockedSave.mockResolvedValue(undefined);
    mockedTest.mockResolvedValue({ status: "ok", model: "m", dimension: 768, requestId: "r1" });
});

describe("EmbeddingSettingsPanel", () => {
    it("shows only READY embedding connections", async () => {
        mockedConnections.mockResolvedValue({
            connections: [
                connection({ id: "embed-1", operation: "embedding" }),
                connection({
                    id: "chat-1",
                    operation: "chat",
                    apiTypeId: "openai-chat-completions",
                }),
                connection({ id: "off-1", operation: "embedding", status: "UNVERIFIED" }),
            ],
        } as never);
        const wrapper = mount(EmbeddingSettingsPanel, { props: { layer: "user" } });
        await flushPromises();
        await openSelectAt(wrapper, 0);
        expect(selectItemValues(wrapper)).toHaveLength(2);
        expect(selectItemTexts(wrapper)[1]).toContain("Embedding");
    });

    it("saves the whole-unit profile for the selected connection", async () => {
        mockedConnections.mockResolvedValue({
            connections: [connection({ id: "embed-1" })],
        } as never);
        mockedEffective.mockResolvedValue({ profile: null, profileScope: null, resolved: null });
        const wrapper = mount(EmbeddingSettingsPanel, {
            props: { layer: "user" },
        });
        await flushPromises();
        await setOnlySelectValue(wrapper, "embed-1");
        await wrapper.find("button[data-testid='embedding-save']").trigger("click");
        await flushPromises();
        // 工作区层移除后只剩两个参数（层 + profile），不再带 workspaceId。
        expect(mockedSave).toHaveBeenCalledWith("user", {
            providerId: "dashscope-qwen",
            connectionKey: "embedding",
            model: "tongyi-embedding-vision-flash-2026-03-06",
        });
        expect(wrapper.emitted("saved")).toBeTruthy();
    });

    it("prefills the effective profile connection and shows fixed dimension", async () => {
        mockedConnections.mockResolvedValue({
            connections: [connection({ id: "embed-1" })],
        } as never);
        mockedEffective.mockResolvedValue({
            profile: {
                providerId: "dashscope-qwen",
                connectionKey: "embedding",
                model: "tongyi-embedding-vision-flash-2026-03-06",
            },
            profileScope: "user",
            resolved: null,
        });
        const wrapper = mount(EmbeddingSettingsPanel, { props: { layer: "user" } });
        await flushPromises();
        expect(selectValueAt(wrapper, 0)).toBe("embed-1");
        expect(wrapper.find("[data-testid='embedding-contract']").text()).toContain("768");
        expect(wrapper.get("[data-testid='embedding-effective-value']").text()).toContain(
            "Embedding",
        );
        expect(wrapper.get("[data-testid='embedding-effective-source']").text()).toBe("个人层");
    });

    it("shows the inherited instance profile's effective value and source layer", async () => {
        mockedConnections.mockResolvedValue({
            connections: [connection({ id: "embed-1" })],
        } as never);
        mockedEffective.mockResolvedValue({
            profile: {
                providerId: "dashscope-qwen",
                connectionKey: "embedding",
                model: "tongyi-embedding-vision-flash-2026-03-06",
            },
            profileScope: "instance",
            resolved: {
                providerId: "dashscope-qwen",
                connectionKey: "embedding",
                providerConnectionId: "embed-1",
                connectionOwnerScope: "INSTANCE",
                connectionRevision: 2,
                modelId: "tongyi-embedding-vision-flash-2026-03-06",
                dimension: 768,
                profileScope: "instance",
                modelSource: "pinned-contract",
            },
        });
        const wrapper = mount(EmbeddingSettingsPanel, { props: { layer: "user" } });
        await flushPromises();

        expect(wrapper.get("[data-testid='embedding-effective-value']").text()).toContain(
            "Embedding",
        );
        expect(wrapper.get("[data-testid='embedding-effective-source']").text()).toBe("实例层");
    });

    it("says no layer configured instead of inventing a source", async () => {
        const wrapper = mount(EmbeddingSettingsPanel, { props: { layer: "user" } });
        await flushPromises();

        expect(wrapper.get("[data-testid='embedding-effective-value']").text()).toBe("未配置");
        expect(wrapper.get("[data-testid='embedding-effective-source']").text()).toBe(
            "未配置（没有任何层设置嵌入连接）",
        );
    });

    it("本地化测试状态与错误文案，不直出 status/errorCode", async () => {
        mockedConnections.mockResolvedValue({
            connections: [connection({ id: "embed-1" })],
        } as never);
        mockedEffective.mockResolvedValue({
            profile: {
                providerId: "dashscope-qwen",
                connectionKey: "embedding",
                model: "tongyi-embedding-vision-flash-2026-03-06",
            },
            profileScope: "user",
            resolved: null,
        });
        mockedTest.mockResolvedValue({
            status: "error",
            errorCode: "EMBEDDING_PROVIDER_UNREACHABLE",
        });
        const wrapper = mount(EmbeddingSettingsPanel, { props: { layer: "user" } });
        await flushPromises();
        await wrapper.find("button[data-testid='embedding-test']").trigger("click");
        await flushPromises();
        const result = wrapper.find("[data-testid='embedding-test-result']").text();
        // 状态值与错误码都走 i18n 真实文案。
        expect(result).toContain("嵌入测试失败");
        expect(result).toContain("操作失败，请稍后重试");
        expect(result).not.toContain("status: error");
        const toastCalls = vi
            .mocked(toast.error)
            .mock.calls.map(([message]) => String(message))
            .join("\n");
        expect(toastCalls).toContain("操作失败，请稍后重试");
        expect(toastCalls).not.toBe("EMBEDDING_PROVIDER_UNREACHABLE");
    });

    it("writes the instance-layer profile through layer=instance", async () => {
        mockedConnections.mockResolvedValue({
            connections: [connection({ id: "embed-1" })],
        } as never);
        const wrapper = mount(EmbeddingSettingsPanel, { props: { layer: "instance" } });
        await flushPromises();
        await setOnlySelectValue(wrapper, "embed-1");
        await wrapper.find("button[data-testid='embedding-save']").trigger("click");
        await flushPromises();
        // 实例层同样发 profile 单元（CP validateEmbeddingLayer 只认 {profile}）。
        expect(mockedSave).toHaveBeenCalledWith("instance", {
            providerId: "dashscope-qwen",
            connectionKey: "embedding",
            model: "tongyi-embedding-vision-flash-2026-03-06",
        });
        expect(wrapper.emitted("saved")).toBeTruthy();
    });

    it("shows the instance note only on the instance layer", async () => {
        mockedConnections.mockResolvedValue({
            connections: [connection({ id: "embed-1" })],
        } as never);
        const instance = mount(EmbeddingSettingsPanel, { props: { layer: "instance" } });
        await flushPromises();
        expect(instance.find("[data-testid='embedding-instance-note']").exists()).toBe(true);
        expect(instance.find("[data-testid='embedding-instance-note']").text()).toContain(
            "实例层只设默认 profile；连接归属随供给层，末位回退共享实例连接",
        );

        const user = mount(EmbeddingSettingsPanel, { props: { layer: "user" } });
        await flushPromises();
        expect(user.find("[data-testid='embedding-instance-note']").exists()).toBe(false);
    });

    it("disables save without a connection and clear without profile", async () => {
        const wrapper = mount(EmbeddingSettingsPanel, { props: { layer: "user" } });
        await flushPromises();
        expect(
            (wrapper.find("button[data-testid='embedding-save']").element as HTMLButtonElement)
                .disabled,
        ).toBe(true);
        expect(
            (wrapper.find("button[data-testid='embedding-clear']").element as HTMLButtonElement)
                .disabled,
        ).toBe(true);
        expect(
            (wrapper.find("button[data-testid='embedding-test']").element as HTMLButtonElement)
                .disabled,
        ).toBe(true);
    });
});
