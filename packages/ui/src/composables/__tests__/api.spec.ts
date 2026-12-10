import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import {
    api,
    apiAuthHeaders,
    ApiError,
    normalizeApprovalRequest,
    normalizeSafePolicySummary,
    registerForceLogout,
    registerWorkspaceContextRequired,
    workspaceJobErrorReason,
} from "../api";
import { handleUnauthorized } from "../../services/chatTransport";
import { logger } from "../../lib/logger";
import {
    resetActiveRouteWorkspaceId,
    writeActiveRouteWorkspaceId,
} from "../../lib/workspaceContext";

let fetchSpy: ReturnType<typeof vi.spyOn>;
const TEST_PASSWORD = `ui-test-${globalThis.crypto.randomUUID()}`,
    INVALID_PASSWORD = `ui-invalid-${globalThis.crypto.randomUUID()}`,
    APPROVAL_ID = "11111111-1111-4111-8111-111111111111",
    APPROVAL_ID_2 = "22222222-2222-4222-8222-222222222222",
    RUN_ID = "33333333-3333-4333-8333-333333333333",
    RUN_ID_2 = "44444444-4444-4444-8444-444444444444",
    SESSION_ID = "55555555-5555-4555-8555-555555555555",
    WORKSPACE_ID = "66666666-6666-4666-8666-666666666666";

beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    resetActiveRouteWorkspaceId();
    fetchSpy = vi.spyOn(globalThis, "fetch");
});

afterEach(() => {
    fetchSpy.mockRestore();
});

describe("api.login", () => {
    it("sends POST to /api/v1/auth/login with credentials", async () => {
        const mockResponse = {
            accessToken: "test-token",
            user: { id: "1", email: "test@test.com" },
        };
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve(mockResponse),
        } as Response);

        const result = await api.login("test@test.com", TEST_PASSWORD);

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/auth/login",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({ identifier: "test@test.com", password: TEST_PASSWORD }),
            }),
        );
        expect(result.accessToken).toBe("test-token");
        expect(result.user.email).toBe("test@test.com");
    });

    it("includes Authorization header when token exists", async () => {
        localStorage.setItem("xihe-token", "existing-token");
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve({ accessToken: "t", user: { id: "1", email: "a@b.com" } }),
        } as Response);

        await api.login("a@b.com", TEST_PASSWORD);

        const callHeaders = (fetchSpy.mock.calls[0][1] as RequestInit).headers as Record<
            string,
            string
        >;
        expect(callHeaders["Authorization"]).toBe("Bearer existing-token");
    });

    it("throws on non-ok response", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: false,
            status: 401,
            json: () =>
                Promise.resolve({ code: "INVALID_CREDENTIALS", detail: "Invalid credentials" }),
        } as Response);

        await expect(api.login("bad@test.com", INVALID_PASSWORD)).rejects.toThrow(
            "Invalid credentials",
        );
    });

    it("clears token and invokes the registered logout on 401 without refresh token", async () => {
        localStorage.setItem("xihe-token", "existing-token");
        localStorage.setItem("xihe-user", "{}");
        // @ts-expect-error jsdom allows location.href assignment
        delete window.location;
        // @ts-expect-error redefine for test
        window.location = { href: "/chat", pathname: "/chat", search: "" };
        const logoutSpy = vi.fn<() => void>();
        registerForceLogout(logoutSpy);

        fetchSpy.mockResolvedValueOnce({
            ok: false,
            status: 401,
            json: () => Promise.resolve({ error: "Unauthorized" }),
        } as Response);

        await expect(api.getSessions()).rejects.toThrow("Session expired");
        expect(logoutSpy).toHaveBeenCalledTimes(1);
        expect(localStorage.getItem("xihe-token")).toBeNull();
        expect(localStorage.getItem("xihe-user")).toBeNull();
        // SPA route: the api layer never hard-navigates.
        expect(window.location.href).toBe("/chat");
        registerForceLogout(() => undefined);
    });

    it("recovers a 409 WORKSPACE_CONTEXT_REQUIRED in the picker instead of logging out (BL-181)", async () => {
        localStorage.setItem("xihe-token", "existing-token");
        const logoutSpy = vi.fn<() => void>();
        const pickerSpy = vi.fn<() => void>();
        registerForceLogout(logoutSpy);
        registerWorkspaceContextRequired(pickerSpy);

        fetchSpy.mockResolvedValueOnce({
            ok: false,
            status: 409,
            clone: () => ({
                json: () => Promise.resolve({ code: "WORKSPACE_CONTEXT_REQUIRED" }),
            }),
            json: () => Promise.resolve({ code: "WORKSPACE_CONTEXT_REQUIRED" }),
        } as unknown as Response);

        await expect(api.getSessions()).rejects.toThrow(/API error 409/);
        expect(pickerSpy).toHaveBeenCalledTimes(1);
        expect(logoutSpy).not.toHaveBeenCalled();
        expect(localStorage.getItem("xihe-token")).toBe("existing-token");
        registerWorkspaceContextRequired(() => undefined);
        registerForceLogout(() => undefined);
    });

    it("does not redirect on 401 when already on public auth pages", async () => {
        localStorage.setItem("xihe-token", "existing-token");
        // @ts-expect-error jsdom allows location.href assignment
        delete window.location;
        // @ts-expect-error redefine for test
        window.location = { href: "/login", pathname: "/login" };

        fetchSpy.mockResolvedValueOnce({
            ok: false,
            status: 401,
            json: () => Promise.resolve({ error: "Unauthorized" }),
        } as Response);

        await expect(api.getSessions()).rejects.toThrow("Session expired");
        expect(window.location.href).toBe("/login");
        expect(localStorage.getItem("xihe-token")).toBeNull();
    });

    it("keeps the session on a reveal step-up 401 (domain outcome, not expiry)", async () => {
        localStorage.setItem("xihe-token", "existing-token");
        localStorage.setItem("xihe-user", "{}");
        // @ts-expect-error jsdom allows location.href assignment
        delete window.location;
        // PLAN-0772 M2：凭据页已搬到资源区（层在 ?layer=），替身路径跟着换；
        // 断言本体与路径无关（step-up 401 不跳转 + token 保留）。
        // @ts-expect-error redefine for test
        window.location = {
            href: "/resources/credentials?layer=USER",
            pathname: "/resources/credentials",
        };

        fetchSpy.mockResolvedValueOnce({
            ok: false,
            status: 401,
            json: () =>
                Promise.resolve({
                    status: 401,
                    code: "CREDENTIAL_REVEAL_STEP_UP_FAILED",
                    detail: "wrong password",
                }),
        } as Response);

        await expect(
            api.revealCredential("11111111-2222-3333-4444-555555555555", TEST_PASSWORD),
        ).rejects.toThrow("wrong password");
        expect(localStorage.getItem("xihe-token")).toBe("existing-token");
        expect(localStorage.getItem("xihe-user")).toBe("{}");
        expect(window.location.href).toBe("/resources/credentials?layer=USER");
    });
});

describe("silent refresh on 401 (PLAN-0546)", () => {
    function mockJson(status: number, body: unknown): Response {
        return {
            ok: status >= 200 && status < 300,
            status,
            json: () => Promise.resolve(body),
        } as Response;
    }
    function mockLocation(pathname: string): void {
        // @ts-expect-error jsdom allows location.href assignment
        delete window.location;
        // @ts-expect-error redefine for test
        window.location = { href: pathname, pathname, search: "" };
    }

    it("refreshes once, stores new tokens and replays with the new bearer", async () => {
        mockLocation("/workbench");
        localStorage.setItem("xihe-token", "stale-token");
        localStorage.setItem("xihe-refresh-token", "valid-refresh");

        fetchSpy
            .mockResolvedValueOnce(mockJson(401, {}))
            .mockResolvedValueOnce(
                mockJson(200, { accessToken: "new-access", refreshToken: "new-refresh" }),
            )
            .mockResolvedValueOnce(mockJson(200, []));

        const sessions = await api.getSessions();

        expect(sessions.sessions).toEqual([]);
        const refreshCall = fetchSpy.mock.calls.find(([p]) => p === "/api/v1/auth/refresh");
        expect(refreshCall).toBeTruthy();
        expect((refreshCall as unknown[])[1]).toMatchObject({
            method: "POST",
            body: JSON.stringify({ refreshToken: "valid-refresh" }),
        });
        expect(localStorage.getItem("xihe-token")).toBe("new-access");
        expect(localStorage.getItem("xihe-refresh-token")).toBe("new-refresh");
        const replayCall = fetchSpy.mock.calls.at(-1) as unknown[];
        const replayHeaders = (replayCall[1] as RequestInit).headers as Record<string, string>;
        expect(replayHeaders["Authorization"]).toBe("Bearer new-access");
    });

    it("collapses concurrent 401s into a single refresh request", async () => {
        localStorage.setItem("xihe-token", "stale-token");
        localStorage.setItem("xihe-refresh-token", "valid-refresh");
        mockLocation("/workbench");

        let releaseRefresh: (() => void) | null = null;
        const gate = new Promise<void>((resolve) => {
            releaseRefresh = resolve;
        });
        let refreshed = false;
        fetchSpy.mockImplementation((input: RequestInfo | URL) => {
            const url = String(input);
            if (url.endsWith("/auth/refresh")) {
                return gate.then(() => {
                    refreshed = true;
                    return mockJson(200, {
                        accessToken: "new-access",
                        refreshToken: "new-refresh",
                    });
                });
            }
            // First wave 401s; replays (after refresh resolved) succeed.
            return refreshed
                ? Promise.resolve(mockJson(200, { sessions: [] }))
                : Promise.resolve(mockJson(401, {}));
        });

        const calls = Promise.all([
            api.getSessions(),
            api.getSessions(),
            api.getSessions(),
            api.getSessions(),
            api.getSessions(),
        ]);
        setTimeout(() => releaseRefresh?.(), 0);
        await calls;

        const refreshCalls = fetchSpy.mock.calls.filter(([p]) =>
            String(p).endsWith("/auth/refresh"),
        );
        expect(refreshCalls.length).toBe(1);
        const replayed = fetchSpy.mock.calls.filter(([p]) => String(p).endsWith("/sessions"));
        expect(replayed.length).toBe(10);
    });

    it("clears all three keys and notifies the registered logout on refresh failure", async () => {
        localStorage.setItem("xihe-token", "stale-token");
        localStorage.setItem("xihe-user", "{}");
        localStorage.setItem("xihe-refresh-token", "dead-refresh");
        mockLocation("/workbench");

        const logoutSpy = vi.fn<() => void>();
        registerForceLogout(logoutSpy);

        fetchSpy
            .mockResolvedValueOnce(mockJson(401, {}))
            .mockResolvedValueOnce(mockJson(401, { detail: "Invalid or expired refresh token" }));

        await expect(api.getSessions()).rejects.toThrow("Session expired");
        expect(logoutSpy).toHaveBeenCalledTimes(1);
        expect(localStorage.getItem("xihe-token")).toBeNull();
        expect(localStorage.getItem("xihe-user")).toBeNull();
        expect(localStorage.getItem("xihe-refresh-token")).toBeNull();
        registerForceLogout(() => undefined);
    });

    it("logs out without a second refresh when the replayed request is still 401", async () => {
        localStorage.setItem("xihe-token", "stale-token");
        localStorage.setItem("xihe-refresh-token", "valid-refresh");
        mockLocation("/workbench");

        const logoutSpy = vi.fn<() => void>();
        registerForceLogout(logoutSpy);

        fetchSpy
            .mockResolvedValueOnce(mockJson(401, {}))
            .mockResolvedValueOnce(
                mockJson(200, { accessToken: "new-access", refreshToken: "new-refresh" }),
            )
            .mockResolvedValueOnce(mockJson(401, {}));

        await expect(api.getSessions()).rejects.toThrow("Session expired");
        expect(logoutSpy).toHaveBeenCalledTimes(1);
        const refreshCalls = fetchSpy.mock.calls.filter(([p]) =>
            String(p).endsWith("/auth/refresh"),
        );
        expect(refreshCalls.length).toBe(1);
        registerForceLogout(() => undefined);
    });

    it("keeps a registered SPA logout path without window.location.href", async () => {
        localStorage.setItem("xihe-token", "stale-token");
        localStorage.setItem("xihe-user", "{}");
        localStorage.setItem("xihe-refresh-token", "dead-refresh");
        mockLocation("/workspace/chat");

        const logoutSpy = vi.fn<() => void>();
        registerForceLogout(logoutSpy);

        fetchSpy.mockResolvedValueOnce(mockJson(401, {})).mockResolvedValueOnce(mockJson(401, {}));

        await expect(api.getSessions()).rejects.toThrow("Session expired");
        // SPA route: no hard navigation happened (href untouched by api layer).
        expect(window.location.href).toBe("/workspace/chat");
        registerForceLogout(() => undefined);
    });
});

describe("api.register", () => {
    it("sends POST to /api/v1/auth/register with user data", async () => {
        const mockResponse = {
            accessToken: "reg-token",
            user: { id: "2", email: "new@test.com" },
        };
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve(mockResponse),
        } as Response);

        const result = await api.register("new@test.com", TEST_PASSWORD, "New User");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/auth/register",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({
                    email: "new@test.com",
                    password: TEST_PASSWORD,
                    name: "New User",
                }),
            }),
        );
        expect(result.accessToken).toBe("reg-token");
    });
});

describe("api.getSessions", () => {
    it("sends GET to /api/v1/sessions and returns session list", async () => {
        const mockSessions = {
            sessions: [
                { id: "1", title: "Chat 1", archived: false, workspaceId: WORKSPACE_ID },
                { id: "2", title: "Chat 2", archived: false, workspaceId: WORKSPACE_ID },
            ],
        };
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve(mockSessions),
        } as Response);

        const result = await api.getSessions();

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/sessions",
            expect.objectContaining({ headers: expect.any(Object) }),
        );
        expect(result.sessions).toHaveLength(2);
        expect(result.sessions[0].title).toBe("Chat 1");
    });
});

describe("api.createSession", () => {
    it("sends POST to /api/v1/sessions with title", async () => {
        const mockSession = {
            id: "3",
            title: "New Chat",
            archived: false,
            workspaceId: WORKSPACE_ID,
        };
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve(mockSession),
        } as Response);

        const result = await api.createSession("principal-1", "New Chat");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/sessions",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({ title: "New Chat", agentPrincipalId: "principal-1" }),
            }),
        );
        expect(result.id).toBe("3");
        expect(result.title).toBe("New Chat");
    });

    it("sends POST with the selected principal when title is omitted", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    id: "4",
                    title: "Untitled",
                    archived: false,
                    workspaceId: WORKSPACE_ID,
                }),
        } as Response);

        await api.createSession("principal-1");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/sessions",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({ agentPrincipalId: "principal-1" }),
            }),
        );
    });
});

describe("Workspace Agent management API", () => {
    it("reads templates from one explicit layer and scopes workspace reads", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({ layer: "workspace", workspaceId: "workspace-1", templates: [] }),
        } as Response);

        await api.getAgentTemplates("workspace", "workspace-1");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/agent-templates?layer=workspace&workspaceId=workspace-1",
            expect.objectContaining({ headers: expect.any(Object) }),
        );
    });

    it("unwraps the frozen {agents:[…]} envelope and never the legacy bare array", async () => {
        // PLAN-0622（CP `13e54cad`）：list 契约是 `{agents:[…]}`，item 用 `permissionsSnapshot`。
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    agents: [
                        {
                            principalId: "principal-1",
                            name: "Personal agent",
                            origin: "USER",
                            templateId: null,
                            templateName: null,
                            createdAt: "2026-11-02T00:00:00Z",
                            permissionsSnapshot: [],
                            bound: true,
                        },
                    ],
                }),
        } as Response);

        const agents = await api.getWorkspaceAgents("workspace-1");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/workspaces/workspace-1/agents",
            expect.objectContaining({ headers: expect.any(Object) }),
        );
        expect(agents).toHaveLength(1);
        expect(agents[0]).not.toHaveProperty("source");
        expect(agents[0].permissionsSnapshot).toEqual([]);
    });

    it("lists agent principals without a tier scope query and never reads response tier scope", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    principals: [
                        {
                            principalId: "principal-1",
                            name: "Role-bound agent",
                            scope: "INSTANCE",
                            source: "instance",
                        },
                    ],
                }),
        } as Response);

        const principals = await api.listAgentPrincipals();

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/agent-principals",
            expect.objectContaining({ headers: expect.any(Object) }),
        );
        expect(principals).toEqual([{ principalId: "principal-1", name: "Role-bound agent" }]);
    });

    it("degrades a row without permissionsSnapshot instead of handing the panel a crash", async () => {
        // `permissionsSnapshot` is required by `WorkspaceAgentView`, but one malformed row used to
        // abort the panel render (`permissionsSnapshot.length`), which froze the list on its previous
        // "loading" frame. The mapper keeps the failure observable and the row usable.
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    agents: [
                        {
                            principalId: "principal-bad",
                            name: "Legacy agent",
                            origin: "USER",
                            templateId: null,
                            templateName: null,
                            createdAt: "2026-11-02T00:00:00Z",
                            bound: true,
                            disabled: false,
                        },
                    ],
                }),
        } as Response);

        const agents = await api.getWorkspaceAgents("workspace-1");

        expect(agents).toHaveLength(1);
        expect(agents[0].permissionsSnapshot).toEqual([]);
    });

    it("reads one subject's memory through the canonical route with workspace authorization", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    memories: [
                        {
                            id: "memory-1",
                            pinned: true,
                            updatedAt: "2026-11-02T10:00:00Z",
                            content: "Prefers Chinese answers",
                            origin: "manual",
                        },
                    ],
                }),
        } as Response);

        const memories = await api.getWorkspaceAgentMemories("principal 1", "workspace/1");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/agent-principals/principal%201/memories?workspaceId=workspace%2F1",
            expect.objectContaining({ headers: expect.any(Object) }),
        );
        // 信封解包：`{memories:[…]}`，字段原样（不推断 pinned、不重排、不造 type/origin）。
        expect(memories).toEqual([
            {
                id: "memory-1",
                pinned: true,
                updatedAt: "2026-11-02T10:00:00Z",
                content: "Prefers Chinese answers",
                origin: "manual",
            },
        ]);
    });

    it("passes the archive filter only when asked for it (PLAN-0629 M1-5)", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve({ memories: [] }),
        } as Response);

        await api.getWorkspaceAgentMemories("principal-1", "workspace-1", "all");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/agent-principals/principal-1/memories?workspaceId=workspace-1&status=all",
            expect.objectContaining({ headers: expect.any(Object) }),
        );
    });

    it("drops malformed memory rows instead of guessing their fields", async () => {
        // v2 裁定：`type` 随 CP 删列，不再是必填（仍要求 id/pinned/updatedAt/content）；
        // 缺 `pinned` 等核心字段 ⇒ 丢行 + warn，绝不猜默认值。
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    memories: [
                        {
                            id: "ok",
                            pinned: false,
                            updatedAt: "2026-11-02T10:00:00Z",
                            content: "keep me",
                        },
                        {
                            id: "unknown-origin",
                            pinned: true,
                            updatedAt: "2026-11-02T10:00:00Z",
                            content: "keep but no origin chip",
                            origin: "candidate",
                        },
                        {
                            id: "missing-pinned",
                            updatedAt: "2026-11-02T10:00:00Z",
                            content: "drop me too",
                        },
                    ],
                }),
        } as Response);

        const memories = await api.getWorkspaceAgentMemories("principal-1", "workspace-1");

        expect(memories.map((memory) => memory.id)).toEqual(["ok", "unknown-origin"]);
        // 不受支持的 origin 不渲染 → 解析结果里不带该字段。
        expect(memories[1]).not.toHaveProperty("origin");
    });

    it("treats a malformed memory envelope as empty instead of throwing", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve({}),
        } as Response);

        await expect(api.getWorkspaceAgentMemories("principal-1", "workspace-1")).resolves.toEqual(
            [],
        );
    });

    it("creates memory on the canonical route with workspace as query authorization", async () => {
        fetchSpy.mockResolvedValueOnce({ ok: true, status: 204 } as Response);

        await api.createAgentMemory("principal 1", "workspace/1", {
            content: "记住这一点",
            pinned: true,
        });

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/agent-principals/principal%201/memories?workspaceId=workspace%2F1",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({ content: "记住这一点", pinned: true }),
            }),
        );
    });

    it("updates memory on the canonical route and keeps the workspace authorization query", async () => {
        fetchSpy.mockResolvedValueOnce({ ok: true, status: 204 } as Response);

        await api.updateAgentMemory("principal 1", "workspace/1", {
            memoryId: "memory 1",
            input: { content: "更新后的内容", pinned: false },
        });

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/agent-principals/principal%201/memories/memory%201?workspaceId=workspace%2F1",
            expect.objectContaining({
                method: "PATCH",
                body: JSON.stringify({ content: "更新后的内容", pinned: false }),
            }),
        );
    });

    it("archives memory on the canonical route and keeps the workspace authorization query", async () => {
        fetchSpy.mockResolvedValueOnce({ ok: true, status: 204 } as Response);

        await api.deleteAgentMemory("principal 1", "workspace/1", "memory 1");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/agent-principals/principal%201/memories/memory%201?workspaceId=workspace%2F1",
            expect.objectContaining({ method: "DELETE" }),
        );
    });

    it("disables a principal through the dedicated 204 route", async () => {
        fetchSpy.mockResolvedValueOnce({ ok: true, status: 204 } as Response);

        await api.disableAgentPrincipal("principal-1");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/agent-principals/principal-1/disable",
            expect.objectContaining({ method: "POST" }),
        );
    });
    it("creates a principal without creating a Workspace binding", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    principalId: "principal-1",
                    templateId: null,
                    templateName: null,
                    createdAt: "2026-09-24T00:00:00Z",
                }),
        } as Response);

        const result = await api.createAgentPrincipal({ name: "Research Agent" });

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/agent-principals",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({ name: "Research Agent" }),
            }),
        );
        expect(result.principalId).toBe("principal-1");
    });

    it("writes only the Workspace cap and supports independent unbinding", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve({ permissions: [] }),
        } as Response);
        await api.updateWorkspaceAgentCap("workspace/1", "principal 1", [
            { actionClass: "read", resource: "src/*" },
        ]);
        expect(fetchSpy).toHaveBeenNthCalledWith(
            1,
            "/api/v1/workspaces/workspace%2F1/agents/principal%201",
            expect.objectContaining({
                method: "PUT",
                body: JSON.stringify({ permissions: [{ actionClass: "read", resource: "src/*" }] }),
            }),
        );

        fetchSpy.mockResolvedValueOnce({ ok: true, status: 204 } as Response);
        await api.deleteWorkspaceAgent("workspace/1", "principal 1");
        expect(fetchSpy).toHaveBeenNthCalledWith(
            2,
            "/api/v1/workspaces/workspace%2F1/agents/principal%201",
            expect.objectContaining({ method: "DELETE" }),
        );
    });
});

describe("api.deleteSession", () => {
    it("sends DELETE to /api/v1/sessions/:id", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            status: 204,
        } as Response);

        await api.deleteSession("session-123");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/sessions/session-123",
            expect.objectContaining({ method: "DELETE", headers: expect.any(Object) }),
        );
    });

    it("includes Authorization header for every HTTP request", async () => {
        localStorage.setItem("xihe-token", "some-token");
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            status: 204,
        } as Response);

        await api.deleteSession("s1");

        const callOptions = fetchSpy.mock.calls[0][1] as RequestInit;
        expect((callOptions.headers as Record<string, string>).Authorization).toBe(
            "Bearer some-token",
        );
    });
});

describe("Session branch APIs", () => {
    it("loads branch options and scopes message reads by the required branch ID", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve({ sessionId: SESSION_ID, items: [] }),
        } as Response);
        await api.getSessionBranches(SESSION_ID);
        expect(fetchSpy).toHaveBeenLastCalledWith(
            `/api/v1/sessions/${SESSION_ID}/branches`,
            expect.objectContaining({ headers: expect.any(Object) }),
        );

        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve([]),
        } as Response);
        await api.getMessages(SESSION_ID, WORKSPACE_ID);
        expect(fetchSpy).toHaveBeenLastCalledWith(
            `/api/v1/sessions/${SESSION_ID}/messages?branchId=${WORKSPACE_ID}`,
            expect.objectContaining({ headers: expect.any(Object) }),
        );
    });

    it("sends branch creation with an idempotency key", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    branchId: RUN_ID,
                    parentBranchId: WORKSPACE_ID,
                    forkPointMessageId: SESSION_ID,
                }),
        } as Response);

        await api.createSessionBranch(
            SESSION_ID,
            { sourceBranchId: WORKSPACE_ID, anchorMessageId: WORKSPACE_ID },
            "branch-create-key",
        );

        expect(fetchSpy).toHaveBeenCalledWith(
            `/api/v1/sessions/${SESSION_ID}/branches`,
            expect.objectContaining({
                method: "POST",
                headers: expect.objectContaining({ "Idempotency-Key": "branch-create-key" }),
                body: JSON.stringify({
                    sourceBranchId: WORKSPACE_ID,
                    anchorMessageId: WORKSPACE_ID,
                }),
            }),
        );
    });

    it("forks a session from a branch anchor with the required idempotency key", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    id: RUN_ID,
                    title: "Forked session",
                    workspaceId: WORKSPACE_ID,
                    archived: false,
                }),
        } as Response);

        const child = await api.forkSession(
            SESSION_ID,
            { sourceBranchId: WORKSPACE_ID, anchorMessageId: RUN_ID },
            "session-fork-key",
        );

        expect(fetchSpy).toHaveBeenCalledWith(
            `/api/v1/sessions/${SESSION_ID}/fork`,
            expect.objectContaining({
                method: "POST",
                headers: expect.objectContaining({ "Idempotency-Key": "session-fork-key" }),
                body: JSON.stringify({ sourceBranchId: WORKSPACE_ID, anchorMessageId: RUN_ID }),
            }),
        );
        expect(child).toMatchObject({
            id: RUN_ID,
            title: "Forked session",
            workspaceId: WORKSPACE_ID,
        });
    });
});

describe("api.decideChatApproval", () => {
    it("sends the structured decision body", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    status: "accepted",
                    requestId: APPROVAL_ID,
                    approved: true,
                    decision: "saved",
                    propagated: 2,
                    modeAtGrant: "manual",
                    rule: {
                        layer: "workspace",
                        actionClass: "write",
                        resource: "src/**",
                        effect: "allow",
                    },
                }),
        } as Response);

        const result = await api.decideChatApproval(APPROVAL_ID, {
            decision: "saved",
            layer: "workspace",
            rule: { resource: "src/**" },
        });

        expect(fetchSpy).toHaveBeenCalledWith(
            `/api/v1/chat/approvals/${APPROVAL_ID}/decision`,
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({
                    decision: "saved",
                    layer: "workspace",
                    rule: { resource: "src/**" },
                }),
            }),
        );
        expect(result.propagated).toBe(2);
        expect(result.modeAtGrant).toBe("manual");
        expect(result.rule?.resource).toBe("src/**");
    });

});

describe("api.getPendingApprovals", () => {
    it("returns endpoint-only session summaries", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve([
                    {
                        sessionId: SESSION_ID,
                        workspaceId: WORKSPACE_ID,
                        count: 2,
                        oldestRequestedAt: "2026-09-14T12:00:00Z",
                    },
                ]),
        } as Response);

        const result = await api.getPendingApprovals();

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/approvals/pending",
            expect.objectContaining({ headers: expect.any(Object) }),
        );
        expect(result).toEqual([
            {
                sessionId: SESSION_ID,
                workspaceId: WORKSPACE_ID,
                count: 2,
                oldestRequestedAt: "2026-09-14T12:00:00Z",
            },
        ]);
    });

    it("accepts explicit zero-count pending summaries as authoritative", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve([
                    {
                        sessionId: SESSION_ID,
                        workspaceId: WORKSPACE_ID,
                        count: 0,
                        oldestRequestedAt: "2026-09-14T12:00:00Z",
                    },
                ]),
        } as Response);

        await expect(api.getPendingApprovals()).resolves.toEqual([
            {
                sessionId: SESSION_ID,
                workspaceId: WORKSPACE_ID,
                count: 0,
                oldestRequestedAt: "2026-09-14T12:00:00Z",
            },
        ]);
    });

    it("aborts a stalled pending summary request after five seconds", async () => {
        vi.useFakeTimers();
        try {
            fetchSpy.mockImplementation(
                (_input, init) =>
                    new Promise((_resolve, reject) => {
                        init?.signal?.addEventListener(
                            "abort",
                            () => reject(new DOMException("Aborted", "AbortError")),
                            { once: true },
                        );
                    }),
            );

            const request = api.getPendingApprovals(),
                rejected = expect(request).rejects.toMatchObject({ name: "AbortError" });
            await vi.advanceTimersByTimeAsync(5000);

            await rejected;
        } finally {
            vi.useRealTimers();
        }
    });
});

describe("api policy mode", () => {
    it("reads a session mode with its server-derived rule count", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve({ sessionId: SESSION_ID, mode: "auto", sessionRules: 3 }),
        } as Response);

        const result = await api.getPolicyMode(SESSION_ID);

        expect(fetchSpy).toHaveBeenCalledWith(
            `/api/v1/policy/mode?sessionId=${SESSION_ID}`,
            expect.any(Object),
        );
        expect(result).toEqual({ sessionId: SESSION_ID, mode: "auto", sessionRules: 3 });
    });

    it("writes only the selected session mode", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({ sessionId: SESSION_ID, mode: "manual", scope: "session" }),
        } as Response);

        const result = await api.setPolicyMode(SESSION_ID, "manual");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/policy/mode",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({ sessionId: SESSION_ID, mode: "manual" }),
            }),
        );
        expect(result).toEqual({ sessionId: SESSION_ID, mode: "manual", scope: "session" });
    });

    it("rejects a POST response without the session scope marker", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve({ sessionId: SESSION_ID, mode: "manual" }),
        } as Response);

        await expect(api.setPolicyMode(SESSION_ID, "manual")).rejects.toThrow(
            "Invalid policy mode update response",
        );
    });
});

describe("api.getChatRunStatus approval recovery", () => {
    it("preserves the server-set ChatRun origin", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    runId: RUN_ID,
                    sessionId: SESSION_ID,
                    origin: "spawn",
                    status: "succeeded",
                    leaseExpired: false,
                    pendingApprovals: [],
                }),
        } as Response);

        await expect(api.getChatRunStatus(RUN_ID)).resolves.toMatchObject({ origin: "spawn" });
    });

    it("normalizes and preserves nested policy evidence", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    runId: RUN_ID,
                    sessionId: SESSION_ID,
                    origin: "user_submission",
                    status: "awaiting_approval",
                    leaseExpired: false,
                    pendingApprovals: [
                        {
                            requestId: APPROVAL_ID,
                            runId: RUN_ID,
                            sessionId: SESSION_ID,
                            tool: "write_file",
                            action: "write",
                            details: "/README.md",
                            argumentsHash:
                                "sha256:0000000000000000000000000000000000000000000000000000000000000000",
                            state: "pending",
                            replayed: true,
                            policy: {
                                effect: "ask",
                                sourceLayer: "workspace",
                                matchedRule: null,
                                reason: "No rule matched",
                                mode: null,
                                actionClass: "write",
                                shape: "interpreter",
                            },
                        },
                    ],
                }),
        } as Response);

        const result = await api.getChatRunStatus(RUN_ID);

        expect(result.pendingApprovals[0]?.policy).toEqual({
            effect: "ask",
            sourceLayer: "workspace",
            matchedRule: null,
            reason: "No rule matched",
            mode: null,
            actionClass: "write",
            shape: "interpreter",
        });
        expect(result.pendingApprovals[0]).toMatchObject({
            requestId: APPROVAL_ID,
            argumentsHash:
                "sha256:0000000000000000000000000000000000000000000000000000000000000000",
            state: "pending",
            replayed: true,
        });
    });

    it("preserves strict mode-at-grant evidence without replacing ask-time mode", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    runId: RUN_ID,
                    sessionId: SESSION_ID,
                    origin: "user_submission",
                    status: "awaiting_approval",
                    pendingApprovals: [
                        {
                            requestId: APPROVAL_ID,
                            runId: RUN_ID,
                            sessionId: SESSION_ID,
                            policy: {
                                effect: "ask",
                                sourceLayer: "workspace",
                                matchedRule: null,
                                reason: "No rule matched",
                                mode: "manual",
                                modeAtGrant: "manual",
                                actionClass: "write",
                                shape: "structured",
                            },
                        },
                    ],
                }),
        } as Response);
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    runId: RUN_ID_2,
                    sessionId: SESSION_ID,
                    origin: "user_submission",
                    status: "awaiting_approval",
                    pendingApprovals: [
                        {
                            requestId: APPROVAL_ID_2,
                            runId: RUN_ID_2,
                            sessionId: SESSION_ID,
                            argumentsHash: null,
                            state: "pending",
                            modeAtGrant: "auto",
                        },
                    ],
                }),
        } as Response);

        const nested = await api.getChatRunStatus(RUN_ID),
            topLevel = await api.getChatRunStatus(RUN_ID_2);

        expect(nested.pendingApprovals[0]?.policy).toMatchObject({
            mode: "manual",
            modeAtGrant: "manual",
        });
        expect(topLevel.pendingApprovals[0]?.modeAtGrant).toBe("auto");
        expect(
            normalizeApprovalRequest({
                requestId: APPROVAL_ID,
                sessionId: SESSION_ID,
                modeAtGrant: "future-mode",
            }),
        ).toBeNull();
    });

    it("does not invent omitted envelope metadata or copy details into policy", () => {
        const normalized = normalizeApprovalRequest({
            requestId: APPROVAL_ID_2,
            sessionId: SESSION_ID,
            policy: {
                effect: "ask",
                sourceLayer: "workspace",
                matchedRule: null,
                reason: "No rule matched",
                mode: "manual",
                modeAtGrant: null,
                actionClass: "write",
                shape: "structured",
                details: "must not be copied",
            },
        });

        expect(normalized).not.toHaveProperty("state");
        expect(normalized?.policy).toMatchObject({ modeAtGrant: null });
        expect(normalized?.policy).not.toHaveProperty("details");
    });

    it("passes through the durable origin and never invents one", () => {
        const relayed = normalizeApprovalRequest({
            requestId: APPROVAL_ID,
            sessionId: SESSION_ID,
            origin: "agent_relay",
        });
        expect(relayed?.origin).toBe("agent_relay");

        const legacy = normalizeApprovalRequest({
            requestId: APPROVAL_ID,
            sessionId: SESSION_ID,
            origin: null,
        });
        expect(legacy?.origin).toBeNull();

        const missing = normalizeApprovalRequest({ requestId: APPROVAL_ID, sessionId: SESSION_ID });
        expect(missing).not.toHaveProperty("origin");

        // Unknown values are dropped without rejecting the whole request (display-only field).
        const unknown = normalizeApprovalRequest({
            requestId: APPROVAL_ID,
            sessionId: SESSION_ID,
            origin: "future-origin",
        });
        expect(unknown?.requestId).toBe(APPROVAL_ID);
        expect(unknown).not.toHaveProperty("origin");
    });
});

describe("api.getHealth", () => {
    it("sends GET to /api/v1/health and returns status", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve({ status: "UP" }),
        } as Response);

        const result = await api.getHealth();

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/health",
            expect.objectContaining({ headers: expect.any(Object) }),
        );
        expect(result.status).toBe("UP");
    });
});

const RULE_ID = "77777777-7777-4777-8777-777777777777",
    FACE_ID = "88888888-8888-4888-8888-888888888888";

describe("api policy admin (PLAN-0328)", () => {
    it("lists policy domains with the effective layer and rule counts", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve([
                    {
                        actionClass: "exec",
                        effectiveLayer: "workspace",
                        configuredLayers: ["user", "workspace"],
                        ruleCounts: { user: 1, workspace: 2 },
                    },
                    {
                        actionClass: "read",
                        effectiveLayer: "builtin",
                        configuredLayers: [],
                        ruleCounts: {},
                    },
                ]),
        } as Response);

        const domains = await api.listPolicyDomains();

        expect(fetchSpy).toHaveBeenCalledWith("/api/v1/policy/domains", expect.any(Object));
        expect(domains[0]).toEqual({
            actionClass: "exec",
            effectiveLayer: "workspace",
            configuredLayers: ["user", "workspace"],
            ruleCounts: { user: 1, workspace: 2 },
        });
        expect(domains[1]?.effectiveLayer).toBe("builtin");
    });

    it("rejects a malformed domains payload instead of inventing defaults", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve([
                    {
                        actionClass: "exec",
                        effectiveLayer: "unknown-layer",
                        configuredLayers: [],
                        ruleCounts: {},
                    },
                ]),
        } as Response);

        await expect(api.listPolicyDomains()).rejects.toThrow("Invalid policy domains response");
    });

    it("lists rules for one layer and preserves effective plus conflict fields", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve([
                    {
                        id: RULE_ID,
                        layer: "workspace",
                        ownerId: WORKSPACE_ID,
                        actionClass: "exec",
                        resource: "pnpm *",
                        effect: "allow",
                        priority: 5,
                        locked: false,
                        effective: true,
                        conflict: '该 allow 不会生效：存在更具体的 deny "pnpm test *"',
                    },
                ]),
        } as Response);

        const rules = await api.listPolicyRules("workspace");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/policy/rules?layer=workspace",
            expect.any(Object),
        );
        expect(rules[0]).toMatchObject({
            id: RULE_ID,
            effective: true,
            locked: false,
            priority: 5,
        });
        expect(rules[0]?.conflict).toContain("allow");
    });

    it("creates a rule with the full layer-scoped draft body", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    id: RULE_ID,
                    layer: "user",
                    ownerId: null,
                    actionClass: "exec",
                    resource: "pnpm *",
                    effect: "ask",
                    priority: 3,
                    locked: true,
                    effective: false,
                    conflict: null,
                }),
        } as Response);

        const created = await api.createPolicyRule({
            layer: "user",
            actionClass: "exec",
            resource: "pnpm *",
            effect: "ask",
            priority: 3,
            locked: true,
        });

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/policy/rules",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({
                    layer: "user",
                    actionClass: "exec",
                    resource: "pnpm *",
                    effect: "ask",
                    priority: 3,
                    locked: true,
                }),
            }),
        );
        expect(created.locked).toBe(true);
        expect(created.conflict).toBeNull();
    });

    it("deletes a rule scoped by layer", async () => {
        fetchSpy.mockResolvedValueOnce({ ok: true, status: 204 } as Response);

        await api.deletePolicyRule(RULE_ID, "workspace");

        expect(fetchSpy).toHaveBeenCalledWith(
            `/api/v1/policy/rules/${RULE_ID}?layer=workspace`,
            expect.objectContaining({ method: "DELETE" }),
        );
    });

    it("lists only conflict-carrying rules for a layer", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve([
                    {
                        id: RULE_ID,
                        layer: "user",
                        ownerId: null,
                        actionClass: "exec",
                        resource: "pnpm *",
                        effect: "allow",
                        priority: 0,
                        locked: false,
                        effective: false,
                        conflict: "shadowed by deny",
                    },
                ]),
        } as Response);

        const conflicts = await api.listPolicyRuleConflicts("user");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/policy/rules/conflicts?layer=user",
            expect.any(Object),
        );
        expect(conflicts).toHaveLength(1);
        expect(conflicts[0]?.conflict).toBe("shadowed by deny");
    });

    it("lists tool faces including builtin rows with nullable id and owner", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve([
                    {
                        id: null,
                        scope: "builtin",
                        ownerId: null,
                        tool: "read_file",
                        actionClass: "read",
                        shape: "structured",
                    },
                    {
                        id: FACE_ID,
                        scope: "workspace",
                        ownerId: WORKSPACE_ID,
                        tool: "mcp_tool",
                        actionClass: "unclassified",
                        shape: "opaque",
                    },
                ]),
        } as Response);

        const faces = await api.listPolicyToolFaces("workspace");

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/policy/tool-faces?scope=workspace",
            expect.any(Object),
        );
        expect(faces[0]).toEqual({
            id: null,
            scope: "builtin",
            ownerId: null,
            tool: "read_file",
            actionClass: "read",
            shape: "structured",
        });
        expect(faces[1]).toMatchObject({
            id: FACE_ID,
            ownerId: WORKSPACE_ID,
            actionClass: "unclassified",
        });
    });

    it("upserts a tool-face classification for the requested scope", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    id: FACE_ID,
                    scope: "workspace",
                    ownerId: WORKSPACE_ID,
                    tool: "mcp_tool",
                    actionClass: "exec",
                    shape: "interpreter",
                }),
        } as Response);

        const face = await api.upsertPolicyToolFace({
            scope: "workspace",
            tool: "mcp_tool",
            actionClass: "exec",
            shape: "interpreter",
        });

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/policy/tool-faces",
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({
                    scope: "workspace",
                    tool: "mcp_tool",
                    actionClass: "exec",
                    shape: "interpreter",
                }),
            }),
        );
        expect(face.actionClass).toBe("exec");
    });

    it("rejects a malformed rule row instead of guessing missing evidence", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve([
                    {
                        id: RULE_ID,
                        layer: "workspace",
                        ownerId: null,
                        actionClass: "exec",
                        resource: "pnpm *",
                        effect: "allow",
                        priority: 0,
                        locked: false,
                    },
                ]),
        } as Response);

        await expect(api.listPolicyRules("workspace")).rejects.toThrow(
            "Invalid policy rules response",
        );
    });
});

// Exact shape produced by CP SafePolicySummary. An auto verdict is
// `effect: 'allow'` with a non-null allowedBy; the ask rule it upgraded stays in matchedRule.
// `reused` is the T1.7 annotation and is nullable (null = reuse not applicable; V19 snapshots
// omit the key entirely).
const OPERATION_POLICY = {
    effect: "allow",
    sourceLayer: "builtin",
    matchedRule: '{ write, "*", ask }',
    reason: "requires approval for domain write",
    mode: "auto",
    allowedBy: "auto@session",
    actionClass: "write",
    shape: "structured",
    reused: null,
};

describe("normalizeSafePolicySummary", () => {
    it("returns undefined for absent or non-object projections", () => {
        expect(normalizeSafePolicySummary(undefined)).toBeUndefined();
        expect(normalizeSafePolicySummary(null)).toBeUndefined();
        expect(normalizeSafePolicySummary("ask")).toBeUndefined();
        expect(normalizeSafePolicySummary([])).toBeUndefined();
    });

    it("accepts the exact projection and ignores unknown keys", () => {
        expect(normalizeSafePolicySummary({ ...OPERATION_POLICY, extra: "ignored" })).toEqual(
            OPERATION_POLICY,
        );
    });

    it("rejects uppercase or unknown enums, blank required text and non-string nullable fields", () => {
        expect(
            normalizeSafePolicySummary({ ...OPERATION_POLICY, effect: "ALLOW" }),
        ).toBeUndefined();
        expect(
            normalizeSafePolicySummary({ ...OPERATION_POLICY, sourceLayer: "cloud" }),
        ).toBeUndefined();
        expect(normalizeSafePolicySummary({ ...OPERATION_POLICY, shape: "magic" })).toBeUndefined();
        expect(
            normalizeSafePolicySummary({ ...OPERATION_POLICY, mode: "future-mode" }),
        ).toBeUndefined();
        expect(normalizeSafePolicySummary({ ...OPERATION_POLICY, reason: "" })).toBeUndefined();
        expect(
            normalizeSafePolicySummary({ ...OPERATION_POLICY, actionClass: "" }),
        ).toBeUndefined();
        expect(
            normalizeSafePolicySummary({ ...OPERATION_POLICY, matchedRule: 42 }),
        ).toBeUndefined();
        expect(
            normalizeSafePolicySummary({ ...OPERATION_POLICY, allowedBy: false }),
        ).toBeUndefined();
    });

    it("rejects projections that omit nullable keys instead of fabricating defaults", () => {
        const withoutNullables: Record<string, unknown> = { ...OPERATION_POLICY };
        delete withoutNullables.matchedRule;
        delete withoutNullables.mode;
        delete withoutNullables.allowedBy;
        expect(normalizeSafePolicySummary(withoutNullables)).toBeUndefined();
    });

    it("keeps the optional nullable reused annotation and never invents it", () => {
        expect(normalizeSafePolicySummary({ ...OPERATION_POLICY, reused: true })?.reused).toBe(
            true,
        );
        expect(
            normalizeSafePolicySummary({ ...OPERATION_POLICY, reused: null })?.reused,
        ).toBeNull();

        // V19 snapshots predate `reused`: the key stays absent instead of becoming `false`.
        const legacySnapshot: Record<string, unknown> = { ...OPERATION_POLICY };
        delete legacySnapshot.reused;
        const legacy = normalizeSafePolicySummary(legacySnapshot);
        expect(legacy).toEqual(legacySnapshot);
        expect(legacy).not.toHaveProperty("reused");
    });

    it("rejects a non-boolean reused value instead of guessing the annotation", () => {
        expect(normalizeSafePolicySummary({ ...OPERATION_POLICY, reused: "yes" })).toBeUndefined();
        expect(normalizeSafePolicySummary({ ...OPERATION_POLICY, reused: 1 })).toBeUndefined();
    });
});

describe("api.startWorkspaceJob (PLAN-0390)", () => {
    it("sends the start body with the Idempotency-Key and workspace headers", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            status: 202,
            json: () =>
                Promise.resolve({
                    jobId: "job-1",
                    runtimeJobId: null,
                    workspaceId: WORKSPACE_ID,
                    scope: "session",
                    status: "pending",
                }),
        } as Response);

        const result = await api.startWorkspaceJob(
            WORKSPACE_ID,
            { command: "echo", args: ["hi"], scope: "session" },
            "idem-key-123",
        );

        expect(fetchSpy).toHaveBeenCalledWith(
            `/api/v1/workspaces/${WORKSPACE_ID}/jobs`,
            expect.objectContaining({
                method: "POST",
                body: JSON.stringify({ command: "echo", args: ["hi"], scope: "session" }),
                headers: expect.objectContaining({
                    "Idempotency-Key": "idem-key-123",
                    "X-Workspace-Id": WORKSPACE_ID,
                }),
            }),
        );
        expect(result.status).toBe("pending");
    });

    it("returns the replayed projection on an idempotent 200", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            status: 200,
            json: () =>
                Promise.resolve({
                    jobId: "job-existing",
                    runtimeJobId: "runtime-existing",
                    workspaceId: WORKSPACE_ID,
                    scope: "session",
                    status: "running",
                }),
        } as Response);

        const result = await api.startWorkspaceJob(
            WORKSPACE_ID,
            { command: "echo", args: [] },
            "idem-key-123",
        );

        // The domain Job ID is canonical; the Runtime handle is separate.
        expect(result.jobId).toBe("job-existing");
        expect(result.status).toBe("running");
    });

    it.each([
        ["windows-host", "host-job-1"],
        ["windows-mxc", "mxc-job-1"],
    ] as const)(
        "returns a successful %s Job projection without backend fallback",
        async (backendKind, jobId) => {
            fetchSpy.mockResolvedValueOnce({
                ok: true,
                status: 202,
                json: () =>
                    Promise.resolve({
                        jobId,
                        runtimeJobId: `${backendKind}-runtime`,
                        workspaceId: WORKSPACE_ID,
                        scope: "workspace",
                        status: "pending",
                        backendKind,
                        executionMode: backendKind,
                    }),
            } as Response);

            const result = await api.startWorkspaceJob(
                WORKSPACE_ID,
                { command: "node", args: ["-e", "process.exit(0)"], scope: "workspace" },
                `${backendKind}-idempotency-key`,
            );

            expect(result.backendKind).toBe(backendKind);
            expect(result.jobId).toBe(jobId);
            expect(fetchSpy).toHaveBeenCalledTimes(1);
        },
    );

    it("surfaces a 501 launch-pending Problem Details response and does not retry or fallback", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: false,
            status: 501,
            headers: new Headers({ "X-Request-Id": "req-launch-pending" }),
            json: () =>
                Promise.resolve({
                    type: "https://xihe.dev/problems/job-backend-launch-pending",
                    title: "Job launcher unavailable",
                    status: 501,
                    code: "JOB_BACKEND_LAUNCH_PENDING",
                    detail: "windows-host launcher is not enabled",
                    requestId: "req-launch-pending",
                }),
        } as Response);

        await expect(
            api.startWorkspaceJob(
                WORKSPACE_ID,
                { command: "node", args: [] },
                "host-idempotency-key",
            ),
        ).rejects.toMatchObject({
            problem: {
                status: 501,
                code: "JOB_BACKEND_LAUNCH_PENDING",
                requestId: "req-launch-pending",
                detail: "windows-host launcher is not enabled",
            },
        });
        expect(fetchSpy).toHaveBeenCalledTimes(1);
    });
});

describe("workspaceJobErrorReason", () => {
    function apiError(status: number, code: string, detail?: string) {
        return new ApiError({ status, code, detail, requestId: "req-1" });
    }

    it("maps the stable Job start codes to human-readable reasons", () => {
        const launchPending = workspaceJobErrorReason(
            apiError(501, "JOB_BACKEND_LAUNCH_PENDING", "no launcher"),
        );
        expect(launchPending).toContain("启动器");
        expect(launchPending).not.toContain("JOB_BACKEND_LAUNCH_PENDING");

        const conflict = workspaceJobErrorReason(
            apiError(409, "JOB_IDEMPOTENCY_CONFLICT", "conflict"),
        );
        expect(conflict).toContain("幂等键冲突");
        expect(conflict).not.toContain("JOB_IDEMPOTENCY_CONFLICT");

        expect(workspaceJobErrorReason(apiError(400, "IDEMPOTENCY_KEY_REQUIRED"))).toContain(
            "Idempotency-Key",
        );
        expect(workspaceJobErrorReason(apiError(404, "WORKSPACE_NOT_FOUND"))).toContain("工作区");
        expect(workspaceJobErrorReason(apiError(502, "RUNTIME_UNAVAILABLE"))).toContain("Runtime");
        expect(workspaceJobErrorReason(apiError(422, "PATH_OUT_OF_SCOPE"))).toContain(
            "超出工作区范围",
        );
        expect(workspaceJobErrorReason(apiError(503, "CAPABILITY_UNAVAILABLE"))).toContain(
            "能力当前不可用",
        );
        expect(workspaceJobErrorReason(apiError(408, "PROCESS_TIMEOUT"))).toContain("进程执行超时");
        expect(workspaceJobErrorReason(apiError(499, "PROCESS_CANCELLED"))).toContain("进程已取消");
        expect(workspaceJobErrorReason(apiError(500, "UNMAPPED_ERROR"))).toContain(
            "未映射具体错误",
        );
    });

    it("falls back to the server detail for unknown codes and to the message otherwise", () => {
        expect(workspaceJobErrorReason(apiError(500, "SOMETHING_ELSE", "boom"))).toBe("boom");
        expect(workspaceJobErrorReason(new Error("network down"))).toBe("network down");
    });
});

describe("api.getRunTrace (PLAN-0509)", () => {
    it("requests an opaque cursor page and strips fields outside the safe DTO", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    runId: RUN_ID,
                    asOf: "2026-10-15T10:00:00Z",
                    completeness: "partial",
                    provenance: {
                        status: "complete",
                        providerConnectionId: "11111111-1111-4111-8111-111111111111",
                        connectionRevision: 4,
                        apiTypeId: "openai-chat-completions",
                        apiTypeVersion: 2,
                        contextTemplateLayer: "workspace",
                        contextTemplateId: "22222222-2222-4222-8222-222222222222",
                        contextTemplateVersion: 3,
                        templateBody: "TEMPLATE_BODY_SECRET",
                    },
                    sources: [{ source: "context_event", status: "complete" }],
                    events: [
                        {
                            eventId: "context_event:evt-1",
                            occurredAt: "2026-10-15T09:00:00.000000001Z",
                            source: "context_event",
                            kind: "agent.tool",
                            status: "started",
                            durationMs: null,
                            toolName: "workspace.read_file",
                            providerId: "provider/openai-compatible",
                            modelId: "vendor/model-v1",
                            errorCode: null,
                            usage: null,
                            references: {
                                toolCallId: "call-1",
                                privatePayload: "PRIVATE_REFERENCE_SECRET",
                            },
                            arguments: "ARGUMENT_SECRET",
                            result: "RESULT_SECRET",
                            prompt: "PROMPT_SECRET",
                            body: "BODY_SECRET",
                        },
                    ],
                    nextCursor: null,
                    internalDebug: "DEBUG_SECRET",
                }),
        } as Response);

        const response = await api.getRunTrace(RUN_ID, { cursor: "opaque/cursor+one", limit: 100 });

        expect(fetchSpy).toHaveBeenCalledWith(
            `/api/v1/chat/runs/${RUN_ID}/trace?cursor=opaque%2Fcursor%2Bone&limit=100`,
            expect.any(Object),
        );
        expect(response.events).toHaveLength(1);
        expect(response.events[0]?.references).toEqual({ toolCallId: "call-1" });
        expect(response.events[0]?.providerId).toBe("provider/openai-compatible");
        expect(response.events[0]?.modelId).toBe("vendor/model-v1");
        expect(response.provenance).toEqual({
            status: "complete",
            providerConnectionId: "11111111-1111-4111-8111-111111111111",
            connectionRevision: 4,
            apiTypeId: "openai-chat-completions",
            apiTypeVersion: 2,
            contextTemplateLayer: "workspace",
            contextTemplateId: "22222222-2222-4222-8222-222222222222",
            contextTemplateVersion: 3,
        });
        expect(response.events[0]).not.toHaveProperty("arguments");
        expect(response.events[0]).not.toHaveProperty("result");
        expect(response.events[0]).not.toHaveProperty("prompt");
        expect(response).not.toHaveProperty("internalDebug");
        expect(JSON.stringify(response)).not.toContain("SECRET");
    });

    it("normalizes prompt admission as a separate content-free input event", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    runId: RUN_ID,
                    asOf: "2026-10-15T10:00:00Z",
                    completeness: "complete",
                    provenance: {
                        status: "unknown",
                        providerConnectionId: null,
                        connectionRevision: null,
                        apiTypeId: null,
                        apiTypeVersion: null,
                        contextTemplateLayer: null,
                        contextTemplateId: null,
                        contextTemplateVersion: null,
                    },
                    sources: [{ source: "context_event", status: "complete" }],
                    events: [
                        {
                            eventId: "context_event:77777777-7777-4777-8777-777777777777",
                            occurredAt: "2026-10-15T09:00:00Z",
                            source: "context_event",
                            kind: "input.admitted",
                            status: "admitted",
                            durationMs: null,
                            toolName: null,
                            providerId: null,
                            modelId: null,
                            errorCode: null,
                            usage: null,
                            references: {
                                contextEventId: "77777777-7777-4777-8777-777777777777",
                            },
                            message: { content: "PROMPT_BODY_SECRET" },
                        },
                    ],
                    nextCursor: null,
                }),
        } as Response);

        const response = await api.getRunTrace(RUN_ID);

        expect(response.events[0]).toMatchObject({ kind: "input.admitted", status: "admitted" });
        expect(response.events[0]?.references).toEqual({
            contextEventId: "77777777-7777-4777-8777-777777777777",
        });
        expect(JSON.stringify(response)).not.toContain("PROMPT_BODY_SECRET");
    });

    it("rejects an unrecognized normalized event status", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    runId: RUN_ID,
                    asOf: "2026-10-15T10:00:00Z",
                    completeness: "complete",
                    provenance: {
                        status: "unknown",
                        providerConnectionId: null,
                        connectionRevision: null,
                        apiTypeId: null,
                        apiTypeVersion: null,
                        contextTemplateLayer: null,
                        contextTemplateId: null,
                        contextTemplateVersion: null,
                    },
                    sources: [],
                    events: [
                        {
                            eventId: "context_event:evt-1",
                            occurredAt: "2026-10-15T09:00:00Z",
                            source: "context_event",
                            kind: "agent.tool",
                            status: "success-ish",
                        },
                    ],
                    nextCursor: null,
                }),
        } as Response);

        await expect(api.getRunTrace(RUN_ID)).rejects.toThrow("Invalid run trace status");
    });

    it("rejects input admission events with invalid source, references, or omitted null fields", async () => {
        const baseResponse = (event: Record<string, unknown>) => ({
            runId: RUN_ID,
            asOf: "2026-10-15T10:00:00Z",
            completeness: "complete",
            provenance: {
                status: "unknown",
                providerConnectionId: null,
                connectionRevision: null,
                apiTypeId: null,
                apiTypeVersion: null,
                contextTemplateLayer: null,
                contextTemplateId: null,
                contextTemplateVersion: null,
            },
            sources: [],
            events: [event],
            nextCursor: null,
        });
        const validAdmission = {
            eventId: "context_event:77777777-7777-4777-8777-777777777777",
            occurredAt: "2026-10-15T09:00:00Z",
            source: "context_event",
            kind: "input.admitted",
            status: "admitted",
            durationMs: null,
            toolName: null,
            providerId: null,
            modelId: null,
            errorCode: null,
            usage: null,
            references: { contextEventId: "77777777-7777-4777-8777-777777777777" },
        };
        const missingNullField: Record<string, unknown> = { ...validAdmission };
        delete missingNullField.usage;
        for (const event of [
            { ...validAdmission, source: "provider_attempt" },
            { ...validAdmission, eventId: "context_event:evt-1" },
            {
                ...validAdmission,
                references: { ...validAdmission.references, attemptId: "attempt-1" },
            },
            missingNullField,
        ]) {
            fetchSpy.mockResolvedValueOnce({
                ok: true,
                json: () => Promise.resolve(baseResponse(event)),
            } as Response);
            await expect(api.getRunTrace(RUN_ID)).rejects.toThrow("Invalid input admission event");
        }
    });

    it("bounds provider/model IDs and keeps only non-negative integer measurements", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    runId: RUN_ID,
                    asOf: "2026-10-15T10:00:00Z",
                    completeness: "complete",
                    provenance: {
                        status: "unknown",
                        providerConnectionId: null,
                        connectionRevision: null,
                        apiTypeId: null,
                        apiTypeVersion: null,
                        contextTemplateLayer: null,
                        contextTemplateId: null,
                        contextTemplateVersion: null,
                    },
                    sources: [],
                    events: [
                        {
                            eventId: "attempt-1",
                            occurredAt: "2026-10-15T09:00:00Z",
                            source: "provider_attempt",
                            kind: "provider.attempt",
                            status: "succeeded",
                            durationMs: 1.5,
                            providerId: "provider name with spaces",
                            modelId: "m".repeat(129),
                            usage: {
                                inputTokens: 1.5,
                                outputTokens: -1,
                                totalTokens: 12,
                            },
                        },
                    ],
                    nextCursor: null,
                }),
        } as Response);

        const response = await api.getRunTrace(RUN_ID);

        expect(response.events[0]).toMatchObject({
            durationMs: null,
            providerId: null,
            modelId: null,
            usage: { inputTokens: null, outputTokens: null, totalTokens: 12 },
        });
    });

    it("rejects an oversized next cursor", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    runId: RUN_ID,
                    asOf: "2026-10-15T10:00:00Z",
                    completeness: "complete",
                    provenance: {
                        status: "unknown",
                        providerConnectionId: null,
                        connectionRevision: null,
                        apiTypeId: null,
                        apiTypeVersion: null,
                        contextTemplateLayer: null,
                        contextTemplateId: null,
                        contextTemplateVersion: null,
                    },
                    sources: [],
                    events: [],
                    nextCursor: "c".repeat(1025),
                }),
        } as Response);

        await expect(api.getRunTrace(RUN_ID)).rejects.toThrow("Invalid run trace response");
    });
});

describe("api audit entries (PLAN-0466 T2.1)", () => {
    it("lists audit entries with the type/status/paging query", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    entries: [
                        {
                            type: "chat_run",
                            id: "77777777-7777-4777-8777-777777777777",
                            status: "succeeded",
                            createdAt: "2026-10-07T12:00:00Z",
                        },
                    ],
                    page: 1,
                    size: 20,
                    totalElements: 3,
                    totalPages: 1,
                }),
        } as Response);

        const page = await api.listAuditEntries({
            type: "chat_run",
            status: "failed",
            page: 1,
            size: 20,
        });

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/audit/entries?type=chat_run&status=failed&page=1&size=20",
            expect.any(Object),
        );
        expect(page.entries).toHaveLength(1);
        expect(page.page).toBe(1);
        expect(page.totalElements).toBe(3);
        expect(page.totalPages).toBe(1);
    });

    it("drops malformed audit entries instead of rendering them", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    entries: [
                        null,
                        "not-an-entry",
                        { status: "running" },
                        { type: "workspace_job", id: "job-1", status: "running" },
                    ],
                    page: 0,
                    size: 20,
                    totalElements: 4,
                    totalPages: 1,
                }),
        } as Response);

        const page = await api.listAuditEntries();

        expect(page.entries.map((auditEntry) => auditEntry.id)).toEqual(["job-1"]);
    });

    it("reads one audit entry from the typed detail route and normalizes its policy", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    entry: {
                        type: "mcp_invocation",
                        id: "88888888-8888-4888-8888-888888888888",
                        toolCallId: "call-auto-1",
                        status: "completed",
                        summary: "write_file",
                        policy: { ...OPERATION_POLICY, arguments: "raw" },
                    },
                    timeline: [null, { sequence: 1, eventType: "invocation.opened" }],
                    attempts: [null, { id: "attempt-1", stage: "cp_forward" }],
                }),
        } as Response);

        const detail = await api.getAuditEntry(
            "mcp_invocation",
            "88888888-8888-4888-8888-888888888888",
        );

        expect(fetchSpy).toHaveBeenCalledWith(
            "/api/v1/audit/entries/mcp_invocation/88888888-8888-4888-8888-888888888888",
            expect.any(Object),
        );
        expect(detail.entry.policy).toEqual(OPERATION_POLICY);
        expect(detail.timeline).toHaveLength(1);
        expect(detail.timeline[0]?.eventType).toBe("invocation.opened");
        expect(detail.attempts).toHaveLength(1);
        expect(detail.attempts[0]?.stage).toBe("cp_forward");
    });

    it("omits an unreadable policy instead of fabricating one", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    entry: {
                        type: "approval",
                        id: APPROVAL_ID,
                        status: "approved",
                        policy: { effect: "ask" },
                    },
                    timeline: [],
                    attempts: [],
                }),
        } as Response);

        const detail = await api.getAuditEntry("approval", APPROVAL_ID);

        expect(detail.entry.policy).toBeUndefined();
    });

    it("leaves a body without an entry untouched (lenient detail projection)", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve("not-an-object"),
        } as Response);

        const detail = await api.getAuditEntry("chat_run", RUN_ID);

        expect(detail).toBe("not-an-object");
    });
});

describe("workspace header (PLAN-0559)", () => {
    it("adds the tab workspace when no explicit header is given", () => {
        sessionStorage.setItem("xihe-workspace", JSON.stringify({ id: WORKSPACE_ID }));
        expect(apiAuthHeaders()["X-Workspace-Id"]).toBe(WORKSPACE_ID);
        expect(apiAuthHeaders({ "X-Workspace-Id": "explicit-workspace" })["X-Workspace-Id"]).toBe(
            "explicit-workspace",
        );
    });

    it("does not send the target workspace during a pending route transition", () => {
        // 当前已提交路由是 A；导航目标先把 tab 写成 B。
        writeActiveRouteWorkspaceId("ws-a");
        sessionStorage.setItem("xihe-workspace", JSON.stringify({ id: "ws-b" }));
        expect(apiAuthHeaders()["X-Workspace-Id"]).toBe("ws-a");
    });

    it("lists workspaces after login without inheriting a stale tab workspace while explicit reads keep the header", async () => {
        const staleWorkspaceId = "71a824cc-ef00-4158-8751-4788a9ff8616";
        const freshWorkspaceId = "41c2e6fd-0a19-4559-a3bc-1907ee2bb263";
        sessionStorage.setItem("xihe-workspace", JSON.stringify({ id: staleWorkspaceId }));
        fetchSpy
            .mockResolvedValueOnce({
                ok: true,
                status: 200,
                json: () =>
                    Promise.resolve({
                        accessToken: "fresh-token",
                        user: { id: "user-1", email: "admin@xihe.local" },
                    }),
            } as Response)
            .mockResolvedValueOnce({
                ok: true,
                status: 200,
                json: () =>
                    Promise.resolve([
                        { id: freshWorkspaceId, name: "Default workspace" },
                    ]),
            } as Response)
            .mockResolvedValueOnce({
                ok: true,
                status: 200,
                json: () =>
                    Promise.resolve({ id: freshWorkspaceId, name: "Default workspace" }),
            } as Response);

        await api.login("admin@xihe.local", TEST_PASSWORD);
        const workspaces = await api.listWorkspaces();
        await api.getWorkspace(freshWorkspaceId);

        const workspaceListInit = fetchSpy.mock.calls[1]?.[1] as RequestInit;
        const workspaceReadInit = fetchSpy.mock.calls[2]?.[1] as RequestInit;
        expect(fetchSpy.mock.calls[1]?.[0]).toBe("/api/v1/workspaces");
        expect(workspaces.map(({ id }) => id)).toEqual([freshWorkspaceId]);
        expect((workspaceListInit.headers as Record<string, string>)["X-Workspace-Id"]).toBeUndefined();
        expect((workspaceReadInit.headers as Record<string, string>)["X-Workspace-Id"]).toBe(
            freshWorkspaceId,
        );
    });

    it("sends the tab workspace on refresh and keeps the tab key", async () => {
        sessionStorage.setItem("xihe-workspace", JSON.stringify({ id: WORKSPACE_ID }));
        localStorage.setItem("xihe-token", "stale-token");
        localStorage.setItem("xihe-refresh-token", "valid-refresh");
        fetchSpy
            .mockResolvedValueOnce({
                ok: false,
                status: 401,
                json: () => Promise.resolve({}),
            } as Response)
            .mockResolvedValueOnce({
                ok: true,
                status: 200,
                json: () =>
                    Promise.resolve({ accessToken: "new-access", refreshToken: "new-refresh" }),
            } as Response)
            .mockResolvedValueOnce({
                ok: true,
                status: 200,
                json: () => Promise.resolve({ sessions: [] }),
            } as Response);

        await api.getSessions();

        const refreshCall = fetchSpy.mock.calls.find(([path]) => path === "/api/v1/auth/refresh");
        const refreshHeaders = (refreshCall as unknown[])[1] as RequestInit;
        expect((refreshHeaders.headers as Record<string, string>)["X-Workspace-Id"]).toBe(
            WORKSPACE_ID,
        );
        expect(JSON.parse(sessionStorage.getItem("xihe-workspace") ?? "{}").id).toBe(WORKSPACE_ID);
        expect(localStorage.getItem("xihe-workspace")).toBeNull();
    });
});

describe("agent principal creation", () => {
    function createdResponse(): Response {
        return {
            ok: true,
            json: () =>
                Promise.resolve({
                    principalId: "principal-own",
                    templateId: null,
                    templateName: null,
                    createdAt: "2026-11-10T00:00:00Z",
                    origin: "USER",
                }),
        } as Response;
    }

    function lastCall(): unknown[] {
        return fetchSpy.mock.calls[fetchSpy.mock.calls.length - 1] as unknown[];
    }

    function headersOf(call: unknown[]): Record<string, string> {
        return ((call[1] as RequestInit).headers ?? {}) as Record<string, string>;
    }

    it("createAgentPrincipal is the only creation helper and keeps the tab workspace", async () => {
        sessionStorage.setItem("xihe-workspace", JSON.stringify({ id: WORKSPACE_ID }));
        fetchSpy.mockResolvedValueOnce(createdResponse());

        await api.createAgentPrincipal({ name: "WorkspaceAgent" });

        // 工作区面依赖自动注入走到 MANAGE_WORKSPACE_AGENTS 门；这条锁住"没被顺手改掉"。
        expect(headersOf(lastCall())["X-Workspace-Id"]).toBe(WORKSPACE_ID);
    });

    it("never puts workspaceId in the create body (R4 / G3=(b))", async () => {
        sessionStorage.setItem("xihe-workspace", JSON.stringify({ id: WORKSPACE_ID }));
        fetchSpy.mockResolvedValueOnce(createdResponse());

        await api.createAgentPrincipal({ name: "MyAgent" });

        const body = JSON.parse(String((lastCall()[1] as RequestInit).body)) as Record<
            string,
            unknown
        >;
        expect(body).toEqual({ name: "MyAgent" });
        expect(Object.keys(body)).not.toContain("workspaceId");
    });

    it("listMyAgentPrincipals asks for the personal view (no workspaceId query) and maps the row", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    principals: [
                        {
                            principalId: "principal-own",
                            name: "MyAgent",
                            templateId: "tpl-1",
                            templateName: "Research",
                            createdAt: "2026-11-10T00:00:00Z",
                            disabledAt: null,
                            origin: "USER",
                            defaultModelProvider: "openai",
                            defaultModelName: "gpt-4o",
                        },
                    ],
                }),
        } as Response);

        const rows = await api.listMyAgentPrincipals();

        // R3：个人视图靠"没有 workspaceId 参数"选择，不是靠 header。
        expect(lastCall()[0]).toBe("/api/v1/agent-principals");
        // task-191：行解析不再丢文档字段（丢失的后果是详情抽屉把「有订阅/有预算」画成未设置）。
        // wire 缺席 ⇒ 各文档字段解析为 null；origin 是契约必填且只接受两个枚举值。
        expect(rows).toEqual([
            {
                principalId: "principal-own",
                name: "MyAgent",
                templateId: "tpl-1",
                templateName: "Research",
                createdAt: "2026-11-10T00:00:00Z",
                disabled: false,
                defaultModelProvider: "openai",
                defaultModelName: "gpt-4o",
                allowedModels: null,
                hooks: null,
                contextPolicy: null,
                delegationPolicy: null,
                systemPrompt: null,
                origin: "USER",
            },
        ]);
    });

    it("task-191: listMyAgentPrincipals 保留文档字段，origin 必填且畸形值 fail-closed", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    principals: [
                        {
                            principalId: "p-docs",
                            name: "DocAgent",
                            templateId: null,
                            templateName: null,
                            createdAt: "2026-11-10T00:00:00Z",
                            disabledAt: "2026-11-10T01:00:00Z",
                            defaultModelProvider: null,
                            defaultModelName: null,
                            hooks: { advisors: [{ kind: "guard", on: ["approval.ask"] }] },
                            contextPolicy: { memory: { enabled: true, types: ["fact"] } },
                            delegationPolicy: { maxCount: 2, maxDepth: 1 },
                            allowedModels: [{ provider: "openai", model: "gpt-4o" }],
                            origin: "SYSTEM_PRESET",
                        },
                        {
                            principalId: "p-bad",
                            name: "BadAgent",
                            createdAt: "2026-11-10T00:00:00Z",
                            // 非对象/非数组的畸形文档降级；未知 origin 让整行 fail-closed。
                            hooks: ["nope"],
                            contextPolicy: "nope",
                            delegationPolicy: 3,
                            allowedModels: { provider: "x" },
                            origin: "WHATEVER",
                        },
                    ],
                }),
        } as Response);

        const rows = await api.listMyAgentPrincipals();

        expect(rows[0]).toMatchObject({
            principalId: "p-docs",
            disabled: true,
            hooks: { advisors: [{ kind: "guard", on: ["approval.ask"] }] },
            contextPolicy: { memory: { enabled: true, types: ["fact"] } },
            delegationPolicy: { maxCount: 2, maxDepth: 1 },
            allowedModels: [{ provider: "openai", model: "gpt-4o" }],
            systemPrompt: null,
            origin: "SYSTEM_PRESET",
        });
        expect(rows).toHaveLength(1);
    });

    it("task-191: updateAgentPrincipal 只发传入的键（absent=不触碰、显式 null=清空）", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    principalId: "p-1",
                    defaultModelProvider: null,
                    defaultModelName: null,
                    allowedModels: null,
                    hooks: null,
                    contextPolicy: null,
                    delegationPolicy: null,
                    systemPrompt: null,
                }),
        } as Response);

        await api.updateAgentPrincipal("p-1", {
            defaultModelName: "claude-x",
            allowedModels: null,
            systemPrompt: "You are a reviewer.",
        });

        expect(lastCall()[0]).toBe("/api/v1/agent-principals/p-1");
        expect((lastCall()[1] as RequestInit).method).toBe("PATCH");
        const body = JSON.parse(String((lastCall()[1] as RequestInit).body)) as Record<
            string,
            unknown
        >;
        // 未传的键必须不出现：PATCH 是 absent=保留存量，多发一个键就会覆盖别的分区。
        expect(Object.keys(body).sort()).toEqual([
            "allowedModels",
            "defaultModelName",
            "systemPrompt",
        ]);
        expect(body.allowedModels).toBeNull();
        expect(body.systemPrompt).toBe("You are a reviewer.");
    });
});

// PLAN-0622 D14：429 的 `resourceKind` / `retryAfterSeconds` 是**契约字段**，必须穿过
// ApiError 传到 UI；否则 MessageItem 只能落到兜底文案「资源」，用户不知道是连接还是模型不够。
describe("apiErrorFromResponse Resource Governor fields (PLAN-0622)", () => {
    function mock429(body: Record<string, unknown>, headers: Record<string, string> = {}) {
        fetchSpy.mockResolvedValueOnce({
            ok: false,
            status: 429,
            headers: { get: (name: string) => headers[name.toLowerCase()] ?? null },
            json: () => Promise.resolve(body),
        } as unknown as Response);
    }

    async function thrown(): Promise<ApiError> {
        try {
            await api.getWorkspaceAgents(WORKSPACE_ID);
        } catch (cause) {
            if (cause instanceof ApiError) return cause;
            throw cause;
        }
        throw new Error("expected the request to reject");
    }

    it("carries resourceKind and retryAfterSeconds from the problem body", async () => {
        mock429({
            type: "https://xihe.dev/problems/resource-exhausted",
            title: "Too Many Requests",
            status: 429,
            code: "RESOURCE_EXHAUSTED",
            detail: "connection concurrency limit reached",
            resourceKind: "CONNECTION",
            retryAfterSeconds: 2,
            scope: WORKSPACE_ID,
        });

        const error = await thrown();
        expect(error.problem.code).toBe("RESOURCE_EXHAUSTED");
        expect(error.problem.resourceKind).toBe("CONNECTION");
        expect(error.problem.retryAfterSeconds).toBe(2);
        expect(error.retryAfterSeconds).toBe(2);
    });

    it("falls back to the Retry-After header when the body has no retryAfterSeconds", async () => {
        mock429(
            {
                status: 429,
                code: "RESOURCE_EXHAUSTED",
                detail: "model capacity",
                resourceKind: "MODEL",
            },
            { "retry-after": "7" },
        );

        const error = await thrown();
        expect(error.retryAfterSeconds).toBe(7);
        // header 里只有秒数、没有 kind ⇒ kind 只能来自 body。
        expect(error.problem.resourceKind).toBe("MODEL");
    });

    it("leaves resourceKind undefined when the body has none (no invented default)", async () => {
        mock429({ status: 429, code: "RESOURCE_EXHAUSTED", detail: "unknown resource" });

        const error = await thrown();
        expect(error.problem.resourceKind).toBeUndefined();
    });
});

// PLAN-0623 D23-25：严格信封。契约是 `{participants:[…]}` 就只认它；形状不符**显式失败**，
// 绝不做 `Array.isArray(x) ? x : x.participants` 这种双形状兼容（那会让"契约破了"表现为"能跑"）。
describe("getSessionParticipants strict envelope (PLAN-0623 D23-25)", () => {
    function mockPayload(payload: unknown) {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            status: 200,
            json: () => Promise.resolve(payload),
        } as unknown as Response);
    }

    const PARTICIPANT = {
        participantId: "participant-1",
        principalKind: "AGENT",
        principalId: "9f1d0c1e-1111-4111-8111-aaaaaaaaaaaa",
        displayName: "Research Agent",
        role: "MEMBER",
        orderIndex: 10,
        wakePolicy: "ALL_MESSAGES",
        respondPolicy: "ALWAYS",
        disabledAt: null,
        readCursor: null,
    };

    it("returns participants plus capabilities for the documented envelope", async () => {
        mockPayload({
            participants: [PARTICIPANT],
            capabilities: { view: true, manage: true, mention: true, speakAs: true },
        });

        await expect(api.getSessionParticipants(SESSION_ID)).resolves.toEqual({
            participants: [PARTICIPANT],
            capabilities: { view: true, manage: true, mention: true, speakAs: true },
        });
        expect(fetchSpy.mock.calls[0]?.[0]).toContain(
            `/api/v1/sessions/${SESSION_ID}/participants`,
        );
    });

    it("accepts an empty array as a real empty participant list", async () => {
        mockPayload({
            participants: [],
            capabilities: { view: true, manage: true, mention: true, speakAs: true },
        });
        const result = await api.getSessionParticipants(SESSION_ID);
        expect(result.participants).toEqual([]);
    });

    // U2 fail-closed：capabilities 缺失或标志不是布尔时，manage/mention 一律 false ——
    // 宁可少给入口，也不能在本该没有权限时给出可点按钮。
    it("fails closed when the capabilities block is missing", async () => {
        mockPayload({ participants: [PARTICIPANT] });
        const result = await api.getSessionParticipants(SESSION_ID);
        expect(result.capabilities).toEqual({
            view: false,
            manage: false,
            mention: false,
            speakAs: false,
        });
    });

    it("treats non-boolean capability flags as false", async () => {
        mockPayload({ participants: [], capabilities: { view: true, manage: "yes", mention: 1 } });
        const result = await api.getSessionParticipants(SESSION_ID);
        expect(result.capabilities).toEqual({
            view: true,
            manage: false,
            mention: false,
            speakAs: false,
        });
    });

    it("removes a participant with a DELETE (soft disable on the server)", async () => {
        fetchSpy.mockResolvedValueOnce({ ok: true, status: 204 } as unknown as Response);

        await api.removeSessionParticipant(SESSION_ID, "participant-1");
        const [url, init] = fetchSpy.mock.calls[0] ?? [];
        expect(String(url)).toContain(`/api/v1/sessions/${SESSION_ID}/participants/participant-1`);
        expect((init as RequestInit | undefined)?.method).toBe("DELETE");
    });

    it("rejects when the envelope key is missing and names the keys it did receive", async () => {
        mockPayload({ items: [PARTICIPANT] });

        await expect(api.getSessionParticipants(SESSION_ID)).rejects.toThrow(/items/);
    });

    it("rejects when participants is not an array", async () => {
        mockPayload({ participants: "not-an-array" });

        await expect(api.getSessionParticipants(SESSION_ID)).rejects.toThrow(
            /participants.*not an array|not an array.*participants/i,
        );
    });

    it("rejects a bare top-level array instead of accepting both shapes", async () => {
        mockPayload([PARTICIPANT]);

        await expect(api.getSessionParticipants(SESSION_ID)).rejects.toThrow(/array/i);
    });

    it("rejects a non-object payload with a diagnostic message", async () => {
        mockPayload(null);

        await expect(api.getSessionParticipants(SESSION_ID)).rejects.toThrow(/payload/i);
    });
});

describe("normalizeApprovalRequest hooks section (PLAN-0625 G, strict version gate)", () => {
    const advisor = {
        kind: "guard",
        verdict: "deny" as const,
        reason: "too broad",
        at: "2026-11-02T03:00:00Z",
    };

    function payloadWith(hooks: unknown) {
        return {
            requestId: APPROVAL_ID,
            sessionId: SESSION_ID,
            tool: "write_file",
            action: "write file",
            details: "/test.txt",
            state: "pending" as const,
            policy: {
                effect: "ask" as const,
                sourceLayer: "workspace" as const,
                matchedRule: null,
                reason: "no rule",
                mode: "manual" as const,
                modeAtGrant: null,
                actionClass: "write",
                shape: "structured" as const,
                hooks,
            },
        };
    }

    it("keeps a version-1 hooks section with well-formed advisors", () => {
        const approval = normalizeApprovalRequest(payloadWith({ version: 1, advisors: [advisor] }));
        expect(approval?.policy?.hooks).toEqual({ version: 1, advisors: [advisor] });
    });

    it("drops and warns on an unknown hooks version (fail-closed, D23-25 same source)", () => {
        const warn = vi.spyOn(logger, "warn").mockImplementation(() => {});
        try {
            const approval = normalizeApprovalRequest(
                payloadWith({ version: 99, advisors: [advisor] }),
            );
            expect(approval?.policy?.hooks).toBeUndefined();
            expect(warn).toHaveBeenCalledWith(
                expect.stringContaining("unknown policySummary hooks version"),
            );
        } finally {
            warn.mockRestore();
        }
    });

    it("drops a version-1 section whose advisors are malformed", () => {
        const warn = vi.spyOn(logger, "warn").mockImplementation(() => {});
        try {
            const approval = normalizeApprovalRequest(
                payloadWith({ version: 1, advisors: [{ kind: "guard", verdict: "maybe" }] }),
            );
            expect(approval?.policy?.hooks).toBeUndefined();
        } finally {
            warn.mockRestore();
        }
    });
});

describe("getWorkspaceAgents principal hooks (PLAN-0625 M3, fail-closed)", () => {
    function envelope(hooks: unknown) {
        return {
            ok: true,
            json: () =>
                Promise.resolve({
                    agents: [
                        {
                            principalId: "principal-1",
                            name: "guardian",
                            origin: "USER",
                            templateId: null,
                            templateName: null,
                            createdAt: "2026-11-02T00:00:00Z",
                            permissionsSnapshot: [],
                            bound: true,
                            hooks,
                        },
                    ],
                }),
        } as Response;
    }

    it("drops a row whose origin is missing or outside USER/SYSTEM_PRESET", async () => {
        const warn = vi.spyOn(logger, "warn").mockImplementation(() => {});
        try {
            fetchSpy.mockResolvedValueOnce({
                ok: true,
                json: () =>
                    Promise.resolve({
                        agents: [
                            {
                                principalId: "p-user",
                                name: "user",
                                origin: "USER",
                                permissionsSnapshot: [],
                                bound: true,
                            },
                            {
                                principalId: "p-system",
                                name: "preset",
                                origin: "SYSTEM_PRESET",
                                permissionsSnapshot: [],
                                bound: true,
                            },
                            {
                                principalId: "p-missing",
                                name: "missing",
                                permissionsSnapshot: [],
                                bound: true,
                            },
                            {
                                principalId: "p-instance",
                                name: "retired",
                                origin: "INSTANCE",
                                permissionsSnapshot: [],
                                bound: true,
                            },
                        ],
                    }),
            } as Response);

            const agents = await api.getWorkspaceAgents("workspace-1");

            expect(agents.map((agent) => agent.origin)).toEqual(["USER", "SYSTEM_PRESET"]);
            expect(warn).toHaveBeenCalledWith(expect.stringContaining("origin missing or invalid"));
        } finally {
            warn.mockRestore();
        }
    });

    it("parses the wire `advisors[].on` into the normalized subscription document", async () => {
        fetchSpy.mockResolvedValueOnce(
            envelope({ advisors: [{ kind: "guard", on: ["approval.ask"] }] }),
        );

        const agents = await api.getWorkspaceAgents("workspace-1");

        expect(agents[0]?.hooks).toEqual({
            advisors: [{ kind: "guard", on: ["approval.ask"] }],
        });
    });

    it("treats null hooks as no subscriptions", async () => {
        fetchSpy.mockResolvedValueOnce(envelope(null));

        const agents = await api.getWorkspaceAgents("workspace-1");

        expect(agents[0]?.hooks).toBeNull();
    });

    it("treats the legacy `[]` projection as no subscriptions without warning", async () => {
        const warn = vi.spyOn(logger, "warn").mockImplementation(() => {});
        try {
            fetchSpy.mockResolvedValueOnce(envelope([]));

            const agents = await api.getWorkspaceAgents("workspace-1");

            expect(agents[0]?.hooks).toBeNull();
            expect(warn).not.toHaveBeenCalled();
        } finally {
            warn.mockRestore();
        }
    });

    it("drops malformed hooks with a warning instead of guessing a shape", async () => {
        const warn = vi.spyOn(logger, "warn").mockImplementation(() => {});
        try {
            fetchSpy.mockResolvedValueOnce(envelope({ advisors: "nope" }));

            const agents = await api.getWorkspaceAgents("workspace-1");

            expect(agents[0]?.hooks).toBeNull();
            expect(warn).toHaveBeenCalledWith(expect.stringContaining("principal hooks malformed"));
        } finally {
            warn.mockRestore();
        }
    });

    it("drops an advisor whose `on` is not a string array (fail-closed)", async () => {
        const warn = vi.spyOn(logger, "warn").mockImplementation(() => {});
        try {
            fetchSpy.mockResolvedValueOnce(
                envelope({ advisors: [{ kind: "guard", on: "approval.ask" }] }),
            );

            const agents = await api.getWorkspaceAgents("workspace-1");

            expect(agents[0]?.hooks).toBeNull();
            expect(warn).toHaveBeenCalledWith(expect.stringContaining("'on' malformed"));
        } finally {
            warn.mockRestore();
        }
    });

    it("keeps a kind-only advisor with an empty trigger list", async () => {
        fetchSpy.mockResolvedValueOnce(envelope({ advisors: [{ kind: "guard" }] }));

        const agents = await api.getWorkspaceAgents("workspace-1");

        expect(agents[0]?.hooks).toEqual({ advisors: [{ kind: "guard", on: [] }] });
    });
});

// PLAN-0659 T1.4：委派 lineage 必须在 list 投影里透传（会话树 / 委派 DAG 的数据源）。
// 回归背景：`normalizeSession` 曾只白名单部分字段，把 contract 里 required 的
// kind/spawnedFromSessionId/spawnedAt 丢掉 ⇒ 真实链路上父子嵌套与「委派」徽标永远不出现。
describe("api.getSessions delegation lineage (PLAN-0659 T1.4)", () => {
    it("keeps kind / spawnedFromSessionId / spawnedAt from the wire payload", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    sessions: [
                        {
                            id: SESSION_ID,
                            title: "父会话",
                            createdAt: "2026-11-04T10:00:00.000Z",
                            updatedAt: "2026-11-04T10:00:00.000Z",
                            workspaceId: WORKSPACE_ID,
                            archived: false,
                            kind: null,
                            spawnedFromSessionId: null,
                            spawnedAt: null,
                        },
                        {
                            id: "77777777-7777-4777-8777-777777777777",
                            title: "子会话",
                            createdAt: "2026-11-04T10:01:00.000Z",
                            updatedAt: "2026-11-04T10:01:00.000Z",
                            workspaceId: WORKSPACE_ID,
                            archived: false,
                            kind: "SPAWN",
                            spawnedFromSessionId: SESSION_ID,
                            spawnedAt: "2026-11-04T10:01:00.000Z",
                        },
                    ],
                }),
        } as Response);

        const response = await api.getSessions();

        expect(response.sessions[0]).toMatchObject({
            kind: null,
            spawnedFromSessionId: null,
            spawnedAt: null,
        });
        expect(response.sessions[1]).toMatchObject({
            kind: "SPAWN",
            spawnedFromSessionId: SESSION_ID,
            spawnedAt: "2026-11-04T10:01:00.000Z",
        });
    });

    it("normalizes missing lineage to null instead of undefined (stable Session shape)", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    sessions: [
                        {
                            id: SESSION_ID,
                            title: "legacy",
                            archived: false,
                            workspaceId: WORKSPACE_ID,
                        },
                    ],
                }),
        } as Response);

        const response = await api.getSessions();

        expect(response.sessions[0]).toMatchObject({
            kind: null,
            spawnedFromSessionId: null,
            spawnedAt: null,
        });
    });

    it("normalizes the CP lowercase `spawn` wire kind to the UI canonical uppercase", async () => {
        // M3 real stack 2026-11-05: CP emits `spawn` (Session.KIND_SPAWN / OpenAPI enum), while
        // every UI consumer (tree/badge/DAG) keys on `SPAWN`; without this the child rendered as a
        // root session in the real UI even though the wire lineage was present.
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    sessions: [
                        {
                            id: SESSION_ID,
                            title: "父会话",
                            workspaceId: WORKSPACE_ID,
                            archived: false,
                            kind: null,
                            spawnedFromSessionId: null,
                            spawnedAt: null,
                        },
                        {
                            id: "99999999-9999-4999-8999-999999999999",
                            title: "子会话",
                            workspaceId: WORKSPACE_ID,
                            archived: false,
                            kind: "spawn",
                            spawnedFromSessionId: SESSION_ID,
                            spawnedAt: "2026-11-05T00:01:00Z",
                        },
                    ],
                }),
        } as Response);

        const response = await api.getSessions();

        expect(response.sessions[1]).toMatchObject({
            kind: "SPAWN",
            spawnedFromSessionId: SESSION_ID,
        });
    });
});
// PLAN-0668 M2: contract-driven guard. The required field names are PARSED from the published
// OpenAPI document — not hand-kept here — so a future contract addition fails this test instead
// of silently disappearing from the UI projection.
function openapiText(): string {
    // jsdom/Vitest gives an http(s) import.meta.url, so resolve from the UI package cwd instead.
    const candidates = [
        resolve(process.cwd(), "../../spec/protocol/http/openapi.yaml"),
        resolve(process.cwd(), "spec/protocol/http/openapi.yaml"),
    ];
    for (const candidate of candidates) {
        if (existsSync(candidate)) return readFileSync(candidate, "utf8");
    }
    throw new Error(`openapi.yaml not found; tried: ${candidates.join(", ")}`);
}

function openapiRequired(schema: string): string[] {
    const text = openapiText();
    const marker = `\n    ${schema}:`;
    const start = text.indexOf(marker);
    if (start < 0) throw new Error(`openapi schema ${schema} not found`);
    const afterMarker = start + marker.length;
    const next = text.slice(afterMarker).search(/\n    [A-Z][A-Za-z0-9]*:/);
    const block = next < 0 ? text.slice(start) : text.slice(start, afterMarker + next);
    const required = block.match(/required:\s*\[([^\]]*)\]/);
    if (!required) throw new Error(`openapi schema ${schema} has no required list`);
    return required[1]
        .split(",")
        .map((name) => name.trim())
        .filter(Boolean);
}

describe("OpenAPI Session contract guard (PLAN-0668 M2)", () => {
    it("keeps every required field of Session + SessionSummary in the normalized projection", async () => {
        const required = [
            ...new Set([...openapiRequired("Session"), ...openapiRequired("SessionSummary")]),
        ];
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    sessions: [
                        {
                            id: SESSION_ID,
                            title: "contract guard",
                            workspaceId: WORKSPACE_ID,
                            archived: false,
                            agentPrincipalId: null,
                            isolation: "workspace",
                            kind: null,
                            spawnedFromSessionId: null,
                            spawnedAt: null,
                            contextTemplateLayer: null,
                            contextTemplateId: null,
                            contextTemplateVersion: null,
                            providerConnectionId: null,
                            modelProvider: null,
                            modelName: null,
                        },
                    ],
                }),
        } as Response);

        const response = await api.getSessions();
        const missing = required.filter((field) => !(field in response.sessions[0]));
        expect(
            missing,
            `missing required field(s) from OpenAPI Session/SessionSummary: ${missing.join(", ")}`,
        ).toEqual([]);
    });

    it("drops a malformed list row and names the missing required field in the WARN (D4)", async () => {
        const warn = vi.spyOn(logger, "warn").mockImplementation(() => {});
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({
                    sessions: [
                        {
                            id: SESSION_ID,
                            title: "good",
                            workspaceId: WORKSPACE_ID,
                            archived: false,
                        },
                        // `id` is SessionSummary-required but missing on purpose.
                        { title: "bad" },
                    ],
                }),
        } as Response);

        const response = await api.getSessions();

        expect(response.sessions.map((row) => row.id)).toEqual([SESSION_ID]);
        const logged = warn.mock.calls
            .map((call) => call.map((value) => JSON.stringify(value)).join(" "))
            .join(" ");
        expect(logged).toContain("id");
        warn.mockRestore();
    });

    it("single getSession throws the typed projection error instead of serving a half-shaped row", async () => {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () =>
                Promise.resolve({ id: SESSION_ID, title: "half", workspaceId: WORKSPACE_ID }),
        } as Response);

        await expect(api.getSession(SESSION_ID)).rejects.toMatchObject({
            name: "InvalidSessionProjectionError",
            field: "archived",
        });
    });

    it("keeps the real M3 session response satisfying every Session.required field", async () => {
        // Real response captured from stack-1 (PLAN-0668 M3, CP 9b249e35): not hand-built.
        const real = JSON.parse(
            readFileSync(
                resolve(process.cwd(), "src/composables/__tests__/fixtures/sessions-real.json"),
                "utf8",
            ),
        );
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve(real),
        } as Response);

        const session = await api.getSession(real.id);
        const missing = openapiRequired("Session").filter((field) => !(field in session));
        expect(
            missing,
            `M3 real response missing Session.required field(s): ${missing.join(", ")}`,
        ).toEqual([]);
    });
});

/**
 * P3-3：单条问答投影的信封校验（与 `listUserQuestions` 同一条判据）。
 *
 * 这些用例钉的是"契约破损必须显形"：`state` 缺失若回落成 `pending`，UI 会渲染出一个可作答的
 * 假问题；`id` 缺失会让 `applySettled` 的按 id 匹配静默失效。所以做不到就抛，不能由 `undefined`
 * 冒充成合法投影响应。
 */
describe("api user-question envelope (PLAN-0660 P3-3)", () => {
    const QUESTION = {
        id: "77777777-7777-4777-8777-777777777777",
        sessionId: SESSION_ID,
        runId: RUN_ID,
        state: "pending",
        prompt: "继续执行吗？",
        answer: null,
        expiresAt: null,
        createdAt: "2026-11-06T12:00:00Z",
        firstDeliveredAt: null,
        settledAt: null,
    };

    function respondWith(payload: unknown): void {
        fetchSpy.mockResolvedValueOnce({
            ok: true,
            json: () => Promise.resolve(payload),
        } as Response);
    }

    it("returns the projection unchanged when the envelope is well formed", async () => {
        respondWith(QUESTION);
        await expect(api.getUserQuestion(QUESTION.id)).resolves.toEqual(QUESTION);
    });

    it("rejects a projection whose state is missing instead of defaulting to pending", async () => {
        const { state: _omitted, ...withoutState } = QUESTION;
        respondWith(withoutState);

        await expect(api.getUserQuestion(QUESTION.id)).rejects.toThrow(/"state" is not one of/);
    });

    it("rejects a projection whose state is outside the closed four", async () => {
        respondWith({ ...QUESTION, state: "dismissed" });

        await expect(api.getUserQuestion(QUESTION.id)).rejects.toThrow(/"state" is not one of/);
    });

    it("rejects an identify-less projection (applySettled would silently no-op)", async () => {
        const { id: _omitted, ...withoutId } = QUESTION;
        respondWith(withoutId);

        await expect(api.answerUserQuestion(QUESTION.id, "继续")).rejects.toThrow(
            /"id" is not a non-empty string/,
        );
    });

    it("rejects a bare array or null payload for the answer endpoint", async () => {
        respondWith([QUESTION]);
        await expect(api.answerUserQuestion(QUESTION.id, "继续")).rejects.toThrow(
            /unexpected payload/,
        );

        respondWith(null);
        await expect(api.answerUserQuestion(QUESTION.id, "继续")).rejects.toThrow(
            /unexpected payload/,
        );
    });
});

describe("BL-422: one 401 end state, whichever channel noticed it", () => {
    beforeEach(() => {
        // @ts-expect-error jsdom allows location.href assignment
        delete window.location;
        // @ts-expect-error redefine for test
        window.location = { href: "/chat", pathname: "/chat", search: "" };
    });

    /**
     * BL-422: the SSE entry point used to carry its own copy of the logout. That copy cleared
     * three localStorage keys and hard-navigated, so a token that expired *during a stream* reached
     * a different end state than one that expired on a normal request: the in-memory auth refs
     * stayed, the permission projection stayed, `clearAnonSessionId`/`clearSessionCaches` were
     * skipped, other tabs were never told, and the `redirect` the SPA route adds was lost. This
     * pins that both entries now land on the same delegated implementation.
     */
    it("the SSE entry delegates instead of clearing state on its own", () => {
        const logoutSpy = vi.fn<() => void>();
        registerForceLogout(logoutSpy);
        localStorage.setItem("xihe-token", "t");
        localStorage.setItem("xihe-refresh-token", "r");
        localStorage.setItem("xihe-user", "{}");

        handleUnauthorized();

        expect(logoutSpy).toHaveBeenCalledTimes(1);
        expect(localStorage.getItem("xihe-token")).toBeNull();
        expect(localStorage.getItem("xihe-refresh-token")).toBeNull();
        expect(localStorage.getItem("xihe-user")).toBeNull();
        // Delegated: the seam owns routing, so the transport must not hard-navigate behind its back.
        expect(window.location.href).toBe("/chat");

        registerForceLogout(() => undefined);
    });

    /**
     * BL-422: the race the audit asked for. One dead token can make the HTTP layer and an SSE
     * stream report 401 in the same tick. The guarantee is not "log out exactly once" (clearing
     * state and routing to /login are naturally idempotent) but "no interleaving leaves a half
     * logged-out client": storage ends empty, the seam ran, and neither path hard-navigated.
     */
    it("an HTTP 401 racing an SSE 401 still leaves one consistent end state", async () => {
        const logoutSpy = vi.fn<() => void>();
        registerForceLogout(logoutSpy);
        localStorage.setItem("xihe-token", "t");

        fetchSpy.mockResolvedValueOnce({
            ok: false,
            status: 401,
            json: () => Promise.resolve({ error: "Unauthorized" }),
        } as Response);

        const http = api.getSessions().catch((error: Error) => error);
        handleUnauthorized();
        const httpError = await http;

        expect(httpError).toBeInstanceOf(Error);
        expect(logoutSpy).toHaveBeenCalled();
        expect(localStorage.getItem("xihe-token")).toBeNull();
        expect(window.location.href).toBe("/chat");

        registerForceLogout(() => undefined);
    });
});

/**
 * task-427 P1（A 反馈）：单飞刷新（PLAN-0546）已经在了，但**并发请求仍会各自先吃一个 401**
 * —— 它们带着过期 token 出门，回来才去刷新。用户看到一串瞬时错误态 + 控制台噪声。
 * 修法：出门前看 access token 的 `exp`，快过期就**先等单飞刷新**再发（预刷新）。
 * 判据不是「刷新只调一次」（旧实现也满足），而是「**没有任何业务请求带着过期 token 发出**」。
 */
describe("proactive refresh before expiry (task-427)", () => {
    function b64url(value: unknown): string {
        return btoa(JSON.stringify(value))
            .replace(/\+/g, "-")
            .replace(/\//g, "_")
            .replace(/=+$/, "");
    }
    function jwtWithExp(expSeconds: number): string {
        return `${b64url({ alg: "HS256", typ: "JWT" })}.${b64url({ exp: expSeconds })}.sig`;
    }
    function jsonRes(status: number, body: unknown): Response {
        return {
            ok: status >= 200 && status < 300,
            status,
            json: () => Promise.resolve(body),
            headers: { get: () => null },
        } as unknown as Response;
    }
    const REFRESH_URL = "/api/v1/auth/refresh";

    it("过期 token + 三个并发请求：先刷新一次，业务请求全部带新 token", async () => {
        const now = Math.floor(Date.now() / 1000);
        const fresh = jwtWithExp(now + 900);
        localStorage.setItem("xihe-token", jwtWithExp(now - 10));
        localStorage.setItem("xihe-refresh-token", "valid-refresh");
        fetchSpy.mockImplementation(async (url: unknown) =>
            url === REFRESH_URL
                ? jsonRes(200, { accessToken: fresh, refreshToken: "new-refresh" })
                : jsonRes(200, { sessions: [] }),
        );

        await Promise.all([api.getSessions(), api.getSessions(), api.getSessions()]);

        const calls = fetchSpy.mock.calls;
        expect(calls.filter(([p]) => p === REFRESH_URL).length).toBe(1);
        expect(calls[0]?.[0]).toBe(REFRESH_URL);
        const business = calls.filter(([p]) => p !== REFRESH_URL);
        expect(business.length).toBe(3);
        for (const [, init] of business) {
            const headers = (init as RequestInit).headers as Record<string, string>;
            expect(headers["Authorization"]).toBe(`Bearer ${fresh}`);
        }
    });

    it("token 仍有效时不预刷新（不给每个请求加一次刷新往返）", async () => {
        const now = Math.floor(Date.now() / 1000);
        localStorage.setItem("xihe-token", jwtWithExp(now + 900));
        localStorage.setItem("xihe-refresh-token", "valid-refresh");
        fetchSpy.mockImplementation(async () => jsonRes(200, { sessions: [] }));
        await api.getSessions();
        expect(fetchSpy.mock.calls.filter(([p]) => p === REFRESH_URL).length).toBe(0);
    });
});

// ── task-125 (c′)：重放是**传输层事实**（HTTP 状态），不在 body 里 ────────────────
describe("api.enqueueFollowUpDetailed", () => {
    const body = {} as Parameters<typeof api.enqueueFollowUp>[1];
    // jsonRes 是文件里某个 describe 的局部 helper，这里自备一个同口径的。
    const res = (status: number, payload: unknown): Response =>
        ({
            ok: status >= 200 && status < 300,
            status,
            json: () => Promise.resolve(payload),
        }) as unknown as Response;

    it("200 ⇒ replayed=true：CP 用 200 表示命中既有幂等键（body 是既有资源）", async () => {
        fetchSpy.mockResolvedValueOnce(res(200, { sessionId: SESSION_ID }));

        const result = await api.enqueueFollowUpDetailed(SESSION_ID, body, "idem-1");

        expect(result.replayed).toBe(true);
        expect((result.snapshot as unknown as { sessionId: string }).sessionId).toBe(SESSION_ID);
        const [path, init] = fetchSpy.mock.calls[0]!;
        expect(String(path)).toContain(`/sessions/${SESSION_ID}/follow-ups`);
        expect((init as RequestInit).method).toBe("POST");
        expect((init as RequestInit).headers).toMatchObject({ "Idempotency-Key": "idem-1" });
    });

    it("202 ⇒ replayed=false：新建已接受", async () => {
        fetchSpy.mockResolvedValueOnce(res(202, { sessionId: SESSION_ID }));

        const result = await api.enqueueFollowUpDetailed(SESSION_ID, body, "idem-2");

        expect(result.replayed).toBe(false);
    });
});
