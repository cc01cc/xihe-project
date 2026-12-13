import { describe, it, expect, vi, beforeEach } from "vitest";
import { api, registerForceLogout, registerWorkspaceContextRequired } from "../api";
import { handleUnauthorized } from "../../services/chatTransport";
import { fetchSpy, TEST_PASSWORD, INVALID_PASSWORD, setupApiTests } from "./api-test-setup";

type FetchCallArgs = Parameters<typeof fetch>;

setupApiTests();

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

    it("recovers a 409 WORKSPACE_CONTEXT_REQUIRED in the picker instead of logging out ", async () => {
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
        // 凭据页在资源区（层由 ?layer= 选择），替身路径与线上路径一致；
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

describe("silent refresh on 401", () => {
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
        const refreshCall = fetchSpy.mock.calls.find(
            ([p]: FetchCallArgs) => p === "/api/v1/auth/refresh",
        );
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

        const refreshCalls = fetchSpy.mock.calls.filter(([p]: FetchCallArgs) =>
            String(p).endsWith("/auth/refresh"),
        );
        expect(refreshCalls.length).toBe(1);
        const replayed = fetchSpy.mock.calls.filter(([p]: FetchCallArgs) =>
            String(p).endsWith("/sessions"),
        );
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
        const refreshCalls = fetchSpy.mock.calls.filter(([p]: FetchCallArgs) =>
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

        const result = await api.register({
            email: "new@test.com",
            password: TEST_PASSWORD,
            name: "New User",
        });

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

describe("one 401 end state, whichever channel noticed it", () => {
    beforeEach(() => {
        // @ts-expect-error jsdom allows location.href assignment
        delete window.location;
        // @ts-expect-error redefine for test
        window.location = { href: "/chat", pathname: "/chat", search: "" };
    });

    /**
     * The SSE entry point must not own a second copy of the logout: that copy clears
     * three localStorage keys and hard-navigated, so a token that expired *during a stream* reached
     * a different end state than one that expired on a normal request: the in-memory auth refs
     * stayed, the permission projection stayed, `clearAnonSessionId`/`clearSessionCaches` were
     * skipped, other tabs never told, and the `redirect` the SPA route adds lost. This
     * pins that both entries land on the same delegated implementation.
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
     * The race this pins: one dead token can make the HTTP layer and an SSE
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
 * 单飞刷新已就位，但**并发请求仍会各自先吃一个 401**
 * —— 它们带着过期 token 出门，回来才去刷新。用户看到一串瞬时错误态 + 控制台噪声。
 * 修法：出门前看 access token 的 `exp`，快过期就**先等单飞刷新**再发（预刷新）。
 * 判据是「**没有任何业务请求带着过期 token 发出**」。
 */
describe("proactive refresh before expiry", () => {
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
        expect(calls.filter(([p]: FetchCallArgs) => p === REFRESH_URL).length).toBe(1);
        expect(calls[0]?.[0]).toBe(REFRESH_URL);
        const business = calls.filter(([p]: FetchCallArgs) => p !== REFRESH_URL);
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
        expect(fetchSpy.mock.calls.filter(([p]: FetchCallArgs) => p === REFRESH_URL).length).toBe(
            0,
        );
    });
});

// ── 重放是**传输层事实**（HTTP 状态），不在 body 里 ────────────────
