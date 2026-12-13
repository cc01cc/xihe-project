import { describe, it, expect, vi } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import ToolCallCard from "../components/ToolCallCard.vue";
import type * as apiModule from "../../../../composables/api";

const { getJobOutput, cancelJob, getRunTrace } = vi.hoisted(() => ({
    getJobOutput: vi.fn<typeof apiModule.api.getJobOutput>(),
    cancelJob: vi.fn<typeof apiModule.api.cancelJob>(),
    getRunTrace: vi.fn<typeof apiModule.api.getRunTrace>(),
}));
vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getJobOutput,
            cancelJob,
            getRunTrace,
        },
    };
});

const i18n = createI18n({
    legacy: false,
    locale: "en",
    messages: {
        en: {
            chat: {
                toolStatus: {
                    pending: "Pending",
                    running: "Running",
                    completed: "Completed",
                    failed: "Failed",
                    approved: "Approved",
                    rejected: "Rejected",
                    refused: "Refused",
                    noGrant: "No permission",
                },
                // refusal presentation keys.
                toolRefusedTitle: "This call was refused and never ran",
                toolRefusedGeneric: "The tool call was refused; nothing was executed",
                toolRefusedCodeLabel: "Reason code:",
                toolRefusedHint: "Adjust the task or retry later",
                toolRefusalDelegationLimit: "The delegation budget is exhausted",
                toolRefusalSpawnFailed: "Spawning the child task failed",
                // grant-denial copy + its actionable exit.
                toolRefusalGrantDenied:
                    "The current agent lacks the permission this tool needs, so the call did not run.",
                toolRefusalGrantDeniedHint:
                    "Grant the needed permission, then continue in a new session",
                toolGrantContext: "Tool: {tool}",
                approve: "Approve",
                reject: "Reject",
                toolDiagnosticsTitle: "Diagnostics",
                toolDiagnosticsSummary: "{total} total, {shown} shown",
                toolDiagnosticsMore: "{count} more",
                toolRawOutput: "Raw output",
                copy: "Copy",
                copied: "Copied",
                toolCard: { truncated: "Output truncated" },
                jobOutputTitle: "Background job output",
                jobOutputLoad: "View output",
                jobOutputReload: "Reload",
                jobOutputMore: "Load more",
                jobOutputEmpty: "(no output yet)",
                jobOutputTruncated: "Output reached the 1 MiB cap",
                jobOutputLost: "Job output is no longer available",
                jobOutputExpired: "Job output expired",
                jobOutputUnavailable: "Runtime unavailable",
                jobCancelButton: "Cancel this job",
                jobCancelHint: "Only this job is terminated; the conversation continues",
                jobCancelConfirmHint:
                    "Cancel this job ({jobId})? Its output is kept and the run continues.",
                jobCancelConfirm: "Confirm cancel",
                jobCancelBack: "Back",
                jobCancelPending: "Cancelling…",
                jobCancelDone: "Cancelled: the job was terminated; this conversation continues.",
                jobCancelOrphaned: "The job is gone; the archive was closed as orphaned.",
                jobCancelUnconfirmed:
                    "Cancellation unconfirmed: the process may still be running; retry later",
                jobCancelUnavailable: "Runtime is temporarily unavailable; try again later",
                jobStatus: {
                    running: "Running",
                    succeeded: "Succeeded",
                    cancelled: "Cancelled",
                    timeout: "Timeout",
                    orphaned: "Orphaned",
                },
            },
            common: {
                shortIdCopyAria: "Copy short ID",
                shortIdCopyFullAria: "Copy full UUID",
                retry: "Retry",
            },
            errors: {
                technicalDetail: "Technical details",
                errorCodeLabel: "Error code",
                recoveryToolGrantDenied:
                    "This tool call did not run: the current agent lacks the permission this tool needs.",
                recoveryGrantAction: "Grant permission",
                recoveryGrantAlternative:
                    "If you cannot grant permission, ask a workspace administrator.",
                recoveryNewSession: "Granted, continue in a new session",
            },
            auditPanels: {
                openTrace: "Show execution trace",
                traceTitle: "Execution trace",
                traceLoading: "Loading execution trace…",
                traceEmpty: "This record has no execution trace events.",
                detailFailed: "Execution trace failed to load",
            },
        },
    },
});
i18n.global.mergeLocaleMessage("en", {
    chat: {
        waitingOnChild: "Waiting for child task",
        derivedStateUnnamedChild: "Child session",
        derivedStateStatus: { running: "Running" },
        toolStatus: { cancelled: "Cancelled" },
    },
});

function mountCard(props: any) {
    return mount(ToolCallCard, { props, global: { plugins: [i18n] } });
}

function makeToolCall(overrides = {}) {
    return {
        id: "tc-1",
        name: "read_file",
        arguments: JSON.stringify({ path: "/test.txt" }),
        status: "running",
        startedAt: new Date().toISOString(),
        ...overrides,
    };
}

describe("ToolCallCard entity refs", () => {
    const WORKSPACE = "11111111-1111-4111-8111-111111111111",
        TASK = "22222222-2222-4222-8222-222222222222",
        DECISION = "33333333-3333-4333-8333-333333333333",
        CALENDAR = "calendar-event-1",
        SESSION = "44444444-4444-4444-8444-444444444444",
        RUN = "55555555-5555-4555-8555-555555555555";

    it("renders every known kind as a real link through the shared entity routes", () => {
        const wrapper = mountCard({
            sessionId: SESSION,
            toolCall: makeToolCall({
                entityRefs: [
                    { kind: "task", id: TASK, workspaceId: WORKSPACE, label: "Fix login" },
                    {
                        kind: "decision",
                        id: DECISION,
                        workspaceId: WORKSPACE,
                        label: "Use JWT",
                    },
                    { kind: "calendar", id: CALENDAR, workspaceId: WORKSPACE, label: "Review" },
                    {
                        kind: "session",
                        id: SESSION,
                        workspaceId: WORKSPACE,
                        label: "Parent session",
                    },
                    { kind: "run", id: RUN, workspaceId: WORKSPACE, label: "Run 12" },
                ],
            }),
        });

        const links = wrapper.findAll('[data-testid="tool-entity-ref-link"]');
        expect(links).toHaveLength(5);
        expect(links.map((link) => link.attributes("href"))).toEqual([
            `/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`,
            `/workbench/${WORKSPACE}/decisions?focus=decision:${DECISION}`,
            `/calendar?workspaceId=${WORKSPACE}&focus=calendar%3A${CALENDAR}`,
            `/workbench/${WORKSPACE}/session/${SESSION}?focus=session:${SESSION}`,
            `/workbench/${WORKSPACE}/session/${SESSION}?focus=run:${RUN}`,
        ]);
        expect(links.every((link) => !link.attributes("href")?.includes("/api/"))).toBe(true);
    });

    it("keeps a run without a parent session and an unknown kind as plain text", () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({
                entityRefs: [
                    { kind: "run", id: RUN, label: "Detached run" },
                    { kind: "workflow", id: "workflow-1", label: "Workflow one" },
                ],
            }),
        });

        const text = wrapper.findAll('[data-testid="tool-entity-ref-text"]');
        expect(text.map((item) => item.text())).toEqual(["Detached run", "Workflow one"]);
        expect(wrapper.find('[data-testid="tool-entity-ref-link"]').exists()).toBe(false);
    });

    it("recovers refs from the persisted JSON result after a refresh", () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({
                result: JSON.stringify({
                    entityRefs: [
                        {
                            kind: "task",
                            id: TASK,
                            workspaceId: WORKSPACE,
                            label: "Snapshotted task",
                        },
                    ],
                }),
            }),
        });

        const link = wrapper.get('[data-testid="tool-entity-ref-link"]');
        expect(link.text()).toContain("Snapshotted task");
        expect(link.attributes("href")).toBe(`/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`);
    });

    it("drops malformed refs without hiding the tool card", () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({
                entityRefs: [
                    { kind: "task", id: "../../etc/passwd" },
                    { kind: "task", id: TASK, workspaceId: "/tmp/ws", label: "Missing workspace" },
                ],
            }),
        });

        expect(wrapper.find('[data-testid="tool-card"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="tool-entity-ref-link"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="tool-entity-ref-text"]').text()).toBe(
            "Missing workspace",
        );
    });
});
