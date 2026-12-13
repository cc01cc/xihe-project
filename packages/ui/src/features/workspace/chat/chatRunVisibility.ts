import type { Message, SessionRunSummary } from "../../../types";

/**
 * Failed or cancelled runs stay collapsed, but their prompt is the user's own utterance, not
 * process noise. Keep that prompt outside the collapsed run block so a cold load cannot look like
 * an empty session. The run header and toggle still own the assistant process, and successful runs
 * keep their existing grouping unchanged.
 */
export function revealPromptsForCollapsedRuns(
    messages: readonly Message[],
    runs: readonly SessionRunSummary[],
): Message[] {
    const runState = new Map<
        string,
        { status?: string | null; outcome?: string | null; hasBody: boolean }
    >();
    for (const message of messages) {
        if (!message.runId) continue;
        const state = runState.get(message.runId) ?? { hasBody: false };
        state.hasBody ||= message.role !== "user";
        state.status ??= message.runStatus;
        state.outcome ??= message.terminalOutcome;
        runState.set(message.runId, state);
    }
    for (const run of runs) {
        const state = runState.get(run.runId) ?? { hasBody: false };
        state.status = run.status ?? state.status;
        if (run.terminalOutcome) state.outcome = run.terminalOutcome;
        runState.set(run.runId, state);
    }
    const collapsedRunIds = new Set(
        [...runState].flatMap(([runId, state]) =>
            state.hasBody &&
            (state.status === "failed" ||
                state.status === "cancelled" ||
                state.outcome === "error" ||
                state.outcome === "cancelled")
                ? [runId]
                : [],
        ),
    );
    if (collapsedRunIds.size === 0) return [...messages];
    return messages.map((message) =>
        message.role === "user" && message.runId && collapsedRunIds.has(message.runId)
            ? { ...message, runId: undefined }
            : message,
    );
}
