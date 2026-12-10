import { ref } from "vue";

/** run 头 → 审计面板的一次性定位请求；面板消费后清空。 */
export interface AuditRunRequest {
    runId: string;
    sessionId: string | null;
}

export const requestedAuditRun = ref<AuditRunRequest | null>(null);

export function requestAuditRun(runId: string, sessionId?: string | null): void {
    requestedAuditRun.value = { runId, sessionId: sessionId ?? null };
}

export function clearRequestedAuditRun(runId: string): void {
    if (requestedAuditRun.value?.runId === runId) requestedAuditRun.value = null;
}
