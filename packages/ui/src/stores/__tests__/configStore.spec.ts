import { describe, it, expect, beforeEach, vi } from "vitest";
import { setActivePinia, createPinia } from "pinia";
import {
    useConfigStore,
    CONFIG_DOMAINS,
    INSTANCE_DOMAINS,
    LAYER_DOMAINS,
    isDomainReadableWithoutAdmin,
} from "../config";
import { api } from "../../composables/api";
import { clearTabWorkspace, writeTabWorkspace } from "../../lib/workspaceContext";
import { useSessionParticipantsStore } from "../../features/workspace/stores/sessionParticipants";
import { useSessionStore } from "../session";
import type { SessionParticipantView } from "../../types/participant";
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

/** task-140：名册是"来源判定"的第二块数据，直接写 store 状态（不 mock 网络）。 */
function seedRoster(
    participants: SessionParticipantView[] | null,
    extra: { forbidden?: boolean; error?: string } = {},
) {
    const roster = useSessionParticipantsStore();
    roster.participants = participants;
    roster.forbidden = extra.forbidden ?? false;
    roster.error = extra.error ?? "";
}

/** task-2：会话行是"会话覆盖"那层的真源（CP 用四列判定），直接写 store 列表投影。 */
function seedSessionRow(
    id: string,
    row: {
        modelProvider?: string | null;
        modelName?: string | null;
        providerConnectionId?: string | null;
        connectionRevision?: number | null;
    },
) {
    const sessions = useSessionStore();
    sessions.sessions = [
        {
            id,
            title: "t",
            createdAt: "2026-11-21T00:00:00Z",
            updatedAt: "2026-11-21T00:00:00Z",
            workspaceId: "ws-1",
            agentPrincipalId: null,
            kind: null,
            spawnedFromSessionId: null,
            spawnedAt: null,
            modelProvider: row.modelProvider ?? null,
            modelName: row.modelName ?? null,
            providerConnectionId: row.providerConnectionId ?? null,
            connectionRevision: row.connectionRevision ?? null,
            context: {
                agents: [],
                ragContext: undefined,
                mcpContext: undefined,
                fileContext: undefined,
            },
        } as never,
    ];
}

function defaultToAgent(principalId: string): SessionParticipantView {
    return {
        participantId: `p-${principalId}`,
        principalKind: "AGENT",
        principalId,
        role: "MEMBER",
        deliveryDefaults: ["to"],
        orderIndex: 10,
        wakePolicy: "ALL_MESSAGES",
        respondPolicy: "ALWAYS",
        capabilities: { view: true, manage: true, mention: true, speakAs: false },
    } as SessionParticipantView;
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
                const url = typeof input === "string" ? input : input.url,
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
         * task-74：入参语义是「能否读实例内容」（CP 原子 `READ_INSTANCE_CONTENT`，
         * `ConfigController.java:89-90`），不是「是不是管理员」。用例名跟着改，
         * 否则下一个人会以为这里该传能力位。
         */
        it("loadAllDomains fetches and updates mergedConfig when instance content is readable", async () => {
            const requestedDomains: string[] = [];
            vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
                const url = typeof input === "string" ? input : input.url,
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
                const url = typeof input === "string" ? input : input.url,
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

            // PLAN-0573: logging is outside the CP non-admin readable set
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
            store.setSessionModel("s1", "openai", "gpt-4o", "connection-a", 3);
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
            // task-140（J1）：清单状态不再否决来源 —— 变的是"角标"，不是"会不会发"。
            // 旧实现在这里连 unreachable / 未登记连接一律返回 undefined，于是 UI 说未绑定、
            // CP 却照常按会话列发送（展示与事实反了）。
            store.setSessionModel("s1", "openai", "gpt-4o", "connection-b");
            expect(fallback(store, "s1").model).toBe("gpt-4o");
            store.setSessionModel("s1", "openai", "gpt-4o", "missing-connection");
            expect(fallback(store, "s1").provider).toBe("openai");
            // 会话行的 provider 就是权威（不是连接 UUID）：deepseek + gpt-4o 仍是 deepseek。
            store.setSessionModel("s1", "deepseek", "gpt-4o", "connection-a");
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
            store.setSessionModel("s1", "openai", "gpt-4.1");
            expect(fallback(store, "s1")).toMatchObject({
                provider: "openai",
                model: "gpt-4.1",
                source: "session",
            });
        });

        it("returns session binding when set", () => {
            const store = useConfigStore();
            seedReadyModel(store, "deepseek", "deepseek-chat");
            store.setSessionModel("s1", "deepseek", "deepseek-chat");

            expect(fallback(store, "s1")).toMatchObject({
                provider: "deepseek",
                model: "deepseek-chat",
                source: "session",
            });
        });

        it("resolves the merged profile unit (PLAN-0504)", () => {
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

            // Legacy keys have no compat reads.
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

            // task-140（J1）：profile 是 CP 链路的第三层，它不查 UI 的清单缓存；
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
            store.setSessionModel("s1", "deepseek", "deepseek-reasoner");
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

        it("returns the ready chat union when the provider filter is empty (PLAN-0503)", () => {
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

        it("ignores provider-less legacy bindings so merged defaults win (PLAN-0503 review)", () => {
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
            // Migration writes provider "" when a legacy string binding cannot be
            // attributed; availability is unverifiable, so defaults must win.
            store.setSessionModel("s1", "", "gpt-4o");

            expect(fallback(store, "s1")).toMatchObject({
                provider: "openai",
                model: "gpt-4o",
                source: "llm-profile",
            });
        });
    });

    describe("chat model source (task-140)", () => {
        it("does not read agent defaults from a stale auth workspace (task-1812)", async () => {
            const workspaceA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
            const workspaceB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
            const store = useConfigStore();
            const roster = useSessionParticipantsStore();
            roster.sessionId = "s1";
            seedRoster([defaultToAgent("agent-1")]);
            writeTabWorkspace({ id: workspaceB });
            const getAgents = vi.spyOn(api, "getWorkspaceAgents").mockResolvedValue([]);

            await store.ensureChatModelSource("s1", workspaceA);
            expect(getAgents).not.toHaveBeenCalled();

            await store.ensureChatModelSource("s1", workspaceB);
            expect(getAgents).toHaveBeenCalledTimes(1);
            expect(getAgents).toHaveBeenCalledWith(workspaceB);
        });

        it("reports the session override without waiting for the roster", () => {
            const store = useConfigStore();
            seedRoster(null);
            store.setSessionModel("s1", "deepseek", "deepseek-chat");

            expect(store.getChatModelSource("s1", "ws-1")).toMatchObject({
                status: "ready",
                provider: "deepseek",
                model: "deepseek-chat",
                source: "session",
            });
        });

        it("keeps a session override whose model is absent from the local catalog", () => {
            const store = useConfigStore();
            seedReadyModel(store, "deepseek", "deepseek-chat");
            seedRoster(null);
            store.setSessionModel("s1", "deepseek", "gone-model");

            const source = store.getChatModelSource("s1", "ws-1");
            expect(source.source).toBe("session");
            // J3：清单外只给角标，不否决 —— provider/model 仍然给得出来（能发）。
            expect(source.inDiscoveredList).toBe(false);
            expect(source.provider).toBe("deepseek");
            expect(source.model).toBe("gone-model");
        });

        it("stays loading instead of reporting no source while the roster is missing", () => {
            const store = useConfigStore();
            seedRoster(null);

            // 名册没到 ⇒ 还不知道 To 主体是谁 ⇒ loading ≠ none。
            expect(store.getChatModelSource("s1", "ws-1").status).toBe("loading");
        });

        it("waits for the workspace default before claiming there is no source", () => {
            const store = useConfigStore();
            seedRoster([defaultToAgent("agent-1")]);

            // 主体默认模型没读到（没缓存）⇒ 同样不能断言"没有来源"。
            expect(store.getChatModelSource("s1", "ws-1").status).toBe("loading");
        });

        it("falls back to the default-TO agent workspace default", async () => {
            const store = useConfigStore();
            const agents = vi.spyOn(api, "getWorkspaceAgents").mockResolvedValue([
                {
                    principalId: "agent-1",
                    defaultModelProvider: "deepseek",
                    defaultModelName: "deepseek-flash",
                } as never,
            ]);
            seedRoster([defaultToAgent("agent-1")]);

            await store.ensureWorkspaceAgentDefaults("ws-1");
            expect(agents).toHaveBeenCalledWith("ws-1");
            expect(store.getChatModelSource("s1", "ws-1")).toMatchObject({
                status: "ready",
                provider: "deepseek",
                model: "deepseek-flash",
                source: "agent-principal",
            });
        });

        it("falls back to the llm profile when the default-TO agent has no default", async () => {
            const store = useConfigStore();
            vi.spyOn(api, "getWorkspaceAgents").mockResolvedValue([
                {
                    principalId: "agent-1",
                    defaultModelProvider: null,
                    defaultModelName: null,
                } as never,
            ]);
            seedRoster([defaultToAgent("agent-1")]);
            await store.ensureWorkspaceAgentDefaults("ws-1");
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "openai",
                        connectionKey: "default",
                        model: "gpt-4o",
                    }),
                },
            };

            expect(store.getChatModelSource("s1", "ws-1")).toMatchObject({
                provider: "openai",
                model: "gpt-4o",
                source: "llm-profile",
            });
        });

        it("reports none when every layer is empty", async () => {
            const store = useConfigStore();
            vi.spyOn(api, "getWorkspaceAgents").mockResolvedValue([]);
            seedRoster([]);
            await store.ensureWorkspaceAgentDefaults("ws-1");

            expect(store.getChatModelSource("s1", "ws-1")).toEqual({
                status: "ready",
                provider: null,
                model: null,
                source: "none",
                inDiscoveredList: null,
            });
        });

        it("treats a not-yet-fetched catalog as unknown, not as a miss", () => {
            const store = useConfigStore();
            seedRoster(null);
            store.setSessionModel("s1", "deepseek", "deepseek-chat");

            // 清单还没拉到 ⇒ 角标未知（null），而不是 false（那会显示"本地清单未发现"）。
            expect(store.getChatModelSource("s1", "ws-1").inDiscoveredList).toBeNull();
        });

        it("drops to the agent default as soon as the session override is cleared", async () => {
            const store = useConfigStore();
            vi.spyOn(api, "getWorkspaceAgents").mockResolvedValue([
                {
                    principalId: "agent-1",
                    defaultModelProvider: "deepseek",
                    defaultModelName: "deepseek-flash",
                } as never,
            ]);
            seedRoster([defaultToAgent("agent-1")]);
            await store.ensureWorkspaceAgentDefaults("ws-1");
            store.setSessionModel("s1", "openai", "gpt-4o");
            expect(store.getChatModelSource("s1", "ws-1").source).toBe("session");

            // 会话覆盖被清掉（legacy 迁移会留下 provider ""）⇒ 立刻回落到主体默认。
            store.setSessionModel("s1", "", "");
            expect(store.getChatModelSource("s1", "ws-1")).toMatchObject({
                source: "agent-principal",
                model: "deepseek-flash",
            });
        });

        it("keeps the session/profile fallback in step with the resolver", () => {
            const store = useConfigStore();
            seedRoster(null);
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "anthropic",
                        connectionKey: "default",
                        model: "claude-sonnet-4-20250514",
                    }),
                },
            };
            expect(
                resolveChatModelSource({
                    sessionBinding: store.getActiveModel("s1"),
                    profile: parseLlmProfileValue(store.mergedConfig["model-config"]?.profile),
                }),
            ).toMatchObject({ provider: "anthropic" });
            store.setSessionModel("s1", "deepseek", "deepseek-reasoner");
            const source = store.getChatModelSource("s1", "ws-1");
            expect(
                resolveChatModelSource({
                    sessionBinding: store.getActiveModel("s1"),
                    profile: parseLlmProfileValue(store.mergedConfig["model-config"]?.profile),
                }),
            ).toEqual(expect.objectContaining({ provider: source.provider, model: source.model }));
        });

        // ---- task-2：三态之外的第三种「不知道」——读失败不许猜成「没有来源」 ----

        it("reports unavailable (not none) when the roster read failed", () => {
            const store = useConfigStore();
            // 403/失败 ⇒ To 主体是谁都不知道；此时若回落到 profile 就是猜。
            seedRoster(null, { error: "boom" });
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "openai",
                        connectionKey: "default",
                        model: "gpt-4o",
                    }),
                },
            };

            expect(store.getChatModelSource("s1", "ws-1")).toEqual({
                status: "unavailable",
                provider: null,
                model: null,
                source: "none",
                inDiscoveredList: null,
            });
        });

        it("reports unavailable when the roster is forbidden", () => {
            const store = useConfigStore();
            seedRoster(null, { forbidden: true });
            expect(store.getChatModelSource("s1", "ws-1").status).toBe("unavailable");
        });

        it("reports unavailable (not the profile) when the workspace defaults read failed", async () => {
            const store = useConfigStore();
            vi.spyOn(api, "getWorkspaceAgents").mockRejectedValue(new Error("network down"));
            seedRoster([defaultToAgent("agent-1")]);
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "openai",
                        connectionKey: "default",
                        model: "gpt-4o",
                    }),
                },
            };

            await store.ensureWorkspaceAgentDefaults("ws-1");

            // 关键反证：profile 是**下一层**；主体默认没读到就断言 profile，等于替 CP 猜。
            const source = store.getChatModelSource("s1", "ws-1");
            expect(source.status).toBe("unavailable");
            expect(source.provider).toBeNull();
            expect(source.model).toBeNull();
        });

        // ---- task-2：会话覆盖那层必须读**会话行**（CP dispatch 的真源），不是本地镜像 ----

        it("reads the session-row binding as the session override", () => {
            const store = useConfigStore();
            seedSessionRow("s1", {
                modelProvider: "deepseek",
                modelName: "deepseek-chat",
                providerConnectionId: "conn-1",
                connectionRevision: 7,
            });
            seedRoster(null);
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "openai",
                        connectionKey: "default",
                        model: "fake-openai",
                    }),
                },
            };

            // 反证：只读本地镜像时这里会答 llm-profile/openai，与 CP 实际派发的 deepseek 相反。
            expect(store.getChatModelSource("s1", "ws-1")).toMatchObject({
                status: "ready",
                provider: "deepseek",
                model: "deepseek-chat",
                source: "session",
            });
        });

        it("treats three session-row columns as a bound session even without connectionRevision", () => {
            const store = useConfigStore();
            // 会话列表投影不返回 connectionRevision（实测 GET /api/v1/sessions），
            // 照 CP 四列判据会把真栈里每个已绑会话都判成半绑 ⇒ 全站"未绑定"。
            seedSessionRow("s1", {
                modelProvider: "deepseek",
                modelName: "deepseek-chat",
                providerConnectionId: "conn-1",
            });
            seedRoster(null);

            expect(store.getChatModelSource("s1", "ws-1")).toMatchObject({
                status: "ready",
                source: "session",
                provider: "deepseek",
                model: "deepseek-chat",
            });
        });

        it("reports unavailable for a partial session-row binding instead of guessing a lower layer", () => {
            const store = useConfigStore();
            // 四列有值但不全 ⇒ CP 抛 409 API_TYPE_REBIND_REQUIRED(partial_binding)。
            seedSessionRow("s1", { modelProvider: "deepseek", modelName: "deepseek-chat" });
            seedRoster(null);
            store.mergedConfig = {
                "model-config": {
                    profile: JSON.stringify({
                        providerId: "openai",
                        connectionKey: "default",
                        model: "fake-openai",
                    }),
                },
            };

            const source = store.getChatModelSource("s1", "ws-1");
            expect(source.status).toBe("unavailable");
            expect(source.provider).toBeNull();
        });

        it("lets an explicit local override win over the session row", () => {
            const store = useConfigStore();
            seedSessionRow("s1", {
                modelProvider: "deepseek",
                modelName: "deepseek-chat",
                providerConnectionId: "conn-1",
                connectionRevision: 7,
            });
            store.setSessionModel("s1", "openai", "gpt-4o", "conn-2", 3);

            expect(store.getChatModelSource("s1", "ws-1")).toMatchObject({
                source: "session",
                provider: "openai",
                model: "gpt-4o",
            });
        });

        it("falls back to the session row after the local override is cleared", () => {
            const store = useConfigStore();
            seedSessionRow("s1", {
                modelProvider: "deepseek",
                modelName: "deepseek-chat",
                providerConnectionId: "conn-1",
                connectionRevision: 7,
            });
            store.setSessionModel("s1", "", "");

            expect(store.getChatModelSource("s1", "ws-1")).toMatchObject({
                source: "session",
                provider: "deepseek",
                model: "deepseek-chat",
            });
        });

        it("recovers to ready after a failed workspace-defaults read is retried", async () => {
            const store = useConfigStore();
            vi.spyOn(api, "getWorkspaceAgents")
                .mockRejectedValueOnce(new Error("network down"))
                .mockResolvedValueOnce([
                    {
                        principalId: "agent-1",
                        defaultModelProvider: "deepseek",
                        defaultModelName: "deepseek-flash",
                    } as never,
                ]);
            seedRoster([defaultToAgent("agent-1")]);
            await store.ensureWorkspaceAgentDefaults("ws-1");
            expect(store.getChatModelSource("s1", "ws-1").status).toBe("unavailable");

            // 失效即作废失败标记：下一次 ensure 是新读取，成功就回到 ready。
            store.invalidateWorkspaceAgentDefaults("ws-1");
            await store.ensureWorkspaceAgentDefaults("ws-1");

            expect(store.getChatModelSource("s1", "ws-1")).toMatchObject({
                status: "ready",
                provider: "deepseek",
                model: "deepseek-flash",
                source: "agent-principal",
            });
        });
    });

    describe("findProviderForModel", () => {
        it("finds provider from modelCache", () => {
            const store = useConfigStore();
            seedReadyModel(store, "openai", "gpt-4o");

            expect(store.findProviderForModel("gpt-4o")).toBe("openai");
        });

        it("returns undefined when model is not in cache", () => {
            const store = useConfigStore();
            store.modelCache = { models: {}, providers: {} };

            expect(store.findProviderForModel("unknown")).toBeUndefined();
        });
    });

    describe("fetchModels", () => {
        it("populates modelCache on success", async () => {
            vi.spyOn(globalThis, "fetch").mockResolvedValue(
                new Response(JSON.stringify({ models: { deepseek: ["deepseek-chat"] } }), {
                    status: 200,
                }),
            );
            const store = useConfigStore();

            await store.fetchModels();

            expect(store.modelCache.models).toEqual({ deepseek: ["deepseek-chat"] });
        });

        it("sets modelError on failure", async () => {
            vi.spyOn(globalThis, "fetch").mockRejectedValue(new Error("Network error"));
            const store = useConfigStore();

            await store.fetchModels();

            expect(store.modelError).toBe("Network error");
        });
    });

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
            store.setSessionModel("session-a", "openai", "gpt-4o");
            store.toggleFavorite("openai", "gpt-4o");

            store.clearForUserSwitch();

            expect(store.mergedConfig).toEqual({});
            expect(store.modelCache).toEqual({ models: {}, providers: {} });
            expect(store.getActiveModel("session-a")).toBeUndefined();
            expect(store.modelFavorites).toEqual([]);
        });
    });

    describe("layer config (PLAN-0307 T2.17)", () => {
        function mockLayerFetch() {
            const calls: { url: string; init?: RequestInit }[] = [];
            vi.spyOn(globalThis, "fetch").mockImplementation((input, init) => {
                const url = typeof input === "string" ? input : input.url;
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

        it("loadLayerDomains fetches only the layer domain set with includeMeta (task-253: no workspace query)", async () => {
            const calls = mockLayerFetch();
            const store = useConfigStore();

            await store.loadLayerDomains("user");

            // Each domain issues a config read plus a PLAN-0554 meta read.
            const domainCalls = calls.filter((call) => !call.url.includes("/meta"));
            const metaCalls = calls.filter((call) => call.url.includes("/meta"));
            // task-1411：并域后用户层 8 → **5** 域（每域一次读 + 一次 meta）。
            expect(domainCalls).toHaveLength(5);
            expect(metaCalls).toHaveLength(5);
            for (const call of domainCalls) {
                expect(call.url).toContain("layer=user");
                expect(call.url).toContain("includeMeta=true");
                // task-253：工作区层从 UI 移除后，读面不再拼 workspaceId 查询参数。
                expect(call.url).not.toContain("workspaceId=");
            }
            for (const call of metaCalls) {
                expect(call.url).toContain("layer=user");
                expect(call.url).not.toContain("includeMeta=true");
                expect(call.url).not.toContain("workspaceId=");
            }
            expect(Object.keys(store.layerConfig.user)).toHaveLength(5);
            // task-485：撤出设置区的域**不再发起读**（否则等于白打一次 CP，还带 403 风险）。
            expect(calls.some((call) => call.url.includes("/config/agent-profile"))).toBe(false);
            expect(store.layerConfig.user["embedding"]).toEqual({ "user-embedding-key": "value" });
            expect(store.envOverridden["embedding"]).toEqual({ model: "env-model" });
            expect(store.envOverridden["rag"]).toEqual({});
        });

        it("job-policy is instance-only once the workspace layer is gone (PLAN-0373 / task-253)", async () => {
            const calls = mockLayerFetch(),
                store = useConfigStore();

            expect(INSTANCE_DOMAINS).toContain("job-policy");
            expect(LAYER_DOMAINS.user).not.toContain("job-policy");

            await store.loadLayerDomains("instance");
            expect(calls.some((c) => c.url.includes("/config/job-policy?layer=instance"))).toBe(
                true,
            );
            // task-1411：实例层矩阵 = 域宇宙 9 − `agent-profile` = 8 ⇒ 断言改成对 `LAYER_DOMAINS.instance`
            // 取值（不再等于 `INSTANCE_DOMAINS.length`：那是**域宇宙**，域类不减、矩阵格减）。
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
            // task-1411：并域后 5 域（模型/智能体各自从 3/2 个旧域收到 1 个）。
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

            await store.putLayerConfig("user", "rag", { topK: "5" });
            await store.putLayerConfig("user", "agent-profile", { userName: "zero" });
            await store.putLayerConfig("instance", "logging", { logLevel: "DEBUG" });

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

            await store.putLayerConfig(
                "workspace",
                "job-policy",
                { defaultTimeoutSecs: "60" },
                { workspaceId: "77777777-7777-4777-8777-777777777777" },
            );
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
                    defaultTimeoutSecs: "60",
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

            // PLAN-0766：workspace-default 也是全局层的成员，切换/登出时必须一起清。
            // PLAN-0773 M4-1（task-190）：per-workspace 层 `workspace` 也进 `layerConfig`，登出/切换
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

/**
 * task-155：从**死页** `views/settings/ConfigSettings.vue` 的 spec 迁来的**域注册矩阵**断言。
 *
 * 为什么搬：死页生产 0 import、router 未路由（判定见
 * `internal/A03-xihe/evidence/2026-11-12-dead-page-config-settings/`），计划删除；但它的 spec 里有
 * **4 组**断言断的是 `stores/config.ts` 的域矩阵 —— 与渲染无关，删页就丢。搬前活覆盖：
 * `job-policy` 已有等价覆盖（见 `loadLayerDomains` 用例）；`agent-config` **只有 2/3**
 * （本节补"个人层也可写"）；`model-config` / `agent-config` **0 覆盖**（本节迁入）。
 * 另补 `model-config`（死页从未断言过它的**注册**，只有渲面用例）与 `approval-policy`
 * （死页只以"个人层不渲面板"隐含表达矩阵事实）。逐域对照见
 * `internal/A03-xihe/evidence/2026-11-12-configstore-domain-assertions/` §2。
 *
 * 判据：本组只断"矩阵事实"（哪个域在哪层可写、在不在合并视图），**不断渲染**；
 * 渲染面由 `SettingsDomainView` / `ProviderHub` 的 spec 负责。矩阵 SSOT 是 `stores/config.ts`，
 * 与 CP `ConfigService` 的 `*_WRITABLE_DOMAINS` 对账由 PLAN-0752/0766 的文档矩阵承担。
 */
describe("域注册矩阵（task-155：从死页 ConfigSettings.spec 迁移）", () => {
    it("agent-config：实例/个人可写，工作区默认层同样登记", () => {
        expect(LAYER_DOMAINS.instance).toContain("agent-config");
        expect(LAYER_DOMAINS.user).toContain("agent-config");
        // D-1122 / T2.4：workspace-default 是 4 域（5 − 1，不含 service-only 的 context-templates）。
        expect(LAYER_DOMAINS["workspace-default"]).toContain("agent-config");
    });

    it("model-config：实例/个人可写且保留在合并视图，工作区层已退出（D-1122 / T2.4）", () => {
        expect(INSTANCE_DOMAINS).toContain("model-config");
        expect(LAYER_DOMAINS.instance).toContain("model-config");
        expect(LAYER_DOMAINS.user).toContain("model-config");
        // 翻面不删（D-1122 49A / PLAN-0766 T2.4，2026-11-13）：模型 4 域退出工作区层，
        // CP WORKSPACE_WRITABLE_DOMAINS 已不含它 ⇒ 这一向从"含"变"不含"。
        expect(LAYER_DOMAINS["workspace-default"]).not.toContain("model-config");
        // 与 model-config 相反：它是可在合并视图读的域（agent/context 模板才 explicit-only）。
        expect(CONFIG_DOMAINS).toContain("model-config");
    });

    it("agent-config：实例/个人可写，并在合并视图（task-1411 并域后不再是 explicit-only）", () => {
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
