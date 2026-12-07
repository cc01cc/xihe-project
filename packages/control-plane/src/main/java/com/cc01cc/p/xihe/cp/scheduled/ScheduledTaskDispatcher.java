package com.cc01cc.p.xihe.cp.scheduled;

/**
 * task-1712 / D-1980 §7: the direct scheduled-task dispatch path is retired.
 *
 * <p>The class is intentionally not a Spring component. Production reaches the one durable trigger
 * bus through {@code TriggerScheduleOccurrenceService}; any call to these methods is a wiring bug,
 * not a fallback. The methods remain callable only so the existing test seam keeps compiling and
 * fails loudly if a future change tries to resurrect the old path.</p>
 *
 * @deprecated production uses {@link com.cc01cc.p.xihe.cp.trigger.TriggerScheduleOccurrenceService};
 *     this class remains only as a loud test seam.
 */
@Deprecated(forRemoval = true)
public final class ScheduledTaskDispatcher {

    public static final String RETIRED =
            "RETIRED: ScheduledTaskDispatcher direct dispatch was removed by task-1712; "
                    + "schedule.due events are the only path";

    public void dispatch(ScheduledTask task) {
        throw retired();
    }

    public void dispatchRerun(ScheduledTask task, String idempotencyKey) {
        throw retired();
    }

    private static IllegalStateException retired() {
        return new IllegalStateException(RETIRED);
    }
}
