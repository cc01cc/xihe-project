package com.cc01cc.p.xihe.cp.trigger;

public interface DecisionGuardPort {
    DecisionGuardRecord.Decision evaluate(DecisionGuardAsk ask);
    boolean apply(DecisionGuardAsk ask, DecisionGuardRecord.Outcome outcome);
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
