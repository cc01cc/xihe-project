import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import HarnessDshDetail from "../HarnessDshDetail.vue";
import { i18n } from "../../../../i18n";
import type { HarnessDshDetail as HarnessDshDetailView } from "../../lib/harnessHistoryWire";

const EVENT_REF = {
    sourceSeq: 7,
    eventType: "approval.asked",
    toolName: "shell",
    occurredAt: "2026-12-01T00:00:02Z",
    summary: "approval requested",
    dataJson: "{}",
    payloadTruncated: false,
};

const DSH: HarnessDshDetailView = {
    sourceSessionId: "session.v4/root",
    parentSessionId: "session.v4/parent",
    origin: "cli",
    delegationDepth: 2,
    formatVersion: 4,
    adapterVersion: "dsh-adapter/2",
    normalizedSchemaVersion: "harness-dsh-v4/1",
    title: "Root session",
    cwdLabel: "/work/project",
    startedAt: "2026-12-01T00:00:00Z",
    endedAt: "2026-12-01T01:00:00Z",
    agentPreset: "lead",
    completeness: "full",
    edges: [
        {
            parentSessionId: "session.v4/root",
            childSessionId: "session.v4/child",
            relationType: "delegated",
            depth: 1,
            sourceSeq: 3,
        },
    ],
    tasks: [
        {
            teamId: "team-1",
            taskId: "task-9",
            revision: 4,
            subject: "Ship the projection",
            description: "",
            status: "in_progress",
            ownerId: null,
            ownerName: null,
            blockedBy: "[]",
            writeScopes: "[]",
            sourceSeqFirst: 1,
            sourceSeqLast: 5,
            deleted: true,
        },
    ],
    todos: [
        {
            snapshotSeq: 11,
            position: 1,
            content: "Verify Postgres projection",
            status: "pending",
        },
    ],
    subagents: [
        {
            childSessionId: "session.v4/child",
            kind: "catalog",
            label: "worker",
            mode: "background",
            edgeMatched: true,
            sourceSeq: 3,
        },
    ],
    approvals: [
        {
            approvalId: "approval-1",
            asked: EVENT_REF,
            decided: null,
            paired: false,
        },
    ],
    jobs: [
        {
            jobId: null,
            registered: null,
            settled: null,
            paired: false,
        },
    ],
    diffs: [
        {
            ref: "diff:event-9",
            sourceSeq: 9,
            eventType: "tool.result",
            toolName: "apply_patch",
            occurredAt: "2026-12-01T00:00:09Z",
            summary: "patched",
            payloadTruncated: true,
        },
    ],
};

function mountDetail(dsh: HarnessDshDetailView | null) {
    return mount(HarnessDshDetail, {
        props: { dsh, unavailableReason: null },
        global: { plugins: [i18n] },
    });
}

describe("HarnessDshDetail", () => {
    it("renders the real DSH v4 projection sections", () => {
        const wrapper = mountDetail(DSH);

        expect(wrapper.find('[data-testid="harness-dsh-tree"]').text()).toContain(
            "session.v4/child",
        );
        expect(wrapper.find('[data-testid="harness-dsh-tree"]').text()).toContain("depth 1");
        expect(wrapper.find('[data-testid="harness-dsh-tasks"]').text()).toContain("墓碑");
        expect(wrapper.find('[data-testid="harness-dsh-tasks"]').text()).toContain("4");
        expect(wrapper.find('[data-testid="harness-dsh-todos"]').text()).toContain("11");
        expect(wrapper.find('[data-testid="harness-dsh-subagents"]').text()).toContain("worker");
        expect(wrapper.find('[data-testid="harness-dsh-approvals"]').text()).toContain("未配对");
        expect(wrapper.find('[data-testid="harness-dsh-jobs"]').text()).toContain("未配对");
        expect(wrapper.find('[data-testid="harness-dsh-diffs"]').text()).toContain("diff:event-9");
        expect(wrapper.find('[data-testid="harness-dsh-diffs"]').text()).toContain("truncated");
    });

    it("shows an explicit unavailable state instead of an empty projection", () => {
        const wrapper = mountDetail(null);

        expect(wrapper.find('[data-testid="harness-dsh-unavailable"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="harness-dsh-tree"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="harness-dsh-tasks"]').exists()).toBe(false);
    });
});
