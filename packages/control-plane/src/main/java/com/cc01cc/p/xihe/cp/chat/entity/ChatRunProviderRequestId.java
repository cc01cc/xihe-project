package com.cc01cc.p.xihe.cp.chat.entity;

import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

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
