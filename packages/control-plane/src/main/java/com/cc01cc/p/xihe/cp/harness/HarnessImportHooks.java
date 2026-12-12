package com.cc01cc.p.xihe.cp.harness;

public final class HarnessImportHooks {
    private HarnessImportHooks() {
    }
    @FunctionalInterface
    public interface Authorizer {
        void requireImport(String ownerPrincipalId, String sourceKind);
    }
    @FunctionalInterface
    public interface AuditSink {
        void record(AuditEvent event);
    }
    @FunctionalInterface
    public interface AttachmentQuota {
        void requireAttachmentBytes(String ownerPrincipalId, long additionalBytes);
    }
    public record AuditEvent(
            String action,
            String ownerPrincipalId,
            String sourceKind,
            String sourceSessionId,
            String outcome,
            int eventCount,
            int chunkCount,
            int attachmentCount,
            String errorCode) {
    }
}
