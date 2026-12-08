import type { Ref } from "vue";

export const STREAM_KEY_SEP = "\u0000";

export function createChatStreamKeys(streamingMessageId: Ref<Record<string, string | null>>) {
    function streamKey(sessionId: string, runId?: string): string {
        return `${sessionId}${STREAM_KEY_SEP}${runId ?? ""}`;
    }

    function liveStreamKeys(sessionId: string): string[] {
        const prefix = `${sessionId}${STREAM_KEY_SEP}`;
        return Object.keys(streamingMessageId.value).filter(
            (key) => key.startsWith(prefix) && streamingMessageId.value[key],
        );
    }

    function resolveStreamKey(sessionId: string, runId?: string): string {
        if (runId !== undefined) return streamKey(sessionId, runId);
        const live = liveStreamKeys(sessionId);
        return live.length === 1 ? live[0] : streamKey(sessionId);
    }

    return { streamKey, liveStreamKeys, resolveStreamKey };
}
