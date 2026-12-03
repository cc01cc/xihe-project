package com.cc01cc.p.xihe.cp.harness;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Read-only adapter contract for one external harness.
 *
 * <p>Adapters may inspect the source store, but must never mutate it. A
 * production adapter must run outside the CP request transaction when the
 * source is slow or file-backed.</p>
 */
public interface HarnessSourceAdapter {

    String sourceKind();

    String sourceId();

    String label();

    default boolean available() {
        return true;
    }

    default String unavailableReason() {
        return available() ? "" : "SOURCE_UNAVAILABLE";
    }

    List<SessionDescriptor> listSessions() throws IOException;

    SessionPreview preview(String sourceSessionId) throws IOException;

    SessionPayload read(String sourceSessionId) throws IOException;

    record SessionDescriptor(
            String sourceSessionId,
            String title,
            String cursor,
            String sourceHash,
            Instant startedAt,
            Instant endedAt,
            String cwdLabel) {
    }

    record SessionPreview(
            String sourceSessionId,
            int eventCount,
            int attachmentCount) {
    }

    record SessionPayload(
            SessionDescriptor descriptor,
            List<SourceEvent> events) {
    }

    record SourceEvent(
            String sourceEventId,
            long sequence,
            String role,
            String eventType,
            String contentText,
            String toolName,
            Instant occurredAt,
            String contentHash,
            List<SourceAttachment> attachments) {
    }

    record SourceAttachment(
            HarnessHistoryStore.AttachmentSourceKind sourceKind,
            String sourceRef,
            String originalName,
            String mimeType,
            long sizeBytes,
            HarnessHistoryStore.AttachmentStatus status,
            UUID fileId) {
    }
}
