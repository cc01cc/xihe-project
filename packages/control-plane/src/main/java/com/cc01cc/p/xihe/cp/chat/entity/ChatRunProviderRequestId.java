package com.cc01cc.p.xihe.cp.chat.entity;

import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

/**
 * Composite identity of a per-step provider record.
 *
 * <p>The identity is the primary key, so a re-dispatched run records step 1 and step 2 instead of
 * colliding on {@code run_id}.</p>
 */
public class ChatRunProviderRequestId implements Serializable {

    private UUID runId;
    private Integer providerStep;

    public ChatRunProviderRequestId() {}

    public ChatRunProviderRequestId(UUID runId, Integer providerStep) {
        this.runId = runId;
        this.providerStep = providerStep;
    }

    public UUID getRunId() { return runId; }

    public void setRunId(UUID runId) { this.runId = runId; }

    public Integer getProviderStep() { return providerStep; }

    public void setProviderStep(Integer providerStep) { this.providerStep = providerStep; }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ChatRunProviderRequestId that)) {
            return false;
        }
        return Objects.equals(runId, that.runId) && Objects.equals(providerStep, that.providerStep);
    }

    @Override
    public int hashCode() {
        return Objects.hash(runId, providerStep);
    }
}