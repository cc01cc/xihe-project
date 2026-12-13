import { describe, it, expect } from "vitest";
import { api, ApiError, workspaceJobErrorReason } from "../api";
import { fetchSpy, APPROVAL_ID, RUN_ID, WORKSPACE_ID, setupApiTests } from "./api-test-setup";

import { OPERATION_POLICY } from "./helpers/apiPolicyFixtures";

setupApiTests();

describe("api.startWorkspaceJob", () => {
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
        expect(conflict).toContain("请求编号重复");
        expect(conflict).not.toContain("JOB_IDEMPOTENCY_CONFLICT");

        expect(workspaceJobErrorReason(apiError(400, "IDEMPOTENCY_KEY_REQUIRED"))).toContain(
            "请求编号",
        );
        expect(workspaceJobErrorReason(apiError(404, "WORKSPACE_NOT_FOUND"))).toContain("工作区");
        expect(workspaceJobErrorReason(apiError(502, "RUNTIME_UNAVAILABLE"))).toContain("执行服务");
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

describe("api.getRunTrace", () => {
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

describe("api audit entries", () => {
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
