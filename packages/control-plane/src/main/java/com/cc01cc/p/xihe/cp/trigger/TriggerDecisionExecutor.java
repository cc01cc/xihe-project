package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;

public interface TriggerDecisionExecutor {
    TriggerActionExecutor.ActionOutcome execute(TriggerRecords.DeliveryContext context);
}
