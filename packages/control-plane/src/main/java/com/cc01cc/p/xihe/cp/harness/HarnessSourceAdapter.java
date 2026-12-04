package com.cc01cc.p.xihe.cp.harness;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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

    /**
     * Declares the source format this adapter can read and the projection
     * domain that will hold normalized rows. Detection may narrow the version
     * per session; it can never widen the declared support set.
     */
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

    /**
     * Detects the format for one source session. Adapters with an explicit
     * header or metadata marker must override this; the default is only safe
     * when the adapter's format has no per-session version.
     */
    default HarnessFormatRegistry.Detection detectFormat(String sourceSessionId)
            throws IOException {
        HarnessFormatRegistry.AdapterFormat format = format();
        return new HarnessFormatRegistry.Detection(
                format.harnessKind(), format.family(), format.version(),
                HarnessFormatRegistry.Confidence.HIGH, "adapter-declared");
    }

    /**
     * Reads the normalized versioned domain when the adapter has one. The
     * minimal event slice remains available through {@link #read(String)}.
     */
    default Optional<HarnessDomainPayload> readDomain(String sourceSessionId)
            throws IOException {
        return Optional.empty();
    }

    /** Returns the original source bytes and frame boundaries for replay. */
    default Optional<RawSnapshot> readRawSnapshot(String sourceSessionId)
            throws IOException {
        return Optional.empty();
    }

    List<SessionDescriptor> listSessions() throws IOException;

    SessionPreview preview(String sourceSessionId) throws IOException;

    SessionPayload read(String sourceSessionId) throws IOException;

    /**
     * Optional byte source for an attachment that is still metadata-only.
     *
     * <p>Adapters return an empty value when the source only has a path, a
     * remote URL, or an intentionally metadata-only reference. The importer
     * never writes the source store; materialization is performed by CP's
     * {@code FileStorageService}.</p>
     */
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
