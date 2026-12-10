import { describe, it, expect, vi, beforeEach } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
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
                // PLAN-0649 M3: refusal presentation keys.
                toolRefusedTitle: "This call was refused and never ran",
                toolRefusedGeneric: "The tool call was refused; nothing was executed",
                toolRefusedCodeLabel: "Reason code:",
                toolRefusedHint: "Adjust the task or retry later",
                toolRefusalDelegationLimit: "The delegation budget is exhausted",
                toolRefusalSpawnFailed: "Spawning the child task failed",
                // task-54: grant-denial copy + its actionable exit.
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

async function expandCard(wrapper: ReturnType<typeof mountCard>): Promise<void> {
    const toggle = wrapper.find('[data-testid="tool-card-toggle"]');
    if (toggle.attributes("aria-expanded") === "false") await toggle.trigger("click");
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

function makeDiagnostics(count = 5) {
    return {
        items: Array.from({ length: count }, (_, index) => ({
            file: `src/file-${index}.ts`,
            line: index + 1,
            column: 2,
            severity: index === 0 ? "error" : index === 1 ? "warning" : "note",
            kind: "compile",
            message: `problem ${index}`,
            confidence: "high",
        })),
        total: count,
        confidence: "high",
    };
}

describe("ToolCallCard", () => {
    it("renders tool name", () => {
        const wrapper = mountCard({ toolCall: makeToolCall() });
        expect(wrapper.text()).toContain("read_file");
    });

    it("shows a child wait badge only from the durable waiting-on projection", () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({
                waitingOn: { childRunId: "child-run-1", name: null, status: "running" },
            }),
        });

        expect(wrapper.get('[data-testid="tool-call-waiting-on"]').text()).toContain(
            "Waiting for child task",
        );
        expect(wrapper.get('[data-testid="tool-call-waiting-on"]').text()).toContain(
            "Child session",
        );
        expect(wrapper.get('[data-testid="tool-call-waiting-status"]').text()).toContain("Running");
        expect(wrapper.text()).not.toContain("child-run-1");
    });

    it("shows duration when completed", () => {
        const startedAt = new Date(Date.now() - 1500).toISOString(),
            completedAt = new Date().toISOString(),
            wrapper = mountCard({
                toolCall: makeToolCall({ status: "completed", startedAt, completedAt }),
            });
        expect(wrapper.text()).toMatch(/\d+\.?\d*s/);
    });

    it("renders running tools through the motion primitive with live elapsed time", () => {
        const startedAt = new Date(Date.now() - 1500).toISOString();
        const wrapper = mountCard({
            toolCall: makeToolCall({ status: "running", startedAt }),
        });

        expect(wrapper.find('[data-motion-state="running"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="process-row-meta"]').text()).toMatch(/\d+\.?\d*s/);
    });

    it("renders a cancelled tool call as terminal rather than running", () => {
        const wrapper = mountCard({ toolCall: makeToolCall({ status: "cancelled" }) });

        expect(wrapper.text()).toContain("Cancelled");
        expect(wrapper.find('[data-motion-state="running"]').exists()).toBe(false);
    });

    it("emits approve when approve button clicked", async () => {
        const wrapper = mountCard({ toolCall: makeToolCall({ status: "pending" }) });
        await wrapper
            .findAll("button")
            .filter((b) => b.text() === "Approve")[0]
            ?.trigger("click");
        expect(wrapper.emitted("approve")).toBeTruthy();
    });

    it("emits reject when reject button clicked", async () => {
        const wrapper = mountCard({ toolCall: makeToolCall({ status: "pending" }) });
        await wrapper
            .findAll("button")
            .filter((b) => b.text() === "Reject")[0]
            ?.trigger("click");
        expect(wrapper.emitted("reject")).toBeTruthy();
    });

    it("shows error message when present", async () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({ status: "failed", error: "Connection refused" }),
        });
        expect(wrapper.text()).toContain("Connection refused");
    });

    it("renders the failure cause, code, retry and audit entrances on one visible line", async () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({
                status: "failed",
                error: "Upstream tool timed out after 30s",
                errorCode: "TOOL_TIMEOUT",
            }),
            runId: "run-1",
            canRetry: true,
        });

        const line = wrapper.get('[data-testid="tool-failure-line"]');
        expect(line.text()).toContain("Upstream tool timed out after 30s");
        expect(wrapper.get('[data-testid="tool-failure-code"]').text()).toBe("TOOL_TIMEOUT");
        expect(wrapper.find('[data-testid="tool-failure-retry"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="tool-failure-audit"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="tool-audit"]').exists()).toBe(false);

        await wrapper.get('[data-testid="tool-failure-retry"]').trigger("click");
        expect(wrapper.emitted("retry")?.[0]).toEqual(["tc-1"]);

        getRunTrace.mockResolvedValueOnce({
            events: [
                {
                    eventId: "context_event:tool-failed",
                    occurredAt: "2026-12-10T01:00:00.000Z",
                    source: "context_event",
                    kind: "agent.tool",
                    status: "failed",
                    durationMs: 30_000,
                    toolName: "read_file",
                    providerId: null,
                    modelId: null,
                    errorCode: "TOOL_TIMEOUT",
                    usage: null,
                    references: { toolCallId: "tc-1" },
                },
            ],
            nextCursor: null,
        } as never);
        await wrapper.get('[data-testid="tool-failure-audit"]').trigger("click");
        await flushPromises();
        expect(getRunTrace).toHaveBeenCalledWith("run-1", { limit: 100 });
        expect(wrapper.get('[data-testid="tool-audit-event"]').text()).toContain("TOOL_TIMEOUT");
    });

    it("truncates result longer than 2000 chars", async () => {
        const result = "x".repeat(2500),
            wrapper = mountCard({ toolCall: makeToolCall({ status: "completed", result }) });
        await wrapper.find("button").trigger("click");
        expect(wrapper.text()).toContain("truncated");
    });

    it("marks a durable projection truncated even when the preview is short (task-988)", async () => {
        // The Agent bounded the body at the durable/projection layer; the card must not
        // rely on its own 2000-char heuristic to tell the user the result was cut.
        const wrapper = mountCard({
            toolCall: makeToolCall({
                status: "completed",
                result: "head\n[truncated: first 3800 of 9000 chars]",
                resultTruncated: true,
                resultBytes: 120_000,
            }),
        });
        await wrapper.find("button").trigger("click");

        expect(wrapper.find('[data-testid="tool-result-truncated"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("truncated");
        expect(wrapper.text()).toContain("120000");
    });

    it("keeps the legacy collapsed card when there are no diagnostics", () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({ status: "completed", result: "done" }),
        });
        expect(wrapper.find('[data-testid="tool-diagnostics"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="raw-output-toggle"]').exists()).toBe(false);
        expect(wrapper.text()).not.toContain("done");
    });

    it("auto-expands and shows the first three diagnostics with the count summary", () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({ status: "completed", diagnostics: makeDiagnostics(5) }),
        });

        expect(wrapper.find('[data-testid="tool-diagnostics"]').exists()).toBe(true);
        expect(wrapper.findAll('[data-testid^="diagnostic-item-"]')).toHaveLength(3);
        expect(wrapper.text()).toContain("src/file-0.ts:1:2");
        expect(wrapper.text()).toContain("problem 0");
        expect(wrapper.text()).toContain("5 total, 5 shown");
        expect(wrapper.find('[data-testid="diagnostics-more"]').text()).toContain("2 more");
        expect(wrapper.find('[data-testid="diagnostics-more"]').attributes("aria-expanded")).toBe(
            "false",
        );
    });

    it("reveals all diagnostics when the more button is clicked", async () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({ status: "completed", diagnostics: makeDiagnostics(5) }),
        });

        await wrapper.find('[data-testid="diagnostics-more"]').trigger("click");

        expect(wrapper.findAll('[data-testid^="diagnostic-item-"]')).toHaveLength(5);
        expect(wrapper.find('[data-testid="diagnostics-more"]').exists()).toBe(false);
    });

    it("does not show the more button for three or fewer diagnostics", () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({ status: "completed", diagnostics: makeDiagnostics(3) }),
        });
        expect(wrapper.find('[data-testid="diagnostics-more"]').exists()).toBe(false);
        expect(wrapper.findAll('[data-testid^="diagnostic-item-"]')).toHaveLength(3);
    });

    it("keeps the raw output collapsed behind its own toggle", async () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({
                status: "completed",
                result: "raw failure output",
                diagnostics: makeDiagnostics(1),
            }),
        });

        const toggle = wrapper.find('[data-testid="raw-output-toggle"]');
        expect(toggle.attributes("aria-expanded")).toBe("false");
        expect(wrapper.text()).not.toContain("raw failure output");

        await toggle.trigger("click");

        expect(toggle.attributes("aria-expanded")).toBe("true");
        expect(wrapper.text()).toContain("raw failure output");
    });

    it("uses the destructive color for errors and a muted color for warnings and notes", () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({ status: "completed", diagnostics: makeDiagnostics(3) }),
        });

        expect(wrapper.find('[data-testid="diagnostic-item-0"] .text-destructive').exists()).toBe(
            true,
        );
        expect(
            wrapper.find('[data-testid="diagnostic-item-1"] .text-muted-foreground').exists(),
        ).toBe(true);
        expect(
            wrapper.find('[data-testid="diagnostic-item-2"] .text-muted-foreground').exists(),
        ).toBe(true);
    });
});

describe("ToolCallCard job output (PLAN-0344)", () => {
    beforeEach(() => {
        getJobOutput.mockReset();
    });

    function jobToolCall(overrides = {}) {
        return makeToolCall({
            name: "start_background_process",
            status: "running",
            jobSummary: {
                jobId: "job-1",
                workspaceId: "ws-1",
                status: "running",
                toolName: "start_background_process",
                scope: "session",
            },
            ...overrides,
        });
    }

    it("renders job panel and pages output by byte cursor", async () => {
        getJobOutput
            .mockResolvedValueOnce({
                jobId: "job-1",
                stream: "stdout",
                offset: 0,
                nextOffset: 6,
                sizeBytes: 12,
                truncated: false,
                data: "line1\n",
                jobStatus: "running",
            })
            .mockResolvedValueOnce({
                jobId: "job-1",
                stream: "stdout",
                offset: 6,
                nextOffset: 12,
                sizeBytes: 12,
                truncated: false,
                data: "line2\n",
                jobStatus: "running",
            });

        const wrapper = mountCard({ toolCall: jobToolCall() });
        await expandCard(wrapper);

        expect(wrapper.find('[data-testid="job-output-panel"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="job-status"]').text()).toBe("Running");

        await wrapper.find('[data-testid="job-output-load"]').trigger("click");
        await flushPromises();
        expect(getJobOutput).toHaveBeenCalledWith(
            "ws-1",
            "job-1",
            expect.objectContaining({ offset: 0 }),
        );
        expect(wrapper.find('[data-testid="job-output-data"]').text()).toContain("line1");

        await wrapper.find('[data-testid="job-output-more"]').trigger("click");
        await flushPromises();
        expect(getJobOutput).toHaveBeenLastCalledWith(
            "ws-1",
            "job-1",
            expect.objectContaining({ offset: 6 }),
        );
        expect(wrapper.find('[data-testid="job-output-data"]').text()).toContain("line2");
        expect(wrapper.find('[data-testid="job-output-more"]').exists()).toBe(false);
    });

    it("maps terminal failures to explicit messages", async () => {
        const { ApiError } = await import("../../../../composables/api");
        getJobOutput.mockRejectedValueOnce(
            new ApiError({
                type: "https://xihe.dev/problems/output-expired",
                title: "Conflict",
                status: 409,
                detail: "output expired",
                code: "JOB_OUTPUT_EXPIRED",
                requestId: "req-1",
            }),
        );

        const wrapper = mountCard({
            toolCall: jobToolCall({
                status: "completed",
                jobSummary: {
                    jobId: "job-1",
                    workspaceId: "ws-1",
                    status: "succeeded",
                    toolName: "start_background_process",
                },
            }),
        });
        await expandCard(wrapper);
        await wrapper.find('[data-testid="job-output-load"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="job-output-error"]').text()).toContain("expired");
    });

    it("hides the panel for non-job tools without a summary", async () => {
        const wrapper = mountCard({ toolCall: makeToolCall({ status: "completed" }) });
        await expandCard(wrapper);
        expect(wrapper.find('[data-testid="job-output-panel"]').exists()).toBe(false);
    });
});

describe("ToolCallCard job cancel (PLAN-0366 T2.2)", () => {
    beforeEach(() => {
        cancelJob.mockReset();
        getJobOutput.mockReset();
    });

    function jobToolCall(overrides = {}) {
        return makeToolCall({
            name: "start_background_process",
            status: "running",
            jobSummary: {
                jobId: "job-1",
                workspaceId: "ws-1",
                status: "running",
                toolName: "start_background_process",
                scope: "session",
            },
            ...overrides,
        });
    }

    async function expandJobCard(props: any) {
        const wrapper = mountCard(props);
        await expandCard(wrapper);
        return wrapper;
    }

    it("only enables the cancel button for a running job", async () => {
        const running = await expandJobCard({ toolCall: jobToolCall() });
        expect(
            running.find('[data-testid="job-cancel-button"]').attributes("disabled"),
        ).toBeUndefined();

        const terminal = await expandJobCard({
            toolCall: jobToolCall({
                status: "completed",
                jobSummary: { jobId: "job-1", workspaceId: "ws-1", status: "succeeded" },
            }),
        });
        expect(
            terminal.find('[data-testid="job-cancel-button"]').attributes("disabled"),
        ).toBeDefined();
    });

    it("requires a second confirmation before calling the endpoint", async () => {
        cancelJob.mockResolvedValue({
            jobId: "job-1",
            status: "cancelled",
            changed: true,
        });
        const wrapper = await expandJobCard({ toolCall: jobToolCall() });

        await wrapper.find('[data-testid="job-cancel-button"]').trigger("click");
        expect(cancelJob).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="job-cancel-confirm-hint"]').text()).toContain("job-1");

        await wrapper.find('[data-testid="job-cancel-back"]').trigger("click");
        expect(wrapper.find('[data-testid="job-cancel-confirm"]').exists()).toBe(false);

        await wrapper.find('[data-testid="job-cancel-button"]').trigger("click");
        await wrapper.find('[data-testid="job-cancel-confirm"]').trigger("click");
        await flushPromises();

        expect(cancelJob).toHaveBeenCalledWith("ws-1", "job-1");
        expect(wrapper.find('[data-testid="job-status"]').text()).toBe("Cancelled");
        expect(wrapper.find('[data-testid="job-cancel-success"]').text()).toContain("Cancelled");
    });

    it("blocks repeat submissions while the request is pending", async () => {
        cancelJob.mockReturnValue(new Promise(() => {}));
        const wrapper = await expandJobCard({ toolCall: jobToolCall() });

        await wrapper.find('[data-testid="job-cancel-button"]').trigger("click");
        await wrapper.find('[data-testid="job-cancel-confirm"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="job-cancel-pending"]').exists()).toBe(true);
        expect(
            wrapper.find('[data-testid="job-cancel-button"]').attributes("disabled"),
        ).toBeDefined();
        expect(cancelJob).toHaveBeenCalledTimes(1);
    });

    it("maps JOB_CANCEL_UNCONFIRMED to an explicit retryable message and keeps the status", async () => {
        const { ApiError } = await import("../../../../composables/api");
        cancelJob.mockRejectedValueOnce(
            new ApiError({
                type: "https://xihe.dev/problems/job-cancel-unconfirmed",
                title: "Bad Gateway",
                status: 502,
                detail: "unconfirmed",
                code: "JOB_CANCEL_UNCONFIRMED",
                requestId: "req-1",
            }),
        );
        const wrapper = await expandJobCard({ toolCall: jobToolCall() });

        await wrapper.find('[data-testid="job-cancel-button"]').trigger("click");
        await wrapper.find('[data-testid="job-cancel-confirm"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="job-cancel-error"]').text()).toContain("unconfirmed");
        expect(wrapper.find('[data-testid="job-status"]').text()).toBe("Running");
        // 失败后按钮回到可重试状态
        expect(
            wrapper.find('[data-testid="job-cancel-button"]').attributes("disabled"),
        ).toBeUndefined();
    });

    it("maps RUNTIME_UNAVAILABLE to the unavailable message", async () => {
        const { ApiError } = await import("../../../../composables/api");
        cancelJob.mockRejectedValueOnce(
            new ApiError({
                type: "https://xihe.dev/problems/runtime-unavailable",
                title: "Bad Gateway",
                status: 502,
                detail: "unreachable",
                code: "RUNTIME_UNAVAILABLE",
                requestId: "req-2",
            }),
        );
        const wrapper = await expandJobCard({ toolCall: jobToolCall() });

        await wrapper.find('[data-testid="job-cancel-button"]').trigger("click");
        await wrapper.find('[data-testid="job-cancel-confirm"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="job-cancel-error"]').text()).toContain(
            "temporarily unavailable",
        );
    });
});

describe("ToolCallCard refusal presentation (PLAN-0649 M3)", () => {
    const UNSAFE_PLACEHOLDER =
        "Tool result withheld from durable history because no checkpoint-safe output schema is registered.";

    function refusedCall(overrides = {}) {
        return makeToolCall({
            name: "spawn_agent",
            status: "failed",
            refusalCode: "DELEGATION_LIMIT_EXCEEDED",
            result: UNSAFE_PLACEHOLDER,
            ...overrides,
        });
    }

    it("shows the refusal in the collapsed row instead of a completed status", () => {
        const wrapper = mountCard({ toolCall: refusedCall() });
        const header = wrapper.get('[data-testid="tool-card-toggle"]').text();

        expect(header).toContain("Refused");
        expect(header).not.toContain("Completed");
        // Red tone comes from the failed palette, not from a new colour token.
        // task-86: 断言的是**具体档位**而不是「某种红」——档位一漂回浅档，本行即红。
        // 为什么是 -700 而不是 -500：判据按 task-86 的对比度探针（逐层 over() 合成底面）
        // 复算，此处不复制读数（D-1767：无机器判据的数不落文件）。
        expect(wrapper.get('[data-testid="tool-card-toggle"]').html()).toContain("text-red-700");
    });

    it("renders one refusal line plus the reason code when expanded", async () => {
        const wrapper = mountCard({ toolCall: refusedCall() });
        await expandCard(wrapper);

        const block = wrapper.get('[data-testid="tool-refusal"]');
        expect(block.text()).toContain("This call was refused and never ran");
        expect(block.text()).toContain("The delegation budget is exhausted");
        expect(block.text()).toContain("Adjust the task or retry later");
        expect(wrapper.get('[data-testid="tool-refusal-code"]').text()).toBe(
            "DELEGATION_LIMIT_EXCEEDED",
        );
    });

    it("falls back to generic copy but still shows the raw code for an unmapped one", async () => {
        const wrapper = mountCard({
            toolCall: refusedCall({ refusalCode: "SOME_FUTURE_CODE" }),
        });
        await expandCard(wrapper);

        const block = wrapper.get('[data-testid="tool-refusal"]');
        expect(block.text()).toContain("The tool call was refused");
        expect(wrapper.get('[data-testid="tool-refusal-code"]').text()).toBe("SOME_FUTURE_CODE");
    });

    it("gives TOOL_GRANT_DENIED its own reason and an actionable exit (task-54)", async () => {
        // The defect this pins: TOOL_GRANT_DENIED had no entry in the code→copy map, so
        // the user got the generic "adjust the task or retry later" line — advice that
        // cannot work, because the permission itself is missing.
        const wrapper = mountCard({
            toolCall: refusedCall({ refusalCode: "TOOL_GRANT_DENIED" }),
        });
        await expandCard(wrapper);

        const block = wrapper.get('[data-testid="tool-refusal"]');
        expect(block.text()).toContain("lacks the permission this tool needs");
        expect(block.text()).toContain("continue in a new session");
        // The generic hint must be gone: it would tell the user to do something impossible.
        expect(block.text()).not.toContain("Adjust the task or retry later");
        expect(wrapper.text()).not.toContain("TOOL_GRANT_DENIED");
        await wrapper.get('[data-testid="tool-refusal-recovery-detail-toggle"]').trigger("click");
        expect(wrapper.get('[data-testid="tool-refusal-recovery-code"]').text()).toBe(
            "TOOL_GRANT_DENIED",
        );
        expect(wrapper.get('[data-testid="tool-refusal-recovery-action-repair"]').text()).toBe(
            "Grant permission",
        );
        await wrapper.get('[data-testid="tool-refusal-recovery-action-repair"]').trigger("click");
        expect(wrapper.emitted("recover")).toEqual([["repair"]]);
        await wrapper
            .get('[data-testid="tool-refusal-recovery-action-new-session"]')
            .trigger("click");
        expect(wrapper.emitted("recover")).toEqual([["repair"], ["new-session"]]);
        // D-1708: "no permission" must not read as the same conclusion as "awaiting approval".
        expect(wrapper.get('[data-testid="tool-card-toggle"]').text()).toContain("No permission");
        expect(wrapper.get('[data-testid="tool-card-toggle"]').text()).not.toContain("Refused");
    });

    it("treats a refusal as failed even when the wire status is still completed", () => {
        // Mixed-version case: an older Agent (or a pre-M2 snapshot) still says completed.
        const wrapper = mountCard({
            toolCall: refusedCall({
                status: "completed",
                refusalCode: "DELEGATION_LIMIT_EXCEEDED",
            }),
        });
        const header = wrapper.get('[data-testid="tool-card-toggle"]');

        expect(header.text()).toContain("Refused");
        expect(header.text()).not.toContain("Completed");
        expect(header.html()).toContain("text-red-700");
    });

    it("keeps a normal completed card free of any refusal block", async () => {
        const wrapper = mountCard({
            toolCall: makeToolCall({ status: "completed", result: UNSAFE_PLACEHOLDER }),
        });
        await expandCard(wrapper);

        expect(wrapper.find('[data-testid="tool-refusal"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="tool-card-toggle"]').text()).toContain("Completed");
    });
});

describe("ToolCallCard entity refs (task-1806)", () => {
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
