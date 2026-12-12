package com.cc01cc.p.xihe.cp.harness;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface HarnessHistoryStore {
    Optional<HarnessSource> findSource(UUID workspaceId, String sourceKind, String sourceId);
    HarnessSource ensureSource(UUID workspaceId, NewSource source);
    default HarnessSource ensureSource(
            UUID workspaceId, NewSource source, SourceFormat format) {
        return ensureSource(workspaceId, source);
    }
    Optional<HarnessSession> findSession(
            UUID workspaceId, UUID sourceId, String sourceSessionId);
    List<HarnessSession> listSessions(UUID workspaceId, UUID sourceId);
    List<HarnessSession> listSessions(UUID workspaceId);
    Optional<HarnessSession> findSession(UUID workspaceId, UUID sessionId);
    default Optional<SourceIdentity> sourceIdentity(UUID workspaceId, UUID sessionId) {
        return Optional.empty();
    }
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
    boolean isMaterializedFileUsable(UUID workspaceId, UUID fileId);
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
