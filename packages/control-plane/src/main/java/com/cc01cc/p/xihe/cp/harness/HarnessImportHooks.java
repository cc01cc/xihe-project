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

    /**
     * Byte gate for materialized attachment content. The importer calls it while the content
     * stream is still open and before the materializer writes anything; a refusal downgrades the
     * link and never blocks the containing session.
     */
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
