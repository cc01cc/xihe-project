package com.cc01cc.p.xihe.cp.harness;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Deterministic read-only fixture used to exercise the importer protocol. */
final class HarnessImportFixture implements HarnessSourceAdapter {

    static final UUID MATERIALIZED_FILE_ID =
            UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");

    private final Map<String, SessionPayload> payloads = new LinkedHashMap<>();
    private final Set<String> failingSessions = new LinkedHashSet<>();

    static HarnessImportFixture standard() {
        HarnessImportFixture fixture = new HarnessImportFixture();
        fixture.put("s1", "Workbench review", "hash-v1", "cursor-1", List.of(
                event("e1", 1, "user", "message", "first event", "hash-e1", List.of(
                        attachment(HarnessHistoryStore.AttachmentSourceKind.FILE_PATH,
                                "sessions/s1/notes.txt", "notes.txt", "text/plain", 12,
                                HarnessHistoryStore.AttachmentStatus.METADATA_ONLY, null),
                        attachment(HarnessHistoryStore.AttachmentSourceKind.REMOTE_URL,
                                "https://example.invalid/missing.bin", "missing.bin",
                                "application/octet-stream", 99,
                                HarnessHistoryStore.AttachmentStatus.MISSING, null),
                        attachment(HarnessHistoryStore.AttachmentSourceKind.INLINE_BASE64,
                                "inline:forbidden", "forbidden.bin", "application/octet-stream",
                                7, HarnessHistoryStore.AttachmentStatus.REJECTED, null))),
                event("e2", 2, "assistant", "message", "x".repeat(4_100), "hash-e2",
                        List.of(attachment(
                                HarnessHistoryStore.AttachmentSourceKind.FILE_PATH,
                                "sessions/s1/artifact.bin", "artifact.bin",
                                "application/octet-stream", 24,
                                HarnessHistoryStore.AttachmentStatus.MATERIALIZED,
                                MATERIALIZED_FILE_ID))),
                event("", 3, "tool", "tool_result", "fallback id event", "",
                        List.of())));
        fixture.put("s2", "Broken source session", "hash-v2", "cursor-2",
                List.of(event("bad", 1, "user", "message", "must not be imported",
                        "hash-bad", List.of())));
        fixture.fail("s2");
        return fixture;
    }

    static HarnessImportFixture single() {
        HarnessImportFixture fixture = new HarnessImportFixture();
        fixture.put("s1", "Single session", "hash-v1", "cursor-1", List.of(
                event("e1", 1, "user", "message", "single event", "hash-e1", List.of())));
        return fixture;
    }

    @Override
    public String sourceKind() {
        return "fixture";
    }

    @Override
    public String sourceId() {
        return "fixture-source";
    }

    @Override
    public String label() {
        return "Fixture harness";
    }

    @Override
    public List<SessionDescriptor> listSessions() {
        return payloads.values().stream().map(SessionPayload::descriptor).toList();
    }

    @Override
    public SessionPreview preview(String sourceSessionId) throws IOException {
        requireAvailable(sourceSessionId);
        SessionPayload payload = payloads.get(sourceSessionId);
        int attachments = payload.events().stream()
                .mapToInt(event -> event.attachments().size())
                .sum();
        return new SessionPreview(sourceSessionId, payload.events().size(), attachments);
    }

    @Override
    public SessionPayload read(String sourceSessionId) throws IOException {
        requireAvailable(sourceSessionId);
        return payloads.get(sourceSessionId);
    }

    void setHashAndCursor(String sourceSessionId, String sourceHash, String cursor) {
        SessionPayload current = payloads.get(sourceSessionId);
        SessionDescriptor old = current.descriptor();
        SessionDescriptor updated = new SessionDescriptor(
                old.sourceSessionId(), old.title(), cursor, sourceHash,
                old.startedAt(), old.endedAt(), old.cwdLabel());
        payloads.put(sourceSessionId, new SessionPayload(updated, current.events()));
    }

    void setEventContent(
            String sourceSessionId, String sourceEventId, String content, String contentHash) {
        SessionPayload current = payloads.get(sourceSessionId);
        List<SourceEvent> events = current.events().stream()
                .map(event -> event.sourceEventId().equals(sourceEventId)
                        ? new SourceEvent(
                                event.sourceEventId(),
                                event.sequence(),
                                event.role(),
                                event.eventType(),
                                content,
                                event.toolName(),
                                event.occurredAt(),
                                contentHash,
                                event.attachments())
                        : event)
                .toList();
        payloads.put(sourceSessionId, new SessionPayload(current.descriptor(), events));
    }

    void appendEvent(String sourceSessionId, SourceEvent event) {
        SessionPayload current = payloads.get(sourceSessionId);
        java.util.ArrayList<SourceEvent> events = new java.util.ArrayList<>(current.events());
        events.add(event);
        payloads.put(sourceSessionId, new SessionPayload(current.descriptor(), events));
    }

    void removeEvent(String sourceSessionId, String sourceEventId) {
        SessionPayload current = payloads.get(sourceSessionId);
        List<SourceEvent> events = current.events().stream()
                .filter(event -> !event.sourceEventId().equals(sourceEventId))
                .toList();
        payloads.put(sourceSessionId, new SessionPayload(current.descriptor(), events));
    }

    void fail(String sourceSessionId) {
        failingSessions.add(sourceSessionId);
    }

    private void requireAvailable(String sourceSessionId) throws IOException {
        if (failingSessions.contains(sourceSessionId)) {
            throw new IOException("fixture source session is unavailable");
        }
        if (!payloads.containsKey(sourceSessionId)) {
            throw new IOException("fixture source session is missing");
        }
    }

    private void put(
            String sourceSessionId,
            String title,
            String sourceHash,
            String cursor,
            List<SourceEvent> events) {
        payloads.put(sourceSessionId, new SessionPayload(
                new SessionDescriptor(
                        sourceSessionId, title, cursor, sourceHash,
                        Instant.EPOCH, Instant.EPOCH.plusSeconds(60), "/fixture/work"),
                List.copyOf(events)));
    }

    private static SourceEvent event(
            String sourceEventId,
            long sequence,
            String role,
            String eventType,
            String content,
            String contentHash,
            List<SourceAttachment> attachments) {
        return new SourceEvent(
                sourceEventId, sequence, role, eventType, content, null,
                Instant.EPOCH.plusSeconds(sequence), contentHash, List.copyOf(attachments));
    }

    private static SourceAttachment attachment(
            HarnessHistoryStore.AttachmentSourceKind sourceKind,
            String sourceRef,
            String originalName,
            String mimeType,
            long sizeBytes,
            HarnessHistoryStore.AttachmentStatus status,
            UUID fileId) {
        return new SourceAttachment(
                sourceKind, sourceRef, originalName, mimeType, sizeBytes, status, fileId);
    }
}
