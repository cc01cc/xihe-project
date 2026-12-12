package com.cc01cc.p.xihe.cp.event;

public interface TriggerWebhookScope {
    boolean matches(TriggerRecords.EventFact event, TriggerRecords.Subscription subscription);
}
