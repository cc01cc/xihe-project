package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import org.slf4j.Logger;

final class RunPrincipalStampDiagnostics {
    static final String EVENT = "run_principal_stamp";
    private RunPrincipalStampDiagnostics() {
    }
    static boolean isDerived(ChatRun run) {
        return run != null
                && (ChatRun.ORIGIN_SPAWN.equals(run.getOrigin())
                || ChatRun.ORIGIN_SCHEDULED.equals(run.getOrigin())
                || run.getContinuationSourceRunId() != null);
    }
    static void logIfDerivedNull(Logger logger, ChatRun run) {
        if (!isDerived(run) || run.getAgentPrincipalId() != null) {
            return;
        }
        logger.warn("[LIFECYCLE] service=cp event={} origin={} runId={} sessionId={} sourceRunId={}"
                        + " reason=derived_principal_null", EVENT, run.getOrigin(), run.getId(),
                run.getSessionId(), run.getContinuationSourceRunId());
    }
}
