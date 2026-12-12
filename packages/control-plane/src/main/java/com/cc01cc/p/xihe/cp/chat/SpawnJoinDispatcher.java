package com.cc01cc.p.xihe.cp.chat;

public interface SpawnJoinDispatcher {
    record Outcome(boolean dispatched, String reason) {
        public static Outcome ok() {
            return new Outcome(true, "dispatched");
        }
        public static Outcome refused(String reason) {
            return new Outcome(false, reason);
        }
    }
    Outcome dispatch(RunDispatchQueue.SpawnJoinResume payload);
}
