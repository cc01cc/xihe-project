package com.cc01cc.p.xihe.cp.scheduled;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** task-1712: the direct dispatcher is a loud RETIRED stub, not a fallback. */
class ScheduledTaskDispatcherTest {

    @Test
    void dispatchIsRetired() {
        ScheduledTaskDispatcher dispatcher = new ScheduledTaskDispatcher();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> dispatcher.dispatch(task()));

        assertEquals(ScheduledTaskDispatcher.RETIRED, failure.getMessage());
    }

    @Test
    void dispatchRerunIsRetired() {
        ScheduledTaskDispatcher dispatcher = new ScheduledTaskDispatcher();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> dispatcher.dispatchRerun(task(), "sched:test"));

        assertEquals(ScheduledTaskDispatcher.RETIRED, failure.getMessage());
    }

    private static ScheduledTask task() {
        ScheduledTask task = new ScheduledTask();
        task.setId(UUID.randomUUID());
        task.setWorkspaceId(UUID.randomUUID());
        task.setUserId(UUID.randomUUID());
        task.setTriggerKind(ScheduledTask.TRIGGER_DELAY_ONCE);
        task.setTargetKind(ScheduledTask.TARGET_SESSION_WAKEUP);
        task.setTimezone("UTC");
        task.setStatus(ScheduledTask.STATUS_SCHEDULED);
        return task;
    }
}
