import { describe, expect, it } from "vitest";
import {
    buildSessionConfigRows,
    changedDrafts,
    configMetaDomains,
    CONFIG_META_DOMAINS,
    declaredBoundFor,
    declaredRangeText,
    draftTestId,
    desiredForDisplay,
    filterRows,
    groupForConfigKey,
    guardrailReasonFor,
    isConfigMetaUnreadable,
    isSessionConfigConflict,
    resetTestId,
    valueKindOf,
    wireValueFor,
    type SessionConfigEditorMeta,
    type SessionConfigRow,
    type SessionConfigSnapshotView,
} from "../sessionConfigEditor";

const META: SessionConfigEditorMeta = {
    keys: {
        "agent-config.runMaxTurns": {
            key: "agent-config.runMaxTurns",
            overridable: true,
            bounds: [{ key: "agent-config.runMaxTurns", leaf: "runMaxTurns", min: 1, max: 50 }],
        },
        "agent-config.runMaxTurnsCeiling": {
            key: "agent-config.runMaxTurnsCeiling",
            overridable: false,
            reason: "INSTANCE_ONLY",
            bounds: [
                {
                    key: "agent-config.runMaxTurnsCeiling",
                    leaf: "runMaxTurnsCeiling",
                    min: 1,
                    max: 50,
                },
            ],
        },
        "rag.topK": { key: "rag.topK", overridable: true },
        "approval-policy.mode": { key: "approval-policy.mode", overridable: true },
        "model-config.defaults": {
            key: "model-config.defaults",
            overridable: true,
            bounds: [
                {
                    key: "model-config.defaults.softThresholdPct",
                    leaf: "defaults.softThresholdPct",
                    min: 10,
                    max: 90,
                    unit: "%",
                },
            ],
        },
    },
};

function snapshot(values: SessionConfigSnapshotView["values"]): SessionConfigSnapshotView {
    return {
        digest: "sha256:fixture",
        capturedAt: "2026-12-04T00:00:00Z",
        values,
    };
}

describe("task-1861 session config editor helpers", () => {
    it("groups by the server key and never drops an unknown domain", () => {
        expect(groupForConfigKey("model-config.profile")).toBe("model");
        expect(groupForConfigKey("context-templates.defaultTemplate")).toBe("context");
        expect(groupForConfigKey("embedding.profile")).toBe("context");
        expect(groupForConfigKey("agent-config.runMaxTurns")).toBe("agent");
        expect(groupForConfigKey("approval-policy.mode")).toBe("approval");
        expect(groupForConfigKey("job-policy.defaultTimeoutSecs")).toBe("run");
        expect(groupForConfigKey("rag.topK")).toBe("rag");
        expect(groupForConfigKey("new-domain.unknownKey")).toBe("other");
    });

    it("requests meta only for domains that declare UI metadata", () => {
        expect(CONFIG_META_DOMAINS.has("mcp")).toBe(false);
        expect(CONFIG_META_DOMAINS.has("context-templates")).toBe(false);
        expect(
            configMetaDomains([
                "mcp.toolAllowlist",
                "rag.topK",
                "agent-config.runMaxTurns",
                "context-templates.defaultTemplate",
                "mystery.unknownKey",
                "rag.scoreFloor",
            ]),
        ).toEqual(["agent-config", "rag"]);
        expect(configMetaDomains(["mcp.toolAllowlist"])).toEqual([]);
    });

    it("treats only 401/403 meta failures as unreadable, not every error", () => {
        expect(isConfigMetaUnreadable({ problem: { status: 403 } })).toBe(true);
        expect(isConfigMetaUnreadable({ problem: { status: 401 } })).toBe(true);
        expect(isConfigMetaUnreadable({ problem: { status: 400 } })).toBe(false);
        expect(isConfigMetaUnreadable(new Error("boom"))).toBe(false);
    });

    it("marks a key editable only when CP's meta says overridable", () => {
        const rows = buildSessionConfigRows(
            snapshot({
                "agent-config.runMaxTurns": {
                    v: "12",
                    desired: "12",
                    src: "session",
                    clamped: false,
                },
                "agent-config.runMaxTurnsCeiling": {
                    v: "50",
                    desired: "50",
                    src: "instance",
                    clamped: false,
                },
            }).values,
            META,
        );
        const editable = rows.find((row) => row.key === "agent-config.runMaxTurns");
        const guardrail = rows.find((row) => row.key === "agent-config.runMaxTurnsCeiling");
        expect(editable?.overridable).toBe(true);
        expect(editable?.guardrailReason).toBeNull();
        expect(guardrail?.overridable).toBe(false);
        expect(guardrail?.guardrailReason).toBe("INSTANCE_ONLY");
    });

    it("keeps an unknown meta key read-only instead of assuming it is writable", () => {
        const rows = buildSessionConfigRows(
            snapshot({ "mystery.domainKey": { v: "x", src: "instance", clamped: false } }).values,
            META,
        );
        expect(rows[0]?.overridable).toBe(false);
        expect(rows[0]?.guardrailReason).toBe("meta-unavailable");
    });

    it("shows the desired value when the effective value was narrowed", () => {
        const row = buildSessionConfigRows(
            snapshot({
                "agent-config.runMaxTurns": {
                    v: "50",
                    desired: "100",
                    src: "session",
                    clamped: true,
                    clampedFrom: "100",
                    clampedBy: "agent-config.runMaxTurnsCeiling",
                    boundsRevision: "rev-1",
                },
            }).values,
            META,
        )[0] as SessionConfigRow;

        expect(desiredForDisplay(row.value)).toBe("100");
        expect(row.declaredBound).toEqual({
            key: "agent-config.runMaxTurns",
            leaf: "runMaxTurns",
            min: 1,
            max: 50,
        });
        expect(declaredRangeText(row.declaredBound)).toBe("1–50");
    });

    it("matches a nested bound to the exact leaf, not the parent row", () => {
        const meta = META.keys["model-config.defaults"];
        expect(declaredBoundFor(meta, "defaults.softThresholdPct")).toEqual({
            key: "model-config.defaults.softThresholdPct",
            leaf: "defaults.softThresholdPct",
            min: 10,
            max: 90,
            unit: "%",
        });
        expect(declaredBoundFor(meta, "defaults.hardThresholdPct")).toBeNull();
        expect(declaredRangeText(declaredBoundFor(meta, "defaults.softThresholdPct"))).toBe(
            "10–90 %",
        );
    });

    it("filters by source and clamp without inventing additional state", () => {
        const rows = buildSessionConfigRows(
            snapshot({
                "agent-config.runMaxTurns": {
                    v: "50",
                    desired: "100",
                    src: "session",
                    clamped: true,
                },
                "rag.topK": { v: "5", src: "workspace", clamped: false },
            }).values,
            META,
        );
        expect(filterRows(rows, "all")).toHaveLength(2);
        expect(filterRows(rows, "modified")).toHaveLength(1);
        expect(filterRows(rows, "inherited")).toHaveLength(1);
        expect(filterRows(rows, "clamped")).toHaveLength(1);
    });

    it("diff sends only changed overridable keys", () => {
        const rows = buildSessionConfigRows(
            snapshot({
                "agent-config.runMaxTurns": { v: "12", src: "session", clamped: false },
                "agent-config.runMaxTurnsCeiling": { v: "50", src: "instance", clamped: false },
            }).values,
            META,
        );
        const drafts = {
            "agent-config.runMaxTurns": "13",
            "agent-config.runMaxTurnsCeiling": "99",
        };
        expect(changedDrafts(rows, drafts)).toEqual({ "agent-config.runMaxTurns": "13" });
    });

    it("sends a scalar as its native type and keeps container text", () => {
        const rows = buildSessionConfigRows(
            snapshot({
                "agent-config.runMaxTurns": { v: "12", src: "session", clamped: false },
                "model-config.defaults": {
                    v: '{"keepRecentMessages":12}',
                    src: "session",
                    clamped: false,
                },
            }).values,
            META,
        );
        const scalar = rows.find(
            (row) => row.key === "agent-config.runMaxTurns",
        ) as SessionConfigRow;
        const container = rows.find(
            (row) => row.key === "model-config.defaults",
        ) as SessionConfigRow;
        expect(wireValueFor(scalar, "13")).toBe(13);
        expect(wireValueFor(container, '{"keepRecentMessages":14}')).toBe(
            '{"keepRecentMessages":14}',
        );
    });

    it("recognizes boolean/number/container text", () => {
        expect(valueKindOf("true")).toBe("boolean");
        expect(valueKindOf("12")).toBe("number");
        expect(valueKindOf('{"a":1}')).toBe("json");
        expect(valueKindOf("manual")).toBe("string");
    });

    it("uses the server guardrail signal for read-only copy", () => {
        expect(guardrailReasonFor({ key: "x", overridable: true })).toBeNull();
        expect(guardrailReasonFor({ key: "x", overridable: false, reason: "ADMIN_LOCKED" })).toBe(
            "ADMIN_LOCKED",
        );
        expect(guardrailReasonFor(undefined)).toBe("meta-unavailable");
    });

    it("keeps the stable test-id helpers", () => {
        expect(draftTestId("rag.topK")).toBe("session-config-editor-draft-rag.topK");
        expect(resetTestId("rag.topK")).toBe("session-config-editor-reset-rag.topK");
    });

    it("treats 409 SESSION_CONFIG_CONFLICT as a recoverable conflict", () => {
        expect(
            isSessionConfigConflict({ problem: { status: 409, code: "SESSION_CONFIG_CONFLICT" } }),
        ).toBe(true);
        expect(
            isSessionConfigConflict({
                problem: { status: 400, code: "SESSION_CONFIG_OUT_OF_RANGE" },
            }),
        ).toBe(false);
        expect(isSessionConfigConflict(new Error("boom"))).toBe(false);
    });
});
