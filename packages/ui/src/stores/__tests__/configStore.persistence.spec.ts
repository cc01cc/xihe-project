import { describe, it, expect, beforeEach, vi } from "vitest";
import { setActivePinia, createPinia } from "pinia";
import {
    useConfigStore,
    CONFIG_DOMAINS,
    INSTANCE_DOMAINS,
    LAYER_DOMAINS,
    isDomainReadableWithoutAdmin,
} from "../config";
import { clearTabWorkspace } from "../../lib/workspaceContext";
import { parseLlmProfileValue } from "../../services/llmProviderProfile";
import { resolveChatModelSource } from "../../features/workspace/chat/modelDisplay";

beforeEach(() => {
    vi.restoreAllMocks();
    setActivePinia(createPinia());
    localStorage.clear();
    clearTabWorkspace();
});

function seedReadyModel(store: ReturnType<typeof useConfigStore>, provider: string, model: string) {
    store.modelCache = {
        models: { [provider]: [model] },
        providers: {
            [provider]: {
                providerId: provider,
                status: "ready",
                models: [{ name: model, capabilities: { chat: true } }],
            },
        },
    };
}

describe("useConfigStore", () => {
    describe("mergedConfig persistence", () => {
        it("loads persisted mergedConfig from localStorage", () => {
            localStorage.setItem(
                "xihe-config-merged",
                JSON.stringify({
                    "model-config": { temperature: "0.5" },
                    "user-preference": { theme: "dark" },
                }),
            );

            const store = useConfigStore();
            expect(store.mergedConfig["model-config"]?.temperature).toBe("0.5");
            expect(store.mergedConfig["user-preference"]?.theme).toBe("dark");
        });

        it("writes mergedConfig to localStorage via loadAllDomains", async () => {
            vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
                const url =
                        typeof input === "string"
                            ? input
                            : input instanceof URL
                              ? input.href
                              : input.url,
                    domain = url.split("/").pop()?.split("?")[0] ?? "";
                const payload: Record<string, Record<string, string>> = {
                    logging: { logLevel: "DEBUG" },
                    "model-config": { temperature: "0.5" },
                    embedding: {},
                    "agent-config": {},
                    "agent-profile": {},
                    "user-preference": {},
                    rag: {},
                };
                return Promise.resolve(
                    new Response(JSON.stringify(payload[domain] ?? {}), { status: 200 }),
                );
            });
            const store = useConfigStore();

            await store.loadAllDomains();

            const raw = localStorage.getItem("xihe-config-merged");
            expect(raw).not.toBeNull();
            const parsed = JSON.parse(raw!);
            expect(parsed["model-config"].temperature).toBe("0.5");
        });

        /**
         * 入参语义是「能否读实例内容」（CP 原子 `READ_INSTANCE_CONTENT`，
         * `ConfigController.java:89-90`），不是「是不是管理员」。用例名跟着改，
         * 否则下一个人会以为这里该传能力位。
         */
        it("loadAllDomains fetches and updates mergedConfig when instance content is readable", async () => {
            const requestedDomains: string[] = [];
            vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
                const url =
                        typeof input === "string"
                            ? input
                            : input instanceof URL
                              ? input.href
                              : input.url,
                    domain = url.split("/").pop()?.split("?")[0] ?? "";
                requestedDomains.push(domain);
                const payload: Record<string, Record<string, string>> = {
                    logging: { logLevel: "DEBUG" },
                    "model-config": { temperature: "0.5" },
                    embedding: {},
                    "agent-config": {},
                    "agent-profile": {},
                    "user-preference": {},
                    rag: {},
                };
                return Promise.resolve(
                    new Response(JSON.stringify(payload[domain] ?? {}), { status: 200 }),
                );
            });
            const store = useConfigStore();

            await store.loadAllDomains({ canReadInstanceContent: true });

            expect(store.mergedConfig["logging"]?.logLevel).toBe("DEBUG");
            expect(store.mergedConfig["model-config"]?.temperature).toBe("0.5");
            expect(store.loading).toBe(false);
            expect(store.error).toBeNull();
            expect(CONFIG_DOMAINS).toContain("agent-config");
            expect(INSTANCE_DOMAINS).toContain("agent-config");
            expect(requestedDomains).toContain("agent-config");
            expect(store.mergedConfig["agent-config"]).toEqual({});
        });

        it("loadAllDomains without READ_INSTANCE_CONTENT never requests domains CP rejects with 403", async () => {
            const requestedDomains: string[] = [];
            vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
                const url =
                        typeof input === "string"
                            ? input
                            : input instanceof URL
                              ? input.href
                              : input.url,
                    domain = url.split("/").pop()?.split("?")[0] ?? "";
                requestedDomains.push(domain);
                const payload: Record<string, Record<string, string>> = {
                    "model-config": { temperature: "0.5" },
                    embedding: {},
                    rag: {},
                    "agent-config": {},
                    "agent-profile": {},
                    "user-preference": {},
                    "approval-policy": {},
                    "job-policy": {},
                };
                return Promise.resolve(
                    new Response(JSON.stringify(payload[domain] ?? {}), { status: 200 }),
                );
            });
            const store = useConfigStore();

            await store.loadAllDomains();

            // logging is outside the CP non-admin readable set
            // (ConfigService.isReadableByNonAdmin) — the UI must not issue the
            // doomed request at all (strict console gate sees every 403).
            expect(requestedDomains).not.toContain("logging");
            expect(requestedDomains).toContain("model-config");
            expect(store.mergedConfig["logging"]).toBeUndefined();
            expect(store.mergedConfig["model-config"]?.temperature).toBe("0.5");
            expect(store.error).toBeNull();
        });

        it("non-admin readable domain set mirrors CP isReadableByNonAdmin semantics", () => {
            // CP ConfigService/ConfigKeyRegistry: instance-only domains are not in the
            // non-admin read set.
            const expectedUnreadable: string[] = ["logging", "provider-egress"];
            const unreadable = INSTANCE_DOMAINS.filter(
                (domain) => !isDomainReadableWithoutAdmin(domain),
            );
            expect(unreadable).toEqual(expectedUnreadable);
            // The merged pull surface (CONFIG_DOMAINS) sheds both instance-only domains.
            expect(CONFIG_DOMAINS.filter((d) => !isDomainReadableWithoutAdmin(d))).toEqual([
                "logging",
                "provider-egress",
            ]);
            // Layer surfaces (user/workspace tabs reachable by non-admins) stay
            // fully readable: no request there can 403 on domain grounds.
            for (const domain of LAYER_DOMAINS.user) {
                expect(isDomainReadableWithoutAdmin(domain)).toBe(true);
            }
        });

        it("loadAllDomains sets error on failure", async () => {
            vi.spyOn(globalThis, "fetch").mockRejectedValue(new Error("Network error"));
            const store = useConfigStore();

            await store.loadAllDomains();

            expect(store.error).toBe("Network error");
            expect(store.loading).toBe(false);
        });
    });

    describe("session/profile fallback resolver", () => {
        function fallback(store: ReturnType<typeof useConfigStore>, sessionId: string) {
            return resolveChatModelSource({
                sessionBinding: store.getActiveModel(sessionId),
                profile: parseLlmProfileValue(store.mergedConfig["model-config"]?.profile),
            });
        }

        it("keeps session connection details without treating its UUID as the provider", () => {
            const store = useConfigStore();
            seedReadyModel(store, "openai", "gpt-4o");
            const catalog = store.modelCache.providers!.openai;
            store.modelCache.providers = {
                "connection-a": { ...catalog, connectionId: "connection-a" },
                "connection-b": { ...catalog, connectionId: "connection-b", status: "unreachable" },
            };
            store.setSessionModel("s1", {
                provider: "openai",
                model: "gpt-4o",
                connectionId: "connection-a",
                connectionRevision: 3,
            });
            expect(store.getActiveModel("s1")).toEqual({
                provider: "openai",
                model: "gpt-4o",
                connectionId: "connection-a",
                connectionRevision: 3,
            });
            expect(fallback(store, "s1")).toMatchObject({
                provider: "openai",
                model: "gpt-4o",
                source: "session",
            });
            // 清单状态不否决来源 —— 变的是"角标"，不是"会不会发"。
            // 若对 unreachable / 未登记连接一律返回 undefined，UI 会说未绑定、
            // CP 却照常按会话列发送（展示与事实反了）。
            store.setSessionModel("s1", {
                provider: "openai",
                model: "gpt-4o",
                connectionId: "connection-b",
            });
            expect(fallback(store, "s1").model).toBe("gpt-4o");
            store.setSessionModel("s1", {
                provider: "openai",
                model: "gpt-4o",
                connectionId: "missing-connection",
            });
            expect(fallback(store, "s1").provider).toBe("openai");
            // 会话行的 provider 就是权威（不是连接 UUID）：deepseek + gpt-4o 仍是 deepseek。
            store.setSessionModel("s1", {
                provider: "deepseek",
                model: "gpt-4o",
                connectionId: "connection-a",
            });
            expect(fallback(store, "s1")).toMatchObject({
                provider: "deepseek",
                model: "gpt-4o",
                source: "session",
            });
        });

        it("keeps provider-based callers and unbound defaults on real provider IDs", () => {
            const store = useConfigStore();
            seedReadyModel(store, "openai", "gpt-4o");
            const catalog = store.modelCache.providers!.openai;
            store.modelCache.providers = {
                "connection-a": { ...catalog, connectionId: "connection-a" },
                "connection-b": {
                    ...catalog,
                    connectionId: "connection-b",
                    models: [{ name: "gpt-4.1", capabilities: { chat: true } }],
                },
            };
            expect(store.findProviderForModel("gpt-4o")).toBe("openai");
            expect(store.getChatModels("openai")).toEqual(["gpt-4o", "gpt-4.1"]);
            expect(store.getChatModels("connection-a")).toEqual([]);
            expect(store.isChatModelAvailable("openai", "gpt-4.1", "connection-a")).toBe(false);
            expect(store.isChatModelAvailable("openai", "gpt-4.1", "connection-b")).toBe(true);
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "openai",
                        connectionKey: "default",
                        model: "gpt-4o",
                    }),
                },
            };
            expect(fallback(store, "s1")).toMatchObject({
                provider: "openai",
                model: "gpt-4o",
                source: "llm-profile",
            });
            store.setSessionModel("s1", { provider: "openai", model: "gpt-4.1" });
            expect(fallback(store, "s1")).toMatchObject({
                provider: "openai",
                model: "gpt-4.1",
                source: "session",
            });
        });

        it("returns session binding when set", () => {
            const store = useConfigStore();
            seedReadyModel(store, "deepseek", "deepseek-chat");
            store.setSessionModel("s1", { provider: "deepseek", model: "deepseek-chat" });

            expect(fallback(store, "s1")).toMatchObject({
                provider: "deepseek",
                model: "deepseek-chat",
                source: "session",
            });
        });

        it("resolves the merged profile unit", () => {
            const store = useConfigStore();
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "openai",
                        connectionKey: "default",
                        model: "gpt-4o",
                    }),
                },
            };
            seedReadyModel(store, "openai", "gpt-4o");

            expect(fallback(store, "s1")).toMatchObject({
                provider: "openai",
                model: "gpt-4o",
                source: "llm-profile",
            });
        });

        it("has no implicit fallback when no profile exists (decision #10)", () => {
            const store = useConfigStore();
            seedReadyModel(store, "deepseek", "deepseek-chat");

            expect(fallback(store, "s1")).toMatchObject({
                provider: null,
                model: null,
                source: "none",
            });

            // Keys outside the known set are not read.
            store.mergedConfig = {
                "model-config": { defaultProvider: "deepseek", defaultModel: "deepseek-chat" },
            };
            expect(fallback(store, "s1")).toMatchObject({
                provider: null,
                model: null,
                source: "none",
            });
        });

        it("keeps the profile source even when its model is absent from the local catalog", () => {
            const store = useConfigStore();
            seedReadyModel(store, "anthropic", "claude-sonnet-4-20250514");
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "anthropic",
                        connectionKey: "default",
                        model: "gone-model",
                    }),
                },
            };

            // profile 是 CP 链路的第三层，它不查 UI 的清单缓存；
            // 清单里没有只该显示"本地清单未发现"角标，不该把来源判成不存在。
            expect(fallback(store, "s1")).toMatchObject({
                provider: "anthropic",
                model: "gone-model",
                source: "llm-profile",
            });
        });

        it("returns none when no binding or config exists", () => {
            const store = useConfigStore();
            expect(fallback(store, "s1")).toMatchObject({
                provider: null,
                model: null,
                source: "none",
            });
        });

        it("session binding takes precedence over the merged profile", () => {
            const store = useConfigStore();
            seedReadyModel(store, "deepseek", "deepseek-reasoner");
            store.setSessionModel("s1", { provider: "deepseek", model: "deepseek-reasoner" });
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "openai",
                        connectionKey: "default",
                        model: "gpt-4o",
                    }),
                },
            };

            expect(fallback(store, "s1")).toMatchObject({
                provider: "deepseek",
                model: "deepseek-reasoner",
                source: "session",
            });
        });

        it("returns the ready chat union when the provider filter is empty", () => {
            const store = useConfigStore();
            store.modelCache = {
                models: {},
                providers: {
                    openai: {
                        providerId: "openai",
                        status: "ready",
                        models: [
                            { name: "gpt-4o", capabilities: { chat: true } },
                            { name: "gpt-4o-mini-tts", capabilities: { chat: false } },
                        ],
                    },
                    deepseek: {
                        providerId: "deepseek",
                        status: "ready",
                        models: [{ name: "deepseek-chat", capabilities: { chat: true } }],
                    },
                },
            };

            expect(store.getChatModels("")).toEqual(["gpt-4o", "deepseek-chat"]);
        });

        it("ignores provider-less bindings so merged defaults win", () => {
            const store = useConfigStore();
            seedReadyModel(store, "openai", "gpt-4o");
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "openai",
                        connectionKey: "default",
                        model: "gpt-4o",
                    }),
                },
            };
            // A migrated string binding writes provider "" when it cannot be
            // attributed; availability is unverifiable, so defaults must win.
            store.setSessionModel("s1", { provider: "", model: "gpt-4o" });

            expect(fallback(store, "s1")).toMatchObject({
                provider: "openai",
                model: "gpt-4o",
                source: "llm-profile",
            });
        });
    });
});
