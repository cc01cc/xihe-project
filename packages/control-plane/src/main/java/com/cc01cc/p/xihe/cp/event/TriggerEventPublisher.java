package com.cc01cc.p.xihe.cp.event;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * The only write entry for trigger facts.
 *
 * <p>{@link #publish} is {@code MANDATORY}: a domain writer must already be in the transaction
 * that changes its authoritative row. The standalone form exists for tests and administrative
 * event registration only; it is never a replacement for a domain transaction.</p>
 */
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
