import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";

import { i18n } from "../../../i18n";
import type { AuditEntry } from "@/types";
import ToolChainPanel from "../ToolChainPanel.vue";

function entry(overrides: Partial<AuditEntry>): AuditEntry {
    return {
        type: "mcp_invocation",
        id: "entry-1",
        status: "success",
        ...overrides,
    };
}

function mountPanel(entries: AuditEntry[] = [], loading = false) {
    return mount(ToolChainPanel, {
        props: { entries, loading },
        global: { plugins: [i18n] },
    });
}

describe("ToolChainPanel (task-2229)", () => {
    it("renders search, load, call and reject with countable kinds", () => {
        const wrapper = mountPanel([
            entry({
                id: "1",
                summary: "tool_search",
                searchQuery: "create issue",
                createdAt: "2026-12-10T10:00:00Z",
            }),
            entry({ id: "2", summary: "tool_load", createdAt: "2026-12-10T10:00:01Z" }),
            entry({
                id: "3",
                summary: "github__create_issue",
                schemaFingerprint: "sha256:abc",
                createdAt: "2026-12-10T10:00:02Z",
            }),
            entry({
                id: "4",
                summary: "github__create_issue",
                status: "rejected",
                errorCode: "SCHEMA_FINGERPRINT_MISMATCH",
                createdAt: "2026-12-10T10:00:03Z",
            }),
        ]);

        expect(wrapper.get('[data-testid="tool-chain-count-search"]').text()).toContain("1");
        expect(wrapper.get('[data-testid="tool-chain-count-reject"]').text()).toContain("1");
        expect(wrapper.get('[data-testid="tool-chain-step-4"]').attributes("data-step-kind")).toBe(
            "reject",
        );
        // The shared `i18n` instance defaults to zh-Hans; assert the localized copy, not English.
        expect(wrapper.text()).toContain("检索词：create issue");
        expect(wrapper.text()).toContain("架构指纹：sha256:abc");
        expect(wrapper.text()).toContain("原因：SCHEMA_FINGERPRINT_MISMATCH");
        expect(wrapper.text()).not.toContain("entry-1");
    });

    it("distinguishes an empty chain and a loading chain", () => {
        const empty = mountPanel([]);
        expect(empty.find('[data-testid="tool-chain-empty"]').exists()).toBe(true);

        const loading = mountPanel([], true);
        expect(loading.find('[data-testid="tool-chain-loading"]').exists()).toBe(true);
        expect(loading.find('[data-testid="tool-chain-empty"]').exists()).toBe(false);
    });

    it("shows a structured bridge search as a digest and marks legacy rows", () => {
        const wrapper = mountPanel([
            entry({
                id: "bridge-1",
                type: "tool_bridge",
                summary: "tool_search",
                decisionKind: "ok",
                searchQueryHash: "digest-abc",
                createdAt: "2026-12-10T10:00:00Z",
            }),
            entry({
                id: "legacy-1",
                summary: "github__create_issue",
                createdAt: "2026-12-10T10:00:01Z",
            }),
        ]);

        expect(wrapper.text()).toContain("检索词摘要：digest-abc");
        expect(wrapper.text()).toContain("由调用记录推断");
    });
});
