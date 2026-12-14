import { describe, it, expect, vi } from "vitest";
import { api } from "../api";
import {
    fetchSpy,
    APPROVAL_ID,
    RUN_ID,
    SESSION_ID,
    WORKSPACE_ID,
    setupApiTests,
} from "./api-test-setup";

setupApiTests();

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

    it("unwraps the frozen {agents:[…]} envelope and never a bare array", async () => {
        // list 契约是 `{agents:[…]}`，item 用 `permissionsSnapshot`。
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
        // `permissionsSnapshot` is required by `WorkspaceAgentView`, but one malformed row must not
        // abort the panel render (`permissionsSnapshot.length`), freezing the list on its previous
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

    it("passes the archive filter only when asked for it", async () => {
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
        // `type` 不再是必填（仍要求 id/pinned/updatedAt/content）；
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
            json: () => Promise.resolve({ messages: [], limit: 50, truncated: false }),
        } as Response);
        await api.getMessages(SESSION_ID, WORKSPACE_ID, { limit: 50 });
        expect(fetchSpy).toHaveBeenLastCalledWith(
            `/api/v1/sessions/${SESSION_ID}/messages?branchId=${WORKSPACE_ID}&limit=50`,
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
                (_input: Parameters<typeof fetch>[0], init?: RequestInit) =>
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
