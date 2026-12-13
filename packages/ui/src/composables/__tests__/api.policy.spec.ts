import { describe, it, expect } from "vitest";
import { api, normalizeApprovalRequest, normalizeSafePolicySummary } from "../api";
import {
    fetchSpy,
    APPROVAL_ID,
    APPROVAL_ID_2,
    RUN_ID,
    RUN_ID_2,
    SESSION_ID,
    WORKSPACE_ID,
    setupApiTests,
} from "./api-test-setup";

import { RULE_ID, FACE_ID, OPERATION_POLICY } from "./helpers/apiPolicyFixtures";

setupApiTests();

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

    it("normalizes the approval applicant without leaking an unresolved label", () => {
        const readable = normalizeApprovalRequest({
            requestId: APPROVAL_ID,
            sessionId: SESSION_ID,
            applicant: { principalId: "user-1", displayName: "Ada" },
        });
        expect(readable?.applicant).toEqual({ principalId: "user-1", displayName: "Ada" });

        const unresolved = normalizeApprovalRequest({
            requestId: APPROVAL_ID,
            sessionId: SESSION_ID,
            applicant: { principalId: "user-1", displayName: "  " },
        });
        expect(unresolved?.applicant).toEqual({ principalId: "user-1", displayName: null });

        const malformed = normalizeApprovalRequest({
            requestId: APPROVAL_ID,
            sessionId: SESSION_ID,
            applicant: { displayName: "Ada" },
        });
        expect(malformed).not.toHaveProperty("applicant");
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

describe("api policy admin", () => {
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

        // A snapshot without `reused`: the key stays absent instead of becoming `false`.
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
