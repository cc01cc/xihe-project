import { describe, it, expect, beforeEach, vi } from "vitest";
import { setActivePinia, createPinia } from "pinia";
import { useConfigStore, CONFIG_DOMAINS, INSTANCE_DOMAINS, LAYER_DOMAINS } from "../config";
import { clearTabWorkspace, writeTabWorkspace } from "../../lib/workspaceContext";

beforeEach(() => {
    vi.restoreAllMocks();
    setActivePinia(createPinia());
    localStorage.clear();
    clearTabWorkspace();
});

/**
 * **域注册矩阵**断言。
 *
 * 本组断的是 `stores/config.ts` 的域注册矩阵，与渲染无关。
 * `job-policy` 由 `loadLayerDomains` 用例覆盖；`agent-config` 在这里补"个人层也可写"；
 * `model-config` / `agent-config` 的**注册**也在本节，另补 `approval-policy` 的矩阵事实。
 *
 * 判据：只断"矩阵事实"（哪个域在哪层可写、在不在合并视图），**不断渲染**；
 * 渲染面由 `SettingsDomainView` / `ProviderHub` 的 spec 负责。矩阵 SSOT 是 `stores/config.ts`，
 * 与 CP `ConfigService` 的 `*_WRITABLE_DOMAINS` 对账由文档矩阵承担。
 *
 * 判据：本组只断"矩阵事实"（哪个域在哪层可写、在不在合并视图），**不断渲染**；
 * 渲染面由 `SettingsDomainView` / `ProviderHub` 的 spec 负责。矩阵 SSOT 是 `stores/config.ts`，
 * 与 CP `ConfigService` 的 `*_WRITABLE_DOMAINS` 对账由文档矩阵承担。
 */
describe("域注册矩阵", () => {
    it("agent-config：实例/个人可写，工作区默认层同样登记", () => {
        expect(LAYER_DOMAINS.instance).toContain("agent-config");
        expect(LAYER_DOMAINS.user).toContain("agent-config");
        // workspace-default 是 4 域（5 − 1，不含 service-only 的 context-templates）。
        expect(LAYER_DOMAINS["workspace-default"]).toContain("agent-config");
    });

    it("model-config：实例/个人可写且保留在合并视图，工作区层不含它", () => {
        expect(INSTANCE_DOMAINS).toContain("model-config");
        expect(LAYER_DOMAINS.instance).toContain("model-config");
        expect(LAYER_DOMAINS.user).toContain("model-config");
        // 模型 4 域不在工作区层，
        // CP WORKSPACE_WRITABLE_DOMAINS 已不含它 ⇒ 这一向从"含"变"不含"。
        expect(LAYER_DOMAINS["workspace-default"]).not.toContain("model-config");
        // 与 model-config 相反：它是可在合并视图读的域（agent/context 模板才 explicit-only）。
        expect(CONFIG_DOMAINS).toContain("model-config");
    });

    it("agent-config：实例/个人可写，并在合并视图", () => {
        // 上文 `mergedConfig persistence` 只断了 INSTANCE_DOMAINS/CONFIG_DOMAINS 两向，
        // 「个人层也可写」这一向此前**全仓没有任何断言** ⇒ 删死页会静默丢掉它。
        expect(LAYER_DOMAINS.instance).toContain("agent-config");
        expect(LAYER_DOMAINS.user).toContain("agent-config");
        expect(CONFIG_DOMAINS).toContain("agent-config");
    });

    it("approval-policy：实例/工作区默认可写，个人层不可写（死页第 5 条，全仓此前无矩阵断言）", () => {
        // 死页 `ConfigSettings.spec.ts:195` 以"个人层不渲染 approval-policy 面板"的渲面形式表达了
        // 同一事实；矩阵级断言此前全仓没有 ⇒ 删掉死页后「个人层不许写审批策略」就只剩文档，没有机器判据。
        expect(LAYER_DOMAINS.instance).toContain("approval-policy");
        expect(LAYER_DOMAINS["workspace-default"]).toContain("approval-policy");
        expect(LAYER_DOMAINS.user).not.toContain("approval-policy");
    });
});

describe("useConfigStore", () => {
    describe("user switch isolation", () => {
        it("clears config, model, session and favorite caches", () => {
            const store = useConfigStore();
            store.mergedConfig = { "model-config": { temperature: "0.5" } };
            store.modelCache = {
                models: { openai: ["gpt-4o"] },
                providers: {
                    openai: {
                        providerId: "openai",
                        status: "ready",
                        models: [{ name: "gpt-4o", capabilities: { chat: true } }],
                    },
                },
            };
            store.setSessionModel("session-a", { provider: "openai", model: "gpt-4o" });
            store.toggleFavorite("openai", "gpt-4o");

            store.clearForUserSwitch();

            expect(store.mergedConfig).toEqual({});
            expect(store.modelCache).toEqual({ models: {}, providers: {} });
            expect(store.getActiveModel("session-a")).toBeUndefined();
            expect(store.modelFavorites).toEqual([]);
        });
    });

    describe("layer config", () => {
        function mockLayerFetch() {
            const calls: { url: string; init?: RequestInit }[] = [];
            vi.spyOn(globalThis, "fetch").mockImplementation((input, init) => {
                const url =
                    typeof input === "string"
                        ? input
                        : input instanceof URL
                          ? input.href
                          : input.url;
                calls.push({ url, init: init ?? undefined });
                const parsed = new URL(url, "http://localhost"),
                    domain = parsed.pathname.split("/").pop() ?? "",
                    layer = parsed.searchParams.get("layer") ?? "";
                return Promise.resolve(
                    new Response(
                        JSON.stringify({
                            domain,
                            entries: { [`${layer}-${domain}-key`]: "value" },
                            envOverridden: domain === "embedding" ? { model: "env-model" } : {},
                        }),
                        { status: 200 },
                    ),
                );
            });
            return calls;
        }

        it("loadLayerDomains fetches only the layer domain set with includeMeta (no workspace query)", async () => {
            const calls = mockLayerFetch();
            const store = useConfigStore();

            await store.loadLayerDomains("user");

            // Each domain issues a config read plus a meta read.
            const domainCalls = calls.filter((call) => !call.url.includes("/meta"));
            const metaCalls = calls.filter((call) => call.url.includes("/meta"));
            // 并域后用户层是 **5** 域（每域一次读 + 一次 meta）。
            expect(domainCalls).toHaveLength(5);
            expect(metaCalls).toHaveLength(5);
            for (const call of domainCalls) {
                expect(call.url).toContain("layer=user");
                expect(call.url).toContain("includeMeta=true");
                // 工作区层不在 UI，读面不拼 workspaceId 查询参数。
                expect(call.url).not.toContain("workspaceId=");
            }
            for (const call of metaCalls) {
                expect(call.url).toContain("layer=user");
                expect(call.url).not.toContain("includeMeta=true");
                expect(call.url).not.toContain("workspaceId=");
            }
            expect(Object.keys(store.layerConfig.user)).toHaveLength(5);
            // 撤出设置区的域**不发起读**（否则等于白打一次 CP，还带 403 风险）。
            expect(calls.some((call) => call.url.includes("/config/agent-profile"))).toBe(false);
            expect(store.layerConfig.user["embedding"]).toEqual({ "user-embedding-key": "value" });
            expect(store.envOverridden["embedding"]).toEqual({ model: "env-model" });
            expect(store.envOverridden["rag"]).toEqual({});
        });

        it("job-policy is instance-only (no workspace layer)", async () => {
            const calls = mockLayerFetch(),
                store = useConfigStore();

            expect(INSTANCE_DOMAINS).toContain("job-policy");
            expect(LAYER_DOMAINS.user).not.toContain("job-policy");

            await store.loadLayerDomains("instance");
            expect(calls.some((c) => c.url.includes("/config/job-policy?layer=instance"))).toBe(
                true,
            );
            // 实例层矩阵 = 域宇宙 9 − `agent-profile` = 8 ⇒ 断言对 `LAYER_DOMAINS.instance`
            // 取值（不等于 `INSTANCE_DOMAINS.length`：那是**域宇宙**，域类不减、矩阵格减）。
            expect(Object.keys(store.layerConfig.instance)).toHaveLength(
                LAYER_DOMAINS.instance.length,
            );
            expect(LAYER_DOMAINS.instance).not.toContain("agent-profile");
            expect(INSTANCE_DOMAINS).toContain("agent-profile");

            await store.loadLayerDomains("user");
            expect(store.layerConfig.user["job-policy"]).toBeUndefined();
        });

        it("loadLayerDomains loads all five user domains without workspace query", async () => {
            const calls = mockLayerFetch(),
                store = useConfigStore();

            await store.loadLayerDomains("user");

            const domainCalls = calls.filter((call) => !call.url.includes("/meta"));
            const metaCalls = calls.filter((call) => call.url.includes("/meta"));
            // 并域后 5 域（模型/智能体各自合成 1 个域）。
            expect(domainCalls).toHaveLength(5);
            expect(metaCalls).toHaveLength(5);
            for (const call of calls) {
                expect(call.url).toContain("layer=user");
                expect(call.url).not.toContain("workspaceId=");
            }
            expect(calls.some((call) => call.url.includes("/config/agent-config?layer=user"))).toBe(
                true,
            );
            expect(store.layerConfig.user["logging"]).toBeUndefined();
        });

        it("putLayerConfig targets the layer endpoint without any workspace query", async () => {
            const calls = mockLayerFetch(),
                store = useConfigStore();

            await store.putLayerConfig("user", "rag", { body: { topK: "5" } });
            await store.putLayerConfig("user", "agent-profile", { body: { userName: "zero" } });
            await store.putLayerConfig("instance", "logging", { body: { logLevel: "DEBUG" } });

            expect(calls[0].url).toContain("/config/user/rag");
            expect(calls[0].url).not.toContain("workspaceId=");
            expect(calls[0].init?.method).toBe("PUT");
            expect(calls[0].init?.body).toBe(JSON.stringify({ topK: "5" }));
            expect(calls[1].url).toContain("/config/user/agent-profile");
            expect(calls[2].url).toContain("/config/instance/logging");
        });

        it("workspace layer reads/writes the path-scoped route, never the retired global route", async () => {
            writeTabWorkspace({
                id: "77777777-7777-4777-8777-777777777777",
                name: "Workspace",
            });
            const calls = mockLayerFetch(),
                store = useConfigStore();

            await store.loadLayerDomains("workspace", {
                workspaceId: "77777777-7777-4777-8777-777777777777",
            });

            const workspaceCalls = calls.filter((call) =>
                call.url.includes("/workspaces/77777777-7777-4777-8777-777777777777/config/"),
            );
            expect(workspaceCalls).toHaveLength(LAYER_DOMAINS.workspace.length * 2);
            for (const call of calls) {
                expect(call.url).not.toContain("/config/workspace/");
                expect(call.url).toContain("layer=workspace");
            }

            await store.putLayerConfig("workspace", "job-policy", {
                body: { defaultTimeoutSecs: "60" },
                workspaceId: "77777777-7777-4777-8777-777777777777",
            });
            const write = calls[calls.length - 1];
            expect(write.url).toContain(
                "/workspaces/77777777-7777-4777-8777-777777777777/config/job-policy",
            );
            expect(write.url).not.toContain("/config/workspace/job-policy");
            expect(write.init?.method).toBe("PUT");
        });

        it("workspace layer refuses to write without a workspace context", async () => {
            mockLayerFetch();
            const store = useConfigStore();

            await expect(
                store.putLayerConfig("workspace", "job-policy", {
                    body: {
                        defaultTimeoutSecs: "60",
                    },
                }),
            ).rejects.toThrow("Workspace context is required");
        });

        it("exportConfig/importConfig use the instance management endpoints", async () => {
            const calls = mockLayerFetch(),
                store = useConfigStore(),
                exported = await store.exportConfig(false);
            await store.importConfig('{"logging":{"logLevel":"INFO"}}');

            expect(calls[0].url).toContain("/config/export?layer=instance&includeSecrets=false");
            expect(exported).toContain('"domain"');
            expect(calls[1].url).toContain("/config/import?layer=instance");
            expect(calls[1].init?.method).toBe("POST");
        });

        it("clearForUserSwitch clears layer state and env locks", async () => {
            mockLayerFetch();
            const store = useConfigStore();
            await store.loadLayerDomains("instance");
            expect(Object.keys(store.layerConfig.instance).length).toBeGreaterThan(0);

            store.clearForUserSwitch();

            // workspace-default 也是全局层的成员，切换/登出时必须一起清。
            // per-workspace 层 `workspace` 也进 `layerConfig`，登出/切换
            // 必须一起清 —— 它是**按工作区**的行集，比 workspace-default 更敏感（换人不许看到上一个
            // 工作区的值）。断言写全键而不是只断言"某键为空"，否则新增层被漏清时它不会红。
            expect(store.layerConfig).toEqual({
                instance: {},
                "workspace-default": {},
                workspace: {},
                user: {},
            });
            expect(store.envOverridden).toEqual({});
        });
    });
});
