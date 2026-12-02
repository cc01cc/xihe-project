package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import java.util.List;

/** Fixed action seam. Implementations may call domain commands, never write a second state table. */
public interface TriggerActionExecutor {

    ActionOutcome execute(TriggerRecords.DeliveryContext context);

    enum Outcome {
        SUCCEEDED,
        RETRYABLE,
        DEAD_LETTER,
        TARGET_GONE
    }

    record ActionOutcome(
            Outcome outcome,
            String resultRef,
            String failureCode,
            String failureDetail,
            List<TriggerRecords.NotificationHint> hints) {

        public static ActionOutcome succeeded(String resultRef,
                                              List<TriggerRecords.NotificationHint> hints) {
            return new ActionOutcome(Outcome.SUCCEEDED, resultRef, null, null, hints);
        }

        public static ActionOutcome retryable(String code, String detail) {
            return new ActionOutcome(Outcome.RETRYABLE, null, code, detail, List.of());
        }

        public static ActionOutcome deadLetter(String code, String detail) {
            return new ActionOutcome(Outcome.DEAD_LETTER, null, code, detail, List.of());
        }

        public static ActionOutcome targetGone(String detail) {
            return new ActionOutcome(Outcome.TARGET_GONE, null, "target_gone", detail, List.of());
        }
    }
}
