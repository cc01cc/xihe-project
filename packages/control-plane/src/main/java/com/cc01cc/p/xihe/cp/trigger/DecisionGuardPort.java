package com.cc01cc.p.xihe.cp.trigger;

/**
 * task-1913: dependency-inverted seam between the trigger executor and the chat-side guard.
 *
 * <p>Why a port: the answerer implements {@code ApprovalAnswerer} and therefore lives in
 * {@code cp.chat}, while the triggers slice may not import {@code cp.chat} — that edge closes a
 * cycle outside the architecture baseline ({@code agent→chat} already exists). The executor
 * (trigger side) asks this port; the chat side supplies the real guard. A missing implementation
 * is a deliberate {@code ask}: the human stays answerable, and no run or automation is created.</p>
 */
public interface DecisionGuardPort {

    /**
     * Evaluate the ask without side effects. Returning {@code null} means "no guard is wired"
     * and is treated exactly like a deferral.
     */
    DecisionGuardRecord.Decision evaluate(DecisionGuardAsk ask);

    /**
     * Apply an ALLOW/DENY for one subject. Returns {@code false} when the domain refused
     * (stale/expired/not found), which also settles as {@code ask}.
     */
    boolean apply(DecisionGuardAsk ask, DecisionGuardRecord.Outcome outcome);

    /** No chat-side guard is wired (bootstrap/tests): every ask defers. */
    static DecisionGuardPort unavailable() {
        return new DecisionGuardPort() {
            @Override
            public DecisionGuardRecord.Decision evaluate(DecisionGuardAsk ask) {
                return null;
            }

            @Override
            public boolean apply(DecisionGuardAsk ask, DecisionGuardRecord.Outcome outcome) {
                return false;
            }
        };
    }
}
