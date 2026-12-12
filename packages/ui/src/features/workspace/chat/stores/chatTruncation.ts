import { ref, type Ref } from "vue";
import type { AgentContextTruncation } from "../composables/useSSE";

/** Run-level context truncation markers (sessionId → runId → marker). */
export function createChatTruncations() {
    const runContextTruncations = ref<Record<string, Record<string, AgentContextTruncation>>>({});
    const dismissedRunContextTruncations = ref(new Set<string>());

    function runTruncationKey(sessionId: string, runId: string): string {
        return `${sessionId}:${runId}`;
    }

    function setRunContextTruncation(
        sessionId: string,
        runId: string,
        truncation: AgentContextTruncation,
    ) {
        const sessionMap = runContextTruncations.value[sessionId] ?? {};
        sessionMap[runId] = truncation;
        runContextTruncations.value = { ...runContextTruncations.value, [sessionId]: sessionMap };
    }

    function getRunContextTruncation(
        sessionId: string,
        runId: string | undefined,
    ): AgentContextTruncation | undefined {
        if (!runId) return undefined;
        return runContextTruncations.value[sessionId]?.[runId];
    }

    function isRunContextTruncationDismissed(sessionId: string, runId: string): boolean {
        return dismissedRunContextTruncations.value.has(runTruncationKey(sessionId, runId));
    }

    function dismissRunContextTruncation(sessionId: string, runId: string) {
        const next = new Set(dismissedRunContextTruncations.value);
        next.add(runTruncationKey(sessionId, runId));
        dismissedRunContextTruncations.value = next;
    }

    return {
        runContextTruncations: runContextTruncations as Ref<
            Record<string, Record<string, AgentContextTruncation>>
        >,
        setRunContextTruncation,
        getRunContextTruncation,
        isRunContextTruncationDismissed,
        dismissRunContextTruncation,
    };
}
