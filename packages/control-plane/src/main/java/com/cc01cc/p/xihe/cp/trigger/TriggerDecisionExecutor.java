package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;

/**
 * Decision-channel seam for {@code decide_on_behalf}.
 *
 * <p>The trigger registry keeps the fixed action switch; task-1913 supplies the real answerer
 * through this port. A missing implementation is a deliberate {@code ask} outcome, never a
 * dead-letter and never an automation run.</p>
 */
public interface TriggerDecisionExecutor {

    TriggerActionExecutor.ActionOutcome execute(TriggerRecords.DeliveryContext context);
}
