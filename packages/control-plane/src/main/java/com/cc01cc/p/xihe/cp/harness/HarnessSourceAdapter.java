package com.cc01cc.p.xihe.cp.harness;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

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
    default HarnessFormatRegistry.AdapterFormat format() {
        String kind = sourceKind();
        String domainKind = kind.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9]", "_");
        return new HarnessFormatRegistry.AdapterFormat(
                kind,
                kind + ".session",
                1,
                kind + "-adapter/1",
                "harness-" + kind + "-v1/1",
                "harness_" + domainKind + "_v1",
                Set.of(1),
                Set.of("sessions", "events", "attachments"));
    }
    default HarnessFormatRegistry.Detection detectFormat(String sourceSessionId)
            throws IOException {
        HarnessFormatRegistry.AdapterFormat format = format();
        return new HarnessFormatRegistry.Detection(
                format.harnessKind(), format.family(), format.version(),
                HarnessFormatRegistry.Confidence.HIGH, "adapter-declared");
    }
    default Optional<HarnessDomainPayload> readDomain(String sourceSessionId)
            throws IOException {
        return Optional.empty();
    }
    default Optional<RawSnapshot> readRawSnapshot(String sourceSessionId)
            throws IOException {
        return Optional.empty();
    }
    List<SessionDescriptor> listSessions() throws IOException;
    SessionPreview preview(String sourceSessionId) throws IOException;
    SessionPayload read(String sourceSessionId) throws IOException;
    default Optional<AttachmentContent> openAttachment(SourceAttachment attachment)
            throws IOException {
        return Optional.empty();
    }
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
    record AttachmentContent(
            InputStream stream,
            String filename,
            String mimeType,
            long sizeBytes) {
    }
    record RawSnapshot(
            byte[] bytes,
            String byteHash,
            String headerJson,
            List<RawFrame> frames) {
    }
    record RawFrame(
            int frameNo,
            int byteOffset,
            int compressedSize,
            String compressedHash,
            int uncompressedSize,
            int recordCount) {
    }
}
