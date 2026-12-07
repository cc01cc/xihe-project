package com.cc01cc.p.xihe.cp.harness;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Test-only reference implementation of the five-store persistence contract. */
final class InMemoryHarnessHistoryStore implements HarnessHistoryStore {

    private final Map<String, HarnessSource> sources = new LinkedHashMap<>();
    private final Map<String, HarnessSession> sessions = new LinkedHashMap<>();
    private final Map<String, HarnessEvent> events = new LinkedHashMap<>();
    private final Map<String, HarnessEventChunk> chunks = new LinkedHashMap<>();
    private final Map<String, HarnessAttachmentLink> links = new LinkedHashMap<>();
    private final Map<UUID, SourceIdentity> identities = new LinkedHashMap<>();
    private final Map<UUID, SessionMetadata> metadata = new LinkedHashMap<>();
    private final Set<String> usableFiles = new LinkedHashSet<>();

    @Override
    public Optional<HarnessSource> findSource(
            UUID workspaceId, String sourceKind, String sourceId) {
        return Optional.ofNullable(sources.get(sourceKey(workspaceId, sourceKind, sourceId)));
    }

    @Override
    public HarnessSource ensureSource(UUID workspaceId, NewSource source) {
        String key = sourceKey(workspaceId, source.sourceKind(), source.sourceId());
        return sources.computeIfAbsent(key, ignored -> new HarnessSource(
                UUID.randomUUID(),
                source.sourceKind(),
                source.sourceId(),
                source.label(),
                source.ownerPrincipalId(),
                Visibility.PRIVATE,
                java.time.Instant.now(),
                null));
    }

    @Override
    public Optional<HarnessSession> findSession(
            UUID workspaceId, UUID sourceId, String sourceSessionId) {
        String prefix = scope(workspaceId) + "\0";
        return sessions.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(session -> session.sourceId().equals(sourceId)
                        && session.sourceSessionId().equals(sourceSessionId))
                .findFirst();
    }

    @Override
    public List<HarnessSession> listSessions(UUID workspaceId, UUID sourceId) {
        String prefix = scope(workspaceId) + "\0";
        return sessions.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(session -> session.sourceId().equals(sourceId))
                .sorted(Comparator.comparing(HarnessSession::sourceSessionId))
                .toList();
    }

    @Override
    public List<HarnessSession> listSessions(UUID workspaceId) {
        String prefix = scope(workspaceId) + "\0";
        return sessions.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .sorted(Comparator.comparing(HarnessSession::sourceSessionId))
                .toList();
    }

    @Override
    public Optional<HarnessSession> findSession(UUID workspaceId, UUID sessionId) {
        return Optional.ofNullable(sessions.get(sessionKey(workspaceId, sessionId)));
    }

    @Override
    public void applySession(UUID workspaceId, SessionBatch batch) {
        sessions.put(sessionKey(workspaceId, batch.session().id()), batch.session());
        sources.values().stream()
                .filter(source -> source.id().equals(batch.session().sourceId()))
                .findFirst()
                .ifPresent(source -> {
                    identities.put(batch.session().id(),
                            new SourceIdentity(
                                    source.sourceKind(),
                                    null,
                                    batch.format() == null
                                            ? null : batch.format().formatVersion(),
                                    batch.format() == null
                                            ? null : batch.format().adapterVersion()));
                    metadata.put(batch.session().id(), new SessionMetadata(
                            batch.session().id(),
                            source.id(),
                            source.sourceKind(),
                            source.label(),
                            source.sourceId(),
                            batch.session().sourceSessionId(),
                            null,
                            batch.format() == null ? null : batch.format().formatVersion(),
                            batch.format() == null ? null : batch.format().adapterVersion(),
                            batch.format() == null
                                    ? null : batch.format().normalizedSchemaVersion(),
                            batch.format() == null ? "unknown" : batch.format().completeness(),
                            batch.format() == null ? null : batch.format().projectionDomain(),
                            "high",
                            "test-fixture",
                            batch.session().visibility().name().toLowerCase(
                                    java.util.Locale.ROOT),
                            batch.session().ownerPrincipalId(),
                            batch.session().lastImportedAt()));
                });
        for (EventBatch eventBatch : batch.events()) {
            HarnessEvent event = eventBatch.event();
            events.put(eventKey(workspaceId, event.id()), event);
            chunks.entrySet().removeIf(entry -> entry.getValue().eventId().equals(event.id()));
            links.entrySet().removeIf(entry -> entry.getValue().eventId().equals(event.id()));
            for (HarnessEventChunk chunk : eventBatch.chunks()) {
                chunks.put(
                        chunkKey(workspaceId, chunk.eventId(), chunk.chunkNo()),
                        chunk);
            }
            for (HarnessAttachmentLink link : eventBatch.attachments()) {
                links.put(
                        linkKey(workspaceId, link),
                        link);
            }
        }
        sources.replaceAll((key, source) -> source.id().equals(batch.session().sourceId())
                ? new HarnessSource(
                        source.id(),
                        source.sourceKind(),
                        source.sourceId(),
                        source.label(),
                        source.ownerPrincipalId(),
                        source.visibility(),
                        source.createdAt(),
                        batch.session().lastImportedAt())
                : source);
    }

    @Override
    public Optional<SourceIdentity> sourceIdentity(UUID workspaceId, UUID sessionId) {
        return Optional.ofNullable(identities.get(sessionId));
    }

    @Override
    public Optional<SessionMetadata> sessionMetadata(UUID workspaceId, UUID sessionId) {
        return Optional.ofNullable(metadata.get(sessionId));
    }

    @Override
    public List<SourceMetadata> listSourceMetadata(UUID workspaceId) {
        String prefix = scope(workspaceId) + "\0";
        return sources.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .map(source -> new SourceMetadata(
                        source.id(),
                        source.sourceKind(),
                        source.sourceId(),
                        source.label(),
                        source.ownerPrincipalId(),
                        source.visibility().name().toLowerCase(java.util.Locale.ROOT),
                        null,
                        null,
                        null,
                        "high",
                        "test-fixture",
                        source.createdAt(),
                        source.lastImportAt()))
                .toList();
    }

    @Override
    public Optional<HarnessEvent> findEvent(
            UUID workspaceId, UUID sessionId, String sourceEventId) {
        String prefix = scope(workspaceId) + "\0";
        return events.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(event -> event.sessionId().equals(sessionId)
                        && event.sourceEventId().equals(sourceEventId))
                .findFirst();
    }

    @Override
    public List<HarnessEvent> listEvents(UUID workspaceId, UUID sessionId) {
        String prefix = scope(workspaceId) + "\0";
        return events.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(event -> event.sessionId().equals(sessionId))
                .sorted(Comparator.comparingLong(HarnessEvent::sequence))
                .toList();
    }

    @Override
    public List<HarnessEventChunk> listChunks(UUID workspaceId, UUID eventId) {
        String prefix = scope(workspaceId) + "\0";
        return chunks.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(chunk -> chunk.eventId().equals(eventId))
                .sorted(Comparator.comparingInt(HarnessEventChunk::chunkNo))
                .toList();
    }

    @Override
    public List<HarnessAttachmentLink> listAttachmentLinks(UUID workspaceId, UUID eventId) {
        String prefix = scope(workspaceId) + "\0";
        return links.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(link -> link.eventId().equals(eventId))
                .toList();
    }

    @Override
    public boolean isMaterializedFileUsable(UUID workspaceId, UUID fileId) {
        return fileId != null && usableFiles.contains(fileKey(workspaceId, fileId));
    }

    void registerUsableFile(UUID fileId) {
        registerUsableFile(null, fileId);
    }

    void registerUsableFile(UUID workspaceId, UUID fileId) {
        usableFiles.add(fileKey(workspaceId, fileId));
    }

    void shareSession(UUID workspaceId, UUID sessionId) {
        String key = sessionKey(workspaceId, sessionId);
        HarnessSession session = sessions.get(key);
        if (session != null) {
            sessions.put(key, new HarnessSession(
                    session.id(), session.sourceId(), session.sourceSessionId(),
                    session.title(), session.cwdLabel(), session.startedAt(), session.endedAt(),
                    session.sourceHash(), session.cursor(), session.ownerPrincipalId(),
                    Visibility.WORKSPACE_SHARED, session.lastImportedAt()));
        }
    }

    int sourceCount() {
        return sources.size();
    }

    int sessionCount() {
        return sessions.size();
    }

    int eventCount() {
        return events.size();
    }

    int chunkCount() {
        return chunks.size();
    }

    List<HarnessAttachmentLink> allAttachmentLinks() {
        return List.copyOf(links.values());
    }

    HarnessSession onlySession() {
        return sessions.values().iterator().next();
    }

    private static String scope(UUID workspaceId) {
        return workspaceId == null ? "" : workspaceId.toString();
    }

    private static String sourceKey(UUID workspaceId, String sourceKind, String sourceId) {
        return scope(workspaceId) + "\0" + sourceKind + "\0" + sourceId;
    }

    private static String sessionKey(UUID workspaceId, UUID id) {
        return scope(workspaceId) + "\0" + id;
    }

    private static String eventKey(UUID workspaceId, UUID id) {
        return scope(workspaceId) + "\0" + id;
    }

    private static String chunkKey(UUID workspaceId, UUID eventId, int chunkNo) {
        return scope(workspaceId) + "\0" + eventId + "#" + chunkNo;
    }

    private static String linkKey(UUID workspaceId, HarnessAttachmentLink link) {
        return scope(workspaceId) + "\0" + link.eventId() + "\0"
                + link.sourceKind() + "\0" + link.sourceRef();
    }

    private static String fileKey(UUID workspaceId, UUID fileId) {
        return scope(workspaceId) + "\0" + fileId;
    }
}
