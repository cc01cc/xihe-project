package com.cc01cc.p.xihe.cp.harness;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * CP-owned persistence boundary for imported harness history.
 *
 * <p>The interface deliberately starts with the minimum five-table slice. A
 * JDBC implementation must enforce the identity keys documented here; the
 * importer itself may safely retry an idempotent session or event.</p>
 */
public interface HarnessHistoryStore {

    Optional<HarnessSource> findSource(UUID workspaceId, String sourceKind, String sourceId);

    HarnessSource ensureSource(UUID workspaceId, NewSource source);

    /**
     * Registers or updates the source together with its detected format.
     * Stores that do not persist detection metadata may keep the plain
     * overload; the JDBC store writes the V255 columns.
     */
    default HarnessSource ensureSource(
            UUID workspaceId, NewSource source, SourceFormat format) {
        return ensureSource(workspaceId, source);
    }

    Optional<HarnessSession> findSession(
            UUID workspaceId, UUID sourceId, String sourceSessionId);

    List<HarnessSession> listSessions(UUID workspaceId, UUID sourceId);

    /** Lists all imported sessions in one workspace for the visibility reader. */
    List<HarnessSession> listSessions(UUID workspaceId);

    Optional<HarnessSession> findSession(UUID workspaceId, UUID sessionId);

    /**
     * Source identity attached to one imported session. The reader uses it to
     * label cross-harness search hits; stores without detection metadata may
     * keep the empty default.
     */
    default Optional<SourceIdentity> sourceIdentity(UUID workspaceId, UUID sessionId) {
        return Optional.empty();
    }

    /**
     * Read model for the browse/Agent face. Stores without persisted format
     * metadata may keep the empty defaults; the reader then labels the session
     * as {@code unverified} instead of inventing a version.
     */
    default Optional<SessionMetadata> sessionMetadata(UUID workspaceId, UUID sessionId) {
        return Optional.empty();
    }

    default List<SourceMetadata> listSourceMetadata(UUID workspaceId) {
        return List.of();
    }

    Optional<HarnessEvent> findEvent(
            UUID workspaceId, UUID sessionId, String sourceEventId);

    List<HarnessEvent> listEvents(UUID workspaceId, UUID sessionId);

    List<HarnessEventChunk> listChunks(UUID workspaceId, UUID eventId);

    List<HarnessAttachmentLink> listAttachmentLinks(UUID workspaceId, UUID eventId);

    /**
     * Returns whether a CP logical file can be used as a materialized attachment.
     *
     * <p>The JDBC store checks that the row exists in the same workspace, is
     * active, and has committed blob content. The in-memory fixture can
     * register known IDs.</p>
     */
    boolean isMaterializedFileUsable(UUID workspaceId, UUID fileId);

    /**
     * Writes one source session and all of its events as one transaction.
     *
     * <p>The JDBC store must upsert the session and each event atomically.
     * An event present in the batch replaces its chunks and attachment links;
     * events omitted from the batch are retained so one failed event can be
     * retried without erasing successful history.</p>
     */
    void applySession(UUID workspaceId, SessionBatch batch);

    record NewSource(
            String sourceKind,
            String sourceId,
            String label,
            String ownerPrincipalId) {
    }

    record SourceFormat(
            String formatFamily,
            Integer formatVersion,
            String adapterVersion,
            String detectionConfidence,
            String detectionEvidence) {
    }

    record SourceIdentity(
            String sourceKind,
            String formatFamily,
            Integer formatVersion,
            String adapterVersion) {
    }

    record SessionMetadata(
            UUID sessionId,
            UUID sourceRowId,
            String sourceKind,
            String sourceLabel,
            String sourceId,
            String sourceSessionId,
            String formatFamily,
            Integer formatVersion,
            String adapterVersion,
            String normalizedSchemaVersion,
            String completeness,
            String projectionDomain,
            String detectionConfidence,
            String detectionEvidence,
            String visibility,
            String ownerPrincipalId,
            Instant lastImportedAt) {

        public boolean metadataOnly() {
            return "metadata_only".equalsIgnoreCase(completeness);
        }

        public boolean unverified() {
            return detectionConfidence != null
                    && !"high".equalsIgnoreCase(detectionConfidence);
        }
    }

    record SourceMetadata(
            UUID id,
            String sourceKind,
            String sourceId,
            String label,
            String ownerPrincipalId,
            String visibility,
            String formatFamily,
            Integer formatVersion,
            String adapterVersion,
            String detectionConfidence,
            String detectionEvidence,
            Instant createdAt,
            Instant lastImportAt) {
    }

    record HarnessSource(
            UUID id,
            String sourceKind,
            String sourceId,
            String label,
            String ownerPrincipalId,
            Visibility visibility,
            Instant createdAt,
            Instant lastImportAt) {
    }

    record HarnessSession(
            UUID id,
            UUID sourceId,
            String sourceSessionId,
            String title,
            String cwdLabel,
            Instant startedAt,
            Instant endedAt,
            String sourceHash,
            String cursor,
            String ownerPrincipalId,
            Visibility visibility,
            Instant lastImportedAt) {

        public HarnessSession withImportState(
                String nextSourceHash, String nextCursor, Instant importedAt) {
            return new HarnessSession(
                    id, sourceId, sourceSessionId, title, cwdLabel, startedAt, endedAt,
                    nextSourceHash, nextCursor, ownerPrincipalId, visibility, importedAt);
        }
    }

    record HarnessEvent(
            UUID id,
            UUID sessionId,
            String sourceEventId,
            long sequence,
            String role,
            String eventType,
            String contentText,
            String toolName,
            Instant occurredAt,
            String contentHash,
            UUID rawFileId) {
    }

    record HarnessEventChunk(
            UUID id,
            UUID eventId,
            int chunkNo,
            String text) {
    }

    record HarnessAttachmentLink(
            UUID id,
            UUID eventId,
            UUID fileId,
            AttachmentSourceKind sourceKind,
            String sourceRef,
            String originalName,
            String mimeType,
            long sizeBytes,
            AttachmentStatus status) {

        public HarnessAttachmentLink {
            if (status == AttachmentStatus.MATERIALIZED && fileId == null) {
                throw new IllegalArgumentException(
                        "A materialized attachment must reference a files.id");
            }
            if (status != AttachmentStatus.MATERIALIZED && fileId != null) {
                throw new IllegalArgumentException(
                        "A non-materialized attachment must not reference a files.id");
            }
            if (sizeBytes < 0) {
                throw new IllegalArgumentException("Attachment size cannot be negative");
            }
        }
    }

    record SessionBatch(
            HarnessSession session,
            List<EventBatch> events,
            SessionFormat format) {

        public SessionBatch(HarnessSession session, List<EventBatch> events) {
            this(session, events, SessionFormat.empty());
        }
    }

    record SessionFormat(
            Integer formatVersion,
            String adapterVersion,
            String normalizedSchemaVersion,
            String completeness,
            String projectionDomain) {

        public static SessionFormat empty() {
            return new SessionFormat(null, null, null, null, null);
        }
    }

    record EventBatch(
            HarnessEvent event,
            List<HarnessEventChunk> chunks,
            List<HarnessAttachmentLink> attachments) {
    }

    /** Imported history is private until an explicit sharing action exists. */
    enum Visibility {
        PRIVATE,
        WORKSPACE_SHARED
    }

    enum AttachmentSourceKind {
        INLINE_BASE64,
        FILE_PATH,
        DB_BLOB,
        REMOTE_URL,
        OTHER
    }

    enum AttachmentStatus {
        MATERIALIZED,
        METADATA_ONLY,
        MISSING,
        REJECTED
    }
}
