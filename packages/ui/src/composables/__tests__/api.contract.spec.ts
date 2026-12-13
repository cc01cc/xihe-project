import { describe, it, expect, vi } from "vitest";
import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { api } from "../api";
import { logger } from "../../lib/logger";
import { fetchSpy, SESSION_ID, WORKSPACE_ID, setupApiTests } from "./api-test-setup";

setupApiTests();

describe("getWorkspaceAgents principal hooks (fail-closed)", () => {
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

    it("treats an empty `[]` projection as no subscriptions without warning", async () => {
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

// 委派 lineage 必须在 list 投影里透传（会话树 / 委派 DAG 的数据源）。
// 回归判据：`normalizeSession` 必须保留 contract 里 required 的
// kind/spawnedFromSessionId/spawnedAt —— 丢了就真实链路上父子嵌套与「委派」徽标永远不出现。
describe("api.getSessions delegation lineage", () => {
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
        // Real stack 2026-11-05: CP emits `spawn` (Session.KIND_SPAWN / OpenAPI enum), while
        // every UI consumer (tree/badge/DAG) keys on `SPAWN`; without this the child rendered as a
        // root session in the real UI even though the wire lineage is present.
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
// Contract-driven guard: the required field names are PARSED from the published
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
    const inline = block.match(/required:\s*\[([^\]]*)\]/);
    if (inline) {
        return inline[1]
            .split(",")
            .map((name) => name.trim())
            .filter(Boolean);
    }
    const blockList = block.match(/required:\s*\n((?:\s{6,}-\s+\w+\n?)+)/);
    if (!blockList) throw new Error(`openapi schema ${schema} has no required list`);
    return blockList[1]
        .split("\n")
        .map((line) => line.replace(/^\s*-\s+/, "").trim())
        .filter(Boolean);
}

describe("OpenAPI Session contract guard", () => {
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
                            ownerUserId: "owner-user",
                            workingRootId: null,
                            effectiveWorkingRootId: null,
                            workingRootSource: null,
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

    it("drops a malformed list row and names the missing required field in the WARN", async () => {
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

    it("keeps a real session response satisfying every Session.required field", async () => {
        // Real response captured from a live stack: not hand-built.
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
