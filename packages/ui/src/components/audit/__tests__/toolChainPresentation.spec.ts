import { describe, expect, it } from "vitest";

import type { AuditEntry } from "@/types";

import {
    buildToolChain,
    classifyToolChainEntry,
    countToolChainSteps,
} from "../toolChainPresentation";

function entry(overrides: Partial<AuditEntry>): AuditEntry {
    return {
        type: "mcp_invocation",
        id: "entry-1",
        status: "success",
        ...overrides,
    };
}

describe("toolChainPresentation", () => {
    it("classifies search, load, call and reject from the existing row", () => {
        expect(classifyToolChainEntry(entry({ summary: "tool_search" }))).toBe("search");
        expect(classifyToolChainEntry(entry({ summary: "search_tools" }))).toBe("search");
        expect(classifyToolChainEntry(entry({ summary: "tool_load" }))).toBe("load");
        expect(classifyToolChainEntry(entry({ summary: "github__create_issue" }))).toBe("call");
        expect(
            classifyToolChainEntry(
                entry({
                    summary: "github__create_issue",
                    errorCode: "SCHEMA_FINGERPRINT_MISMATCH",
                }),
            ),
        ).toBe("reject");
        expect(
            classifyToolChainEntry(entry({ summary: "github__create_issue", status: "rejected" })),
        ).toBe("reject");
    });

    it("builds an ordered chain and carries query and fingerprint", () => {
        const steps = buildToolChain([
            entry({
                id: "b",
                summary: "github__create_issue",
                schemaFingerprint: "sha256:abc",
                createdAt: "2026-12-10T10:00:01Z",
            }),
            entry({
                id: "a",
                summary: "tool_search",
                searchQuery: "create issue",
                createdAt: "2026-12-10T10:00:00Z",
            }),
        ]);
        expect(steps.map((step) => step.kind)).toEqual(["search", "call"]);
        expect(steps[0].query).toBe("create issue");
        expect(steps[1].fingerprint).toBe("sha256:abc");
    });

    it("does not relabel non-MCP rows as calls", () => {
        expect(classifyToolChainEntry(entry({ type: "approval", summary: "tool_call" }))).toBe(
            "unknown",
        );
        expect(buildToolChain([entry({ type: "approval", id: "x" })])).toEqual([]);
    });

    it("counts every step kind, including reject", () => {
        const steps = buildToolChain([
            entry({ id: "1", summary: "tool_search", createdAt: "2026-12-10T10:00:00Z" }),
            entry({ id: "2", summary: "tool_load", createdAt: "2026-12-10T10:00:01Z" }),
            entry({ id: "3", summary: "github__create_issue", createdAt: "2026-12-10T10:00:02Z" }),
            entry({
                id: "4",
                summary: "github__create_issue",
                approved: false,
                createdAt: "2026-12-10T10:00:03Z",
            }),
        ]);
        expect(countToolChainSteps(steps)).toEqual({
            search: 1,
            load: 1,
            call: 1,
            reject: 1,
            unknown: 0,
        });
    });
});
