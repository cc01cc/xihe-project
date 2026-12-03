package com.cc01cc.p.xihe.cp.harness;

/** Permission and audit seams for the harness importer. */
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
