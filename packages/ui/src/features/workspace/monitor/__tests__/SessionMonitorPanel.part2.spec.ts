import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import { api } from "../../../../composables/api";
import { clearTransportLive } from "../../chat/transportLive";
import SessionMonitorPanel from "../SessionMonitorPanel.vue";
import { openSelect, selectItemValuesFor } from "../../../../test-utils/select";
import type {
    ProviderRequestFingerprintView,
    RunTraceResponse,
    RunTransportAttemptsResponse,
    SessionMonitorResponse,
} from "../../../../types";

vi.mock("../../../../composables/api", () => ({
    api: {
        getSessionMonitor: vi.fn<(sessionId: string) => Promise<SessionMonitorResponse>>(),
        getRunAttempts: vi.fn<(runId: string) => Promise<RunTransportAttemptsResponse>>(),
        getRunTrace:
            vi.fn<
                (
                    runId: string,
                    options?: { cursor?: string; limit?: number },
                ) => Promise<RunTraceResponse>
            >(),
        // The provider-fingerprint block fetches on mount; default to the
        // two-level model's absence envelope so the monitor spec stays about the monitor.
        getRunProviderRequestFingerprint:
            vi.fn<
                (
                    runId: string,
                    options?: { against?: string },
                ) => Promise<ProviderRequestFingerprintView>
            >(),
        // The budget block (`RunBudgetSummary`) also fetches on mount; like the
        // fingerprint block it is not what this spec is about, so it gets a fixed reading here.
        getChatRunStatus: vi.fn<(runId: string) => Promise<ChatRunStatus>>(),
    },
}));

/** the budget block's wire shape, taken from the product fetcher (never re-typed here). */
type ChatRunStatus = Awaited<ReturnType<typeof api.getChatRunStatus>>;

const getSessionMonitor = vi.mocked(api.getSessionMonitor);
const getRunAttempts = vi.mocked(api.getRunAttempts);
const getRunTrace = vi.mocked(api.getRunTrace);
const getRunProviderRequestFingerprint = vi.mocked(api.getRunProviderRequestFingerprint);
const getChatRunStatus = vi.mocked(api.getChatRunStatus);
const SESSION_ID = "11111111-1111-4111-8111-111111111111";
const RUN_ID = "33333333-3333-4333-8333-333333333333";
const SECOND_RUN_ID = "66666666-6666-4666-8666-666666666666";
const CONNECTION_ID = "22222222-2222-4222-8222-222222222222";
const ATTEMPT_1 = "44444444-4444-4444-8444-444444444444";
const ATTEMPT_2 = "55555555-5555-4555-8555-555555555555";

let wrapper: VueWrapper | null = null;

/**
 * ⚠️ **真实墙钟等待（经验值，不是推导值）**：本文件 3 处 `await sleep(650)` 合计约 1.95 s 真实时间，
 * 用于「等刷新定时器自然触发」。650 ms 只是**当时机器上够用**的数字，慢机/CI 可能不足而假红——
 * 它的脆弱点是「用时间阈值替代事件信号」。若开始 flake：改用 `vi.useFakeTimers()` +
 * `advanceTimersByTimeAsync()` 推进，或等显式事件。（2026-11-06 稳定性审计留注）
 */

function monitorResponse(overrides: Partial<SessionMonitorResponse> = {}): SessionMonitorResponse {
    return {
        generatedAt: "2026-10-14T02:00:00Z",
        session: {
            id: SESSION_ID,
            title: "demo",
            agentPrincipalId: null,
            modelProvider: "custom-openai-compatible",
            modelName: "wire-model",
            providerConnectionId: CONNECTION_ID,
            connectionRevision: 1,
            createdAt: null,
            updatedAt: null,
        },
        activity: [],
        history: {
            windowSize: 20,
            counts: { success: 2, error: 1 },
            recent: [
                {
                    runId: RUN_ID,
                    origin: "user_submission",
                    terminalOutcome: "success",
                    errorCode: null,
                    createdAt: null,
                    terminalAt: "2026-10-14T01:50:00Z",
                },
            ],
        },
        readiness: {
            connection: {
                status: "READY",
                lastErrorCode: null,
                lastVerifiedAt: "2026-10-13T22:10:00Z",
            },
            agent: {
                status: "up",
                llmReady: "ready",
                verifiedAt: "2026-10-14T01:55:00Z",
                configRevision: "r1",
            },
            lastObservedRun: {
                runId: RUN_ID,
                terminalOutcome: "success",
                errorCode: null,
                terminalAt: "2026-10-14T01:50:00Z",
            },
        },
        transport: { attemptCount: 3, failedCount: 1, partialCount: 1 },
        ...overrides,
    };
}

function attemptsResponse(
    overrides: Partial<RunTransportAttemptsResponse> = {},
): RunTransportAttemptsResponse {
    return {
        runId: RUN_ID,
        attempts: [
            {
                attemptId: ATTEMPT_1,
                seq: 1,
                status: "terminal",
                outcome: "success",
                provider: "custom-openai-compatible",
                model: "wire-model",
                connectionId: CONNECTION_ID,
                connectionRevision: 1,
                startedAt: "2026-10-14T01:59:00Z",
                endedAt: "2026-10-14T01:59:01Z",
                durationMs: 1000,
                errorCode: null,
                firstChunkMs: 83,
                chunkCount: 4,
                uploadBytes: null,
                downloadBytes: null,
                lastProgressStage: null,
                lastProgressElapsedMs: null,
            },
            {
                attemptId: ATTEMPT_2,
                seq: 2,
                status: "running",
                outcome: null,
                provider: "custom-openai-compatible",
                model: "wire-model",
                connectionId: CONNECTION_ID,
                connectionRevision: 1,
                startedAt: "2026-10-14T01:59:02Z",
                endedAt: null,
                durationMs: null,
                errorCode: null,
                firstChunkMs: null,
                chunkCount: null,
                uploadBytes: null,
                downloadBytes: null,
                lastProgressStage: "first_chunk",
                lastProgressElapsedMs: 140,
            },
        ],
        aggregate: { attemptCount: 2, failedCount: 0, partialCount: 0 },
        ...overrides,
    };
}

function traceResponse(overrides: Partial<RunTraceResponse> = {}): RunTraceResponse {
    return {
        runId: RUN_ID,
        asOf: "2026-10-14T02:00:00Z",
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
        sources: [{ source: "chat_run", status: "complete" }],
        events: [],
        nextCursor: null,
        ...overrides,
    };
}

function runStatusResponse(overrides: Partial<ChatRunStatus> = {}): ChatRunStatus {
    return {
        runId: RUN_ID,
        sessionId: SESSION_ID,
        origin: "user_submission",
        status: "running",
        terminalOutcome: null,
        errorCode: null,
        leaseExpired: false,
        pendingApprovals: [],
        // the two numbers are deliberately different (they are two accounting views).
        tokenCount: 13166,
        budgetConsumed: 1262,
        runMaxTokens: 500000,
        runMaxTokensCeiling: 1000000,
        budgetAccounting: "growth",
        ...overrides,
    };
}

beforeEach(() => {
    clearTransportLive();
    getRunAttempts.mockResolvedValue(attemptsResponse());
    getRunTrace.mockResolvedValue(traceResponse());
    getRunProviderRequestFingerprint.mockResolvedValue({
        runId: RUN_ID,
        available: false,
        reason: "not_captured",
    });
    getChatRunStatus.mockResolvedValue(runStatusResponse());
});

function mountPanel(): VueWrapper {
    wrapper = mount(SessionMonitorPanel, {
        props: { sessionId: SESSION_ID },
        global: { plugins: [i18n] },
    });
    return wrapper;
}

afterEach(() => {
    wrapper?.unmount();
    wrapper = null;
    vi.clearAllMocks();
});

describe("SessionMonitorPanel (part 2/2)", () => {
    it("mounts the provider-request fingerprint block for the selected turn only", async () => {
        getSessionMonitor.mockResolvedValue(
            monitorResponse({
                history: {
                    windowSize: 20,
                    counts: { success: 2, error: 1 },
                    recent: [
                        {
                            runId: RUN_ID,
                            origin: "user_submission",
                            terminalOutcome: "success",
                            errorCode: null,
                            createdAt: null,
                            terminalAt: "2026-10-14T01:50:00Z",
                        },
                        {
                            runId: SECOND_RUN_ID,
                            origin: "user_submission",
                            terminalOutcome: "success",
                            errorCode: null,
                            createdAt: null,
                            terminalAt: "2026-10-14T01:52:00Z",
                        },
                    ],
                },
            }),
        );
        const panel = mountPanel();
        await flushPromises();

        const block = panel.find('[data-testid="monitor-provider-fingerprint"]');
        expect(block.exists()).toBe(true);
        expect(getRunProviderRequestFingerprint).toHaveBeenCalledWith(RUN_ID, {
            against: undefined,
        });

        // The baseline picker offers the *other* turn, never the one being inspected.
        await openSelect(panel, '[data-testid="provider-fingerprint-against-select"]');
        const values = selectItemValuesFor(
            panel,
            '[data-testid="provider-fingerprint-against-select"]',
        ).map((value) => (value === "__none__" ? "" : value));
        expect(values).toEqual(["", SECOND_RUN_ID]);
    });
});
