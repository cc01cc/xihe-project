package com.cc01cc.p.xihe.cp.event;

/** Contract used by fan-out to resolve webhook endpoint ownership without importing webhook. */
public interface TriggerWebhookScope {

    boolean matches(TriggerRecords.EventFact event, TriggerRecords.Subscription subscription);
}
