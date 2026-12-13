import { describe, it, expect, vi } from "vitest";
import { api, apiAuthHeaders, ApiError, normalizeApprovalRequest } from "../api";
import { logger } from "../../lib/logger";
import { writeActiveRouteWorkspaceId } from "../../lib/workspaceContext";
import {
    fetchSpy,
    TEST_PASSWORD,
    APPROVAL_ID,
    RUN_ID,
    SESSION_ID,
    WORKSPACE_ID,
    setupApiTests,
} from "./api-test-setup";

type FetchCallArgs = Parameters<typeof fetch>;

setupApiTests();

describe("workspace header", () => {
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
                json: () => Promise.resolve([{ id: freshWorkspaceId, name: "Default workspace" }]),
            } as Response)
            .mockResolvedValueOnce({
                ok: true,
                status: 200,
                json: () => Promise.resolve({ id: freshWorkspaceId, name: "Default workspace" }),
            } as Response);

        await api.login("admin@xihe.local", TEST_PASSWORD);
        const workspaces = await api.listWorkspaces();
        await api.getWorkspace(freshWorkspaceId);

        const workspaceListInit = fetchSpy.mock.calls[1]?.[1] as RequestInit;
        const workspaceReadInit = fetchSpy.mock.calls[2]?.[1] as RequestInit;
        expect(fetchSpy.mock.calls[1]?.[0]).toBe("/api/v1/workspaces");
        expect(workspaces.map(({ id }) => id)).toEqual([freshWorkspaceId]);
        expect(
            (workspaceListInit.headers as Record<string, string>)["X-Workspace-Id"],
        ).toBeUndefined();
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

        const refreshCall = fetchSpy.mock.calls.find(
            ([path]: FetchCallArgs) => path === "/api/v1/auth/refresh",
        );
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

    it("never puts workspaceId in the create body", async () => {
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

        // 个人视图靠"没有 workspaceId 参数"选择，不是靠 header。
        expect(lastCall()[0]).toBe("/api/v1/agent-principals");
        // 行解析必须保留文档字段（丢了的后果是详情抽屉把「有订阅/有预算」画成未设置）。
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

    it("listMyAgentPrincipals 保留文档字段，origin 必填且畸形值 fail-closed", async () => {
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

    it("updateAgentPrincipal 只发传入的键（absent=不触碰、显式 null=清空）", async () => {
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

// 429 的 `resourceKind` / `retryAfterSeconds` 是**契约字段**，必须穿过
// ApiError 传到 UI；否则 MessageItem 只能落到兜底文案「资源」，用户不知道是连接还是模型不够。
describe("apiErrorFromResponse Resource Governor fields", () => {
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

// 严格信封。契约是 `{participants:[…]}` 就只认它；形状不符**显式失败**，
// 绝不做 `Array.isArray(x) ? x : x.participants` 这种双形状兼容（那会让"契约破了"表现为"能跑"）。
describe("getSessionParticipants strict envelope", () => {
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

describe("normalizeApprovalRequest hooks section (strict version gate)", () => {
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

    it("drops and warns on an unknown hooks version (fail-closed)", () => {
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

/**
 * P3-3：单条问答投影的信封校验（与 `listUserQuestions` 同一条判据）。
 *
 * 这些用例钉的是"契约破损必须显形"：`state` 缺失若回落成 `pending`，UI 会渲染出一个可作答的
 * 假问题；`id` 缺失会让 `applySettled` 的按 id 匹配静默失效。所以做不到就抛，不能由 `undefined`
 * 冒充成合法投影响应。
 */
describe("api user-question envelope", () => {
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
