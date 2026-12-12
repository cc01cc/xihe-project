package com.cc01cc.p.xihe.cp.event;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

@Component
public class TriggerEventPublisher {
    private final TriggerEventStore events;
    public TriggerEventPublisher(TriggerEventStore events) {
        this.events = events;
    }
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID publish(TriggerRecords.EventDraft draft) {
        TriggerEventValidation.requireValid(draft);
        return events.insertOrGet(draft);
    }
    @Transactional
    public UUID publishStandalone(TriggerRecords.EventDraft draft) {
        TriggerEventValidation.requireValid(draft);
        return events.insertOrGet(draft);
    }
}
