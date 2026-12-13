import {
    provider,
    user,
    mountHub,
    triggerDetailAction,
    selectCurrentConnection,
    type Hub,
} from "./ProviderHub.test-setup";
import { describe, expect, expectTypeOf, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import ProviderHub from "../ProviderHub.vue";
import type {
    ApiTypePair,
    ProviderConnection,
    ProviderDefinition,
    ProviderApiTypeCapability,
    SupportedApiTypeEntry,
} from "../../../types/providerConnection";
import {
    listProviderCatalog,
    listProviderConnections,
    updateProviderConnection,
} from "../../../services/providerConnectionService";
import { ApiError, request } from "../../../composables/api";
import { toast } from "vue-sonner";
import { useConfigStore } from "../../../stores/config";
import { i18n } from "../../../i18n";
import { formatApiType } from "../../../lib/apiTypeLabels";

describe("ProviderHub 就地默认与每模型配置", () => {
    const second: ProviderConnection = {
        ...user,
        id: "second-connection",
        providerId: "other",
        connectionKey: "secondary",
        baseUrl: "https://other.test/v1",
    };
    const catalog = {
        providers: {
            "user-connection": {
                connectionId: "user-connection",
                providerId: "example",
                status: "ready",
                models: [
                    {
                        name: "mimo-v2.5",
                        capabilities: { chat: true },
                        inputModalities: ["text"],
                        outputModalities: ["text"],
                        contextWindowTokens: 128000,
                        maxOutputTokens: 8192,
                        pricing: { currency: "¥", unit: "1M tokens", input: 1.2, output: 4.8 },
                    },
                    { name: "mimo-asr", capabilities: { chat: false } },
                    { name: "mimo-v2.6-pro", capabilities: { chat: true } },
                ],
                verifiedAt: "2026-10-16T10:00:00Z",
            },
            "second-connection": {
                connectionId: "second-connection",
                providerId: "other",
                status: "ready",
                models: [
                    { name: "other-1", capabilities: { chat: true } },
                    { name: "other-2", capabilities: { chat: false } },
                ],
                verifiedAt: "2026-10-16T10:00:00Z",
            },
        },
    };
    const PROFILE_MAIN = JSON.stringify({
        providerId: "example",
        connectionKey: "primary",
        model: "mimo-v2.5",
    });

    /** request mock：/models 返回目录，/config/ 返回层 entries，其余走 api-input-types。 */
    function mockHubFetch(
        options: { profile?: string; modelParams?: string; inputTypes?: unknown[] } = {},
    ) {
        vi.mocked(request).mockImplementation((input) => {
            const url = input,
                parsed = new URL(url, "http://localhost");
            if (parsed.pathname.endsWith("/models")) {
                return Promise.resolve(catalog as never);
            }
            if (parsed.pathname.includes("/config/")) {
                const entries: Record<string, string> = {};
                if (options.profile !== undefined) entries.profile = options.profile;
                if (options.modelParams) entries.modelParams = options.modelParams;
                return Promise.resolve({
                    domain: "model-config",
                    entries,
                    envOverridden: {},
                } as never);
            }
            return Promise.resolve({ types: options.inputTypes ?? [] } as never);
        });
    }

    function requestPuts() {
        return vi
            .mocked(request)
            .mock.calls.filter(([, init]) => (init as RequestInit | undefined)?.method === "PUT")
            .map(([input, init]) => ({
                url: input,
                body: JSON.parse(String((init as RequestInit).body ?? "{}")) as Record<
                    string,
                    string
                >,
            }));
    }

    function llmPuts() {
        return requestPuts().filter((call) => call.url.includes("/config/user/model-config"));
    }

    it("pins the stored default connection on top with a badge, not repeated in groups", async () => {
        mockHubFetch({ profile: PROFILE_MAIN });
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, second] });
        const wrapper = await mountHub();

        const pinned = wrapper.get('[data-testid="provider-default-connection"]');
        expect(pinned.attributes("data-connection-key")).toBe("primary");
        expect(pinned.text()).toContain(i18n.global.t("settings.providerHub.badgeDefault"));
        const occurrences = wrapper.findAll(
            '[data-testid="provider-master-detail"] nav [data-connection-key="primary"]',
        );
        expect(occurrences).toHaveLength(1);
        expect(occurrences[0]!.attributes("data-testid")).toBe("provider-default-connection");
        wrapper.unmount();
    });

    it("set-as-default writes the layer profile with the first chat model", async () => {
        mockHubFetch();
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, second] });
        const wrapper = await mountHub();

        // Current master-detail contract: "set as default" is a detail action
        // for the selected connection, not a button on each list card.
        await selectCurrentConnection(wrapper, second);
        await triggerDetailAction(wrapper, "set-default");
        await flushPromises();

        const puts = llmPuts();
        expect(puts).toHaveLength(1);
        expect(puts[0]!.body.profile).toBe(
            JSON.stringify({ providerId: "other", connectionKey: "secondary", model: "other-1" }),
        );
        wrapper.unmount();
    });

    it("实例层把「设为默认」写到 instance 层", async () => {
        mockHubFetch();
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, second] });
        // 实例层的挂载形态（ConfigLayerPanels）：scope=INSTANCE 决定新建连接归属，layer=instance 决定配置写哪层。
        const wrapper = mount(ProviderHub, { props: { scope: "INSTANCE", layer: "instance" } });
        await flushPromises();
        try {
            await useConfigStore().loadLayerDomains("instance");
        } catch {
            // 与 mountHub 同口径：取数失败不影响本用例要断言的行为。
        }
        await flushPromises();

        await selectCurrentConnection(wrapper as unknown as Hub, second);
        await triggerDetailAction(wrapper as unknown as Hub, "set-default");
        await flushPromises();

        const instancePuts = requestPuts().filter((call) =>
            call.url.includes("/config/instance/model-config"),
        );
        expect(instancePuts).toHaveLength(1);
        expect(instancePuts[0]!.body.profile).toBe(
            JSON.stringify({ providerId: "other", connectionKey: "secondary", model: "other-1" }),
        );
        // 关键负例：同一动作不得顺手写 user 层 —— 否则 profile 会变成两处真源（不是「派生值」）。
        expect(llmPuts()).toHaveLength(0);
        wrapper.unmount();
    });
    it("set-as-default keeps the stored model when it exists in the target catalog", async () => {
        // 默认连接为 user-connection；stored model other-1 在目标连接目录中 → 保留。
        mockHubFetch({
            profile: JSON.stringify({
                providerId: "example",
                connectionKey: "primary",
                model: "other-1",
            }),
        });
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, second] });
        const wrapper = await mountHub();

        await selectCurrentConnection(wrapper, second);
        await triggerDetailAction(wrapper, "set-default");
        await flushPromises();

        const puts = llmPuts();
        expect(puts).toHaveLength(1);
        expect(puts[0]!.body.profile).toBe(
            JSON.stringify({ providerId: "other", connectionKey: "secondary", model: "other-1" }),
        );
        wrapper.unmount();
    });

    it("keeps a drifted stored default as an amber kept entry at the list top", async () => {
        mockHubFetch({
            profile: JSON.stringify({
                providerId: "example",
                connectionKey: "gone-key",
                model: "mimo-v2.5",
            }),
        });
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user] });
        const wrapper = await mountHub();

        const drift = wrapper.get('[data-testid="provider-default-drift"]');
        expect(drift.text()).toContain("gone-key");
        expect(drift.text()).toContain(i18n.global.t("settings.providerHub.driftBadge"));
        expect(wrapper.find('[data-testid="provider-default-connection"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("pins the default model on top of the default connection's model list", async () => {
        mockHubFetch({
            profile: JSON.stringify({
                providerId: "example",
                connectionKey: "primary",
                model: "mimo-v2.6-pro",
            }),
        });
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, second] });
        const wrapper = await mountHub();

        const rows = wrapper.findAll(
            '[data-testid="provider-connection-models"] li[data-testid^="provider-model-"]',
        );
        expect(rows[0]!.attributes("data-testid")).toBe("provider-model-mimo-v2.6-pro");
        expect(rows[0]!.text()).toContain(i18n.global.t("settings.providerHub.badgeDefault"));
        wrapper.unmount();
    });

    it("set-model-as-default writes the profile with the picked model", async () => {
        mockHubFetch({
            profile: JSON.stringify({
                providerId: "example",
                connectionKey: "primary",
                model: "mimo-v2.6-pro",
            }),
        });
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, second] });
        const wrapper = await mountHub();
        await selectCurrentConnection(wrapper, user);

        await wrapper.get('[data-testid="provider-model-default-mimo-v2.5"]').trigger("click");
        await flushPromises();

        const puts = llmPuts();
        expect(puts).toHaveLength(1);
        expect(puts[0]!.body.profile).toBe(
            JSON.stringify({ providerId: "example", connectionKey: "primary", model: "mimo-v2.5" }),
        );
        wrapper.unmount();
    });

    it("saves per-model sampling params into the whole-unit modelParams map", async () => {
        mockHubFetch({ profile: PROFILE_MAIN });
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, second] });
        const wrapper = await mountHub();

        await wrapper.get('[data-testid="provider-model-mimo-v2.5"] button').trigger("click");
        await wrapper
            .get(
                `input[aria-label="${i18n.global.t("settings.providerHub.maxTokensAria", {
                    model: "mimo-v2.5",
                })}"]`,
            )
            .setValue("4096");
        await wrapper
            .get(
                `input[aria-label="${i18n.global.t("settings.providerHub.temperatureAria", {
                    model: "mimo-v2.5",
                })}"]`,
            )
            .setValue("0.7");
        await wrapper
            .get(
                `input[aria-label="${i18n.global.t("settings.providerHub.timeoutAria", {
                    model: "mimo-v2.5",
                })}"]`,
            )
            .setValue("60");
        await wrapper.get('[data-testid="provider-model-params-save-mimo-v2.5"]').trigger("click");
        await flushPromises();

        const puts = llmPuts();
        expect(puts).toHaveLength(1);
        expect(puts[0]!.body.profile).toBe(PROFILE_MAIN);
        expect(JSON.parse(puts[0]!.body.modelParams ?? "{}")).toEqual({
            "mimo-v2.5": { maxTokens: 4096, temperature: 0.7, timeout: 60 },
        });
        wrapper.unmount();
    });

    /**
     * ProviderHub 必须把「每模型采样参数草稿 vs 已存值」接进离开守卫的同一套 dirty 信号。
     * 口径要点三条（对应 Lead 收紧 ⑤）：
     * ① 基准层 = 当前层的 `model-config.modelParams`（`storedModelParams`，ProviderHub.vue:411-419），不是内存历史拷贝；
     * ② 比较「解析后的数值」而不是输入框字符串（ProviderHub.vue:428-433 `parseParamValue` 与保存同一份解析）；
     * ③ 保存后必须自然回落 false —— 靠 `saveModelParams` :488 重取层配置驱动，不靠手动清标志。
     */
    it("采样参数草稿脏状态按数值比较，未改不脏 / 改数值才脏 / 保存后回落", async () => {
        let storedParams = JSON.stringify({ "mimo-v2.5": { maxTokens: 4096 } });
        vi.mocked(request).mockImplementation((input, init) => {
            const url = input,
                parsed = new URL(url, "http://localhost");
            if (init?.method === "PUT") {
                const body = JSON.parse(String(init.body ?? "{}")) as Record<string, string>;
                if (typeof body.modelParams === "string") storedParams = body.modelParams;
                return Promise.resolve({} as never);
            }
            if (parsed.pathname.endsWith("/models")) return Promise.resolve(catalog as never);
            if (parsed.pathname.includes("/config/")) {
                return Promise.resolve({
                    domain: "model-config",
                    entries: { profile: PROFILE_MAIN, modelParams: storedParams },
                    envOverridden: {},
                } as never);
            }
            return Promise.resolve({ types: [] } as never);
        });
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, second] });
        const wrapper = await mountHub();

        await wrapper.get('[data-testid="provider-model-mimo-v2.5"] button').trigger("click");
        await flushPromises();
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);

        const maxTokensInput = () =>
            wrapper.get(
                `input[aria-label="${i18n.global.t("settings.providerHub.maxTokensAria", {
                    model: "mimo-v2.5",
                })}"]`,
            );
        // 同值重输（字符串 "4096" vs 已存 number 4096）不算脏 —— 比字符串会在这里假脏。
        await maxTokensInput().setValue("4096");
        await flushPromises();
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);

        await maxTokensInput().setValue("6000");
        await flushPromises();
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([true]);

        await wrapper.get('[data-testid="provider-model-params-save-mimo-v2.5"]').trigger("click");
        await flushPromises();
        expect(JSON.parse(storedParams)["mimo-v2.5"].maxTokens).toBe(6000);
        expect(wrapper.emitted("dirty")?.at(-1)).toEqual([false]);
        wrapper.unmount();
    });

    it("shows model details with catalog metadata and 未知 fallbacks", async () => {
        mockHubFetch({ profile: PROFILE_MAIN });
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user] });
        const wrapper = await mountHub();

        const btn = wrapper.get('[data-testid="provider-model-mimo-v2.5"] button');
        await btn.trigger("click");
        const detail = wrapper.get('[data-testid="provider-model-detail-mimo-v2.5"]');
        expect(detail.text()).toContain("text");
        expect(detail.text()).toContain("128,000");
        expect(detail.text()).toContain("8,192");
        expect(detail.text()).toContain("¥1.2/1M tokens");
        wrapper.unmount();
    });

    it("shows 未知 for catalog models without metadata", async () => {
        mockHubFetch({ profile: PROFILE_MAIN });
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user] });
        const wrapper = await mountHub();

        await wrapper.get('[data-testid="provider-model-mimo-asr"] button').trigger("click");
        const detail = wrapper.get('[data-testid="provider-model-detail-mimo-asr"]');
        expect(detail.text()).toContain(i18n.global.t("settings.providerHub.unknown"));
        wrapper.unmount();
    });
});

describe("ProviderHub label rules", () => {
    async function openManageForm(wrapper: Awaited<ReturnType<typeof mountHub>>) {
        await selectCurrentConnection(wrapper, user);
        await wrapper.get('[data-testid="provider-credential-replace"]').trigger("click");
        await wrapper.get('[data-testid="provider-credential-mode-inline"]').trigger("click");
        await wrapper.get('[data-testid="provider-credential-api-key"]').setValue("sk-existing");
        return wrapper.get('[data-testid="provider-connection-detail"]');
    }

    it("blocks an empty label before calling the API", async () => {
        const wrapper = await mountHub(),
            modal = await openManageForm(wrapper);
        await modal.get('[data-testid="provider-connection-detail-label"]').setValue("   ");
        await modal.get('[data-testid="provider-connection-detail-save"]').trigger("click");
        await flushPromises();

        expect(toast.error).toHaveBeenCalledWith(
            i18n.global.t("settings.providerHub.toastLabelRequired"),
        );
        expect(updateProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("blocks a label longer than 40 characters before calling the API", async () => {
        const wrapper = await mountHub(),
            modal = await openManageForm(wrapper);
        await modal
            .get('[data-testid="provider-connection-detail-label"]')
            .setValue("x".repeat(41));
        await modal.get('[data-testid="provider-connection-detail-save"]').trigger("click");
        await flushPromises();

        expect(toast.error).toHaveBeenCalledWith(
            i18n.global.t("settings.providerHub.toastLabelTooLong"),
        );
        expect(updateProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("blocks control characters before calling the API", async () => {
        const wrapper = await mountHub(),
            modal = await openManageForm(wrapper);
        await modal.get('[data-testid="provider-connection-detail-label"]').setValue("bad\tname");
        await modal.get('[data-testid="provider-connection-detail-save"]').trigger("click");
        await flushPromises();

        expect(toast.error).toHaveBeenCalledWith(
            i18n.global.t("settings.providerHub.toastLabelControl"),
        );
        expect(updateProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("blocks a case-insensitive sibling label before calling the API", async () => {
        const sibling: ProviderConnection = {
            ...user,
            id: "user-connection-2",
            connectionKey: "secondary",
            label: "Second connection",
        };
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, sibling] });
        const wrapper = await mountHub(),
            modal = await openManageForm(wrapper);
        await modal
            .get('[data-testid="provider-connection-detail-label"]')
            .setValue("second CONNECTION");
        await modal.get('[data-testid="provider-connection-detail-save"]').trigger("click");
        await flushPromises();

        expect(toast.warning).toHaveBeenCalledWith(
            i18n.global.t("settings.providerHub.toastLabelDuplicate"),
        );
        expect(updateProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("maps the 409 label conflict to a localized message and keeps the dialog", async () => {
        vi.mocked(updateProviderConnection).mockRejectedValue(
            new ApiError({
                status: 409,
                code: "PROVIDER_CONNECTION_LABEL_CONFLICT",
                requestId: "test-request",
                field: "label",
            }),
        );
        const wrapper = await mountHub(),
            modal = await openManageForm(wrapper);
        await modal
            .get('[data-testid="provider-connection-detail-label"]')
            .setValue("Duplicate name");
        await modal.get('[data-testid="provider-connection-detail-save"]').trigger("click");
        await flushPromises();

        expect(toast.error).toHaveBeenCalledWith(
            i18n.global.t("settings.providerHub.toastLabelConflict"),
        );
        expect(wrapper.find('[data-testid="provider-connection-detail"]').exists()).toBe(true);
        wrapper.unmount();
    });
});

describe("tool capability visibility", () => {
    it("shows the provider partial badge and per-API-Type capability detail", async () => {
        vi.mocked(listProviderCatalog).mockResolvedValue({
            catalogRevision: "v2",
            providers: [
                {
                    ...provider,
                    supports: { ...provider.supports, tools: true, toolsPartial: true },
                    // 类型 id 用 CP 真名（`api-input-types.json` / `providers.json:11`）。
                    // **第二个是合成类型，不是 CP id**：CP 里 openai 只支持一个类型，这里造第二个只为测
                    // 「同 provider 两类型 capability 差异 ⇒ toolsPartial」这条 UI 判定。**不要改成某个真 id**
                    // Lead 裁定保留这条判定。
                    supportedApiTypes: [
                        {
                            apiTypeId: "openai-chat-completions",
                            version: 1,
                            capability: { tools: true },
                        },
                        { apiTypeId: "legacy-responses", version: 1, capability: { tools: false } },
                    ],
                },
            ],
        });
        const wrapper = await mountHub();
        await wrapper.get('[data-testid="provider-hub-connect"]').trigger("click");
        expect(
            wrapper.find('[data-testid="provider-supports-tools-partial-example"]').exists(),
        ).toBe(true);
        await wrapper.get('[data-testid="provider-picker-example"]').trigger("click");
        const modal = wrapper.get('[data-testid="provider-connection-modal"]');
        const detail = modal.get('[data-testid="connection-api-type-capabilities"]').text();
        // 夹具改用 CP 真名后，产品**显示本地化短名**而不是裸 id
        // （`lib/apiTypeLabels.ts:9-15` 只登记 CP 真名）⇒ 期望值跟着变，**匹配方式不变**（仍 toContain）。
        // 期望串**从产品自己的 formatter 派生**，不在 spec 里抄一份中文字面量（抄的那份会随译文漂）。
        expect(detail).toContain(
            formatApiType("openai-chat-completions", 1, (key) => i18n.global.t(key)),
        );
        expect(detail).toContain(i18n.global.t("settings.providerHub.apiTypeToolsSupported"));
        // 合成类型没有标签映射 ⇒ **原样显示裸 id**（`apiTypeLabels.ts:6-7` 的诚实回退）。
        // 这一对断言同时钉住「标签映射只覆盖 CP 真名，未登记的不猜名字」。
        expect(detail).toContain(formatApiType("legacy-responses", 1, (key) => i18n.global.t(key)));
        expect(detail).toContain(i18n.global.t("settings.providerHub.apiTypeToolsUnsupported"));
        wrapper.unmount();
    });

    it("P2-1: capability exists only on SupportedApiTypeEntry, never on ApiTypePair", () => {
        // OpenAPI contract: SupportedApiTypeEntry = ApiTypePair + optional capability;
        // defaultApiType and the change impact stay plain ApiTypePair.
        expectTypeOf<SupportedApiTypeEntry>().toExtend<ApiTypePair>();
        expectTypeOf<ProviderApiTypeCapability>().toEqualTypeOf<{ tools?: boolean }>();
        expectTypeOf<ProviderDefinition["defaultApiType"]>().toEqualTypeOf<ApiTypePair>();
        expectTypeOf<ApiTypePair>().not.toHaveProperty("capability");
        expect("capability" in provider.defaultApiType).toBe(false);
    });
});
