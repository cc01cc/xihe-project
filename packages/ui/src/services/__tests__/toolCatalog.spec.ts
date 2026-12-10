import { describe, expect, it } from "vitest";

import {
    groupToolsByNamespace,
    localizedToolDescription,
    localizedToolName,
    parseCatalogMetadata,
    toolLoadPolicy,
    toolNamespace,
    toolRisk,
    type ToolCatalogEntry,
} from "../toolCatalog";

function entry(overrides: Partial<ToolCatalogEntry>): ToolCatalogEntry {
    return {
        id: "read_file",
        displayName: "read_file",
        description: "",
        ...overrides,
    };
}

describe("toolCatalog", () => {
    it("derives the MCP namespace from the issued id and falls back to builtin", () => {
        expect(toolNamespace({ id: "github__search_issues" })).toBe("github");
        expect(toolNamespace({ id: "read_file" })).toBe("builtin");
        expect(toolNamespace({ id: "github__search_issues", namespace: "mcp:github" })).toBe(
            "mcp:github",
        );
    });

    it("prefers alwaysLoad over deferred; absent metadata is eager", () => {
        expect(toolLoadPolicy({})).toBe("eager");
        expect(toolLoadPolicy({ loading: "deferred" })).toBe("deferred");
        expect(toolLoadPolicy({ loading: "deferred", alwaysLoad: true })).toBe("alwaysLoad");
        expect(toolLoadPolicy({ loading: "eager" })).toBe("eager");
    });

    it("normalizes risk and never guesses a declared-but-foreign level", () => {
        expect(toolRisk({})).toBe("unknown");
        expect(toolRisk({ risk: "HIGH" })).toBe("high");
        expect(toolRisk({ risk: "critical" })).toBe("critical");
        expect(toolRisk({ risk: "unknown-level" })).toBe("unknown");
    });

    it("groups by namespace with stable ordering", () => {
        const tools = [
            entry({ id: "github__search_issues" }),
            entry({ id: "read_file" }),
            entry({ id: "github__create_issue" }),
            entry({ id: "slack__post" }),
        ];
        const groups = groupToolsByNamespace(tools);
        expect(groups.map((group) => group.namespace)).toEqual(["builtin", "github", "slack"]);
        expect(groups[1].tools.map((tool) => tool.id)).toEqual([
            "github__create_issue",
            "github__search_issues",
        ]);
    });

    it("prefers declared Chinese copy, then displayName, then the id", () => {
        expect(localizedToolName(entry({ displayName: "Read file" }))).toBe("Read file");
        expect(
            localizedToolName(
                entry({ displayName: "Read file", displayNameI18n: { zh: "读取文件" } }),
            ),
        ).toBe("读取文件");
        expect(localizedToolName(entry({ displayName: "" }))).toBe("read_file");
        expect(
            localizedToolDescription(
                entry({ description: "desc", descriptionI18n: { zh: "说明" } }),
            ),
        ).toBe("说明");
    });

    it("parses the CP _meta xihe/catalog envelope and tolerates a missing one", () => {
        expect(parseCatalogMetadata({})).toEqual({});
        expect(parseCatalogMetadata({ _meta: { other: {} } })).toEqual({});
        expect(
            parseCatalogMetadata({
                name: "github__create_issue",
                _meta: {
                    "xihe/catalog": {
                        namespace: "mcp:github",
                        loading: "deferred",
                        alwaysLoad: false,
                        risk: "high",
                        displayName: { en: "Create issue", zh: "创建 issue" },
                        description: { en: "Create one", zh: "创建一个 issue" },
                    },
                },
            }),
        ).toEqual({
            namespace: "mcp:github",
            loading: "deferred",
            alwaysLoad: false,
            risk: "high",
            displayNameI18n: { en: "Create issue", zh: "创建 issue" },
            descriptionI18n: { en: "Create one", zh: "创建一个 issue" },
        });
    });
});
