import { describe, it, expect, beforeEach, vi } from "vitest";
import { setActivePinia, createPinia } from "pinia";
import { useConfigStore } from "../config";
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

/** 名册是"来源判定"的第二块数据，直接写 store 状态（不 mock 网络）。 */
function seedRoster(
    participants: SessionParticipantView[] | null,
    extra: { forbidden?: boolean; error?: string } = {},
) {
    const roster = useSessionParticipantsStore();
    roster.participants = participants;
    roster.forbidden = extra.forbidden ?? false;
    roster.error = extra.error ?? "";
}

/** 会话行是"会话覆盖"那层的真源（CP 用四列判定），直接写 store 列表投影。 */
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
    describe("chat model source", () => {
        it("does not read agent defaults from a stale auth workspace", async () => {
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
            store.setSessionModel("s1", { provider: "deepseek", model: "deepseek-chat" });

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
            store.setSessionModel("s1", { provider: "deepseek", model: "gone-model" });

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
            store.setSessionModel("s1", { provider: "deepseek", model: "deepseek-chat" });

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
            store.setSessionModel("s1", { provider: "openai", model: "gpt-4o" });
            expect(store.getChatModelSource("s1", "ws-1").source).toBe("session");

            // 会话覆盖被清掉（迁移会留下 provider ""）⇒ 立刻回落到主体默认。
            store.setSessionModel("s1", { provider: "", model: "" });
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
            store.setSessionModel("s1", { provider: "deepseek", model: "deepseek-reasoner" });
            const source = store.getChatModelSource("s1", "ws-1");
            expect(
                resolveChatModelSource({
                    sessionBinding: store.getActiveModel("s1"),
                    profile: parseLlmProfileValue(store.mergedConfig["model-config"]?.profile),
                }),
            ).toEqual(expect.objectContaining({ provider: source.provider, model: source.model }));
        });

        // ---- 三态之外的第三种「不知道」——读失败不许猜成「没有来源」 ----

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

        // ---- 会话覆盖那层必须读**会话行**（CP dispatch 的真源），不是本地镜像 ----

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
            store.setSessionModel("s1", {
                provider: "openai",
                model: "gpt-4o",
                connectionId: "conn-2",
                connectionRevision: 3,
            });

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
            store.setSessionModel("s1", { provider: "", model: "" });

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
});
