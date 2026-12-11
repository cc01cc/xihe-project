package com.cc01cc.p.xihe.cp.chat;

/**
 * task-2279: the application-level seam for the spawn/join resume handoff.
 *
 * <p>{@code ChatRunDispatchDrainService} must not depend on the web controller
 * ({@code CpArchitectureRules.APPLICATION_TO_CONTROLLER}), so it holds this narrow
 * interface instead. {@link ChatController} is the single implementation; the per-run
 * worker and leases stay inside the controller's dispatch path.</p>
 */
public interface SpawnJoinDispatcher {

    /** The handoff verdict, deliberately free of any controller type. */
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
