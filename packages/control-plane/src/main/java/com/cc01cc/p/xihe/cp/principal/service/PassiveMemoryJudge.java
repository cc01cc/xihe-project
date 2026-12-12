package com.cc01cc.p.xihe.cp.principal.service;

import java.util.UUID;

public interface PassiveMemoryJudge {
    Verdict judge(UUID principalId, String sessionId, String content);
    record Verdict(boolean available, boolean worthRemembering, String reason,
                   Long promptTokens, Long completionTokens) {
        public static Verdict answer(boolean worthRemembering, String reason,
                                     Long promptTokens, Long completionTokens) {
            return new Verdict(true, worthRemembering, reason == null ? "" : reason,
                    promptTokens, completionTokens);
        }
        public static Verdict unavailable(String reason) {
            return new Verdict(false, false, reason, null, null);
        }
    }
}
