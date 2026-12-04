package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentStatus;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessAttachmentLink;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEvent;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessSession;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.Visibility;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessImportServiceTest {

    private static final String OWNER = "owner-1819";

    @Test
    void dryRunListsAndPreviewsWithoutWriting() {
        HarnessImportFixture fixture = HarnessImportFixture.standard();
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        store.registerUsableFile(HarnessImportFixture.MATERIALIZED_FILE_ID);
        List<HarnessImportHooks.AuditEvent> audit = new ArrayList<>();
        AtomicInteger authorized = new AtomicInteger();
        HarnessImportService service = service(fixture, store, audit, authorized);

        HarnessImportService.ImportReport report = service.run(OWNER, true);

        assertTrue(report.dryRun());
        assertEquals(2, report.listed());
        assertEquals(0, report.imported());
        assertEquals(1, report.failed());
        assertEquals(3, report.eventCount());
        assertEquals(4, report.attachmentCount());
        assertEquals(1, authorized.get());
        assertEquals(0, store.sourceCount());
        assertEquals(0, store.sessionCount());
        assertEquals(0, store.eventCount());
        assertEquals(2, audit.size());
    }

    @Test
    void importIsolatesOneFailedSessionAndKeepsPrivateDefaults() {
        HarnessImportFixture fixture = HarnessImportFixture.standard();
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        store.registerUsableFile(HarnessImportFixture.MATERIALIZED_FILE_ID);
        List<HarnessImportHooks.AuditEvent> audit = new ArrayList<>();
        HarnessImportService service = service(fixture, store, audit, new AtomicInteger());

        HarnessImportService.ImportReport report = service.run(OWNER, false);

        assertEquals(2, report.listed());
        assertEquals(1, report.imported());
        assertEquals(1, report.failed());
        assertEquals(3, report.eventCount());
        assertEquals(5, report.chunkCount());
        assertEquals(4, report.attachmentCount());
        assertEquals(1, store.sourceCount());
        assertEquals(1, store.sessionCount());
        assertEquals(3, store.eventCount());
        assertEquals(5, store.chunkCount());
        assertEquals(4, store.allAttachmentLinks().size());
        HarnessSession session = store.onlySession();
        assertEquals("hash-v1", session.sourceHash());
        assertEquals("cursor-1", session.cursor());
        assertEquals(OWNER, session.ownerPrincipalId());
        assertEquals(Visibility.PRIVATE, session.visibility());
        assertEquals("s1", session.sourceSessionId());
        assertEquals(2, audit.size());
    }

    @Test
    void sameSourceHashIsSkippedAndChangedHashReimports() {
        HarnessImportFixture fixture = HarnessImportFixture.single();
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = service(
                fixture, store, new ArrayList<>(), new AtomicInteger());

        assertEquals(1, service.run(OWNER, false).imported());
        assertEquals(1, store.eventCount());
        assertEquals(1, store.chunkCount());

        HarnessImportService.ImportReport skipped = service.run(OWNER, false);
        assertEquals(1, skipped.skipped());
        assertEquals(0, skipped.eventCount());
        assertEquals(1, store.eventCount());

        fixture.setHashAndCursor("s1", "hash-v2", "cursor-2");
        HarnessImportService.ImportReport changed = service.run(OWNER, false);

        assertEquals(1, changed.imported());
        assertEquals(0, changed.failed());
        HarnessSession session = store.onlySession();
        assertEquals("hash-v2", session.sourceHash());
        assertEquals("cursor-2", session.cursor());
        assertEquals(1, store.eventCount());
    }

    @Test
    void attachmentStatusesReuseFilesWithoutCopyingBytes() {
        HarnessImportFixture fixture = HarnessImportFixture.standard();
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        store.registerUsableFile(HarnessImportFixture.MATERIALIZED_FILE_ID);
        HarnessImportService service = service(
                fixture, store, new ArrayList<>(), new AtomicInteger());

        service.run(OWNER, false);

        List<HarnessAttachmentLink> links = store.allAttachmentLinks();
        assertEquals(4, links.size());
        assertEquals(1, links.stream()
                .filter(link -> link.status() == AttachmentStatus.METADATA_ONLY)
                .count());
        assertEquals(1, links.stream()
                .filter(link -> link.status() == AttachmentStatus.MISSING)
                .count());
        assertEquals(1, links.stream()
                .filter(link -> link.status() == AttachmentStatus.REJECTED)
                .count());
        HarnessAttachmentLink materialized = links.stream()
                .filter(link -> link.status() == AttachmentStatus.MATERIALIZED)
                .findFirst()
                .orElseThrow();
        assertEquals(HarnessImportFixture.MATERIALIZED_FILE_ID, materialized.fileId());
        assertTrue(links.stream()
                .filter(link -> link.status() != AttachmentStatus.MATERIALIZED)
                .allMatch(link -> link.fileId() == null));
    }

    @Test
    void blankSourceEventIdUsesSequenceAndContentHash() {
        HarnessImportFixture fixture = HarnessImportFixture.standard();
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        store.registerUsableFile(HarnessImportFixture.MATERIALIZED_FILE_ID);
        HarnessImportService service = service(
                fixture, store, new ArrayList<>(), new AtomicInteger());

        service.run(OWNER, false);

        HarnessEvent fallback = store.listEvents(null, store.onlySession().id()).stream()
                .filter(event -> event.sequence() == 3)
                .findFirst()
                .orElseThrow();
        assertTrue(fallback.sourceEventId().startsWith("seq:3:"));
        assertFalse(fallback.sourceEventId().isBlank());
        assertEquals(64, fallback.contentHash().length());
    }

    @Test
    void chunkingDoesNotSplitSurrogatePairs() {
        HarnessImportFixture fixture = HarnessImportFixture.single();
        String content = "a".repeat(HarnessImportService.CHUNK_CHARS - 1) + "😀b";
        fixture.setEventContent("s1", "e1", content, "emoji-hash");
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = service(
                fixture, store, new ArrayList<>(), new AtomicInteger());

        service.run(OWNER, false);

        List<String> stored = store.listChunks(
                        null, store.listEvents(null, store.onlySession().id()).get(0).id())
                .stream().map(HarnessImportServiceTest::chunkText)
                .toList();
        assertEquals(content, String.join("", stored));
        assertTrue(stored.stream().noneMatch(HarnessImportServiceTest::endsWithHighSurrogate));
    }

    @Test
    void chunkHelperKeepsTheExistingSplitContract() {
        String content = "a".repeat(HarnessImportService.CHUNK_CHARS - 1) + "😀b";
        List<String> chunks = HarnessEventChunks.split(content);

        assertEquals(content, String.join("", chunks));
        assertTrue(chunks.stream().noneMatch(HarnessImportServiceTest::endsWithHighSurrogate));
    }

    @Test
    void reportHelperTalliesOutcomesAndCopiesLists() {
        List<HarnessImportService.SessionOutcome> outcomes = new ArrayList<>(List.of(
                new HarnessImportService.SessionOutcome(
                        "s1", HarnessImportService.SessionStatus.IMPORTED, 2, 3, 1, null, null),
                new HarnessImportService.SessionOutcome(
                        "s2", HarnessImportService.SessionStatus.SKIPPED, 0, 0, 0, null, null)));
        HarnessImportReports.Tally tally = new HarnessImportReports.Tally();
        tally.add(outcomes.get(0));
        tally.add(outcomes.get(1));
        List<HarnessImportService.ImportIssue> issues = new ArrayList<>();

        HarnessImportService.ImportReport report = HarnessImportReports.report(
                false, "fixture", 2, tally, outcomes, issues);
        outcomes.clear();
        issues.add(new HarnessImportService.ImportIssue("s1", "e1", "X", "after-report"));

        assertEquals(2, report.listed());
        assertEquals(1, report.imported());
        assertEquals(1, report.skipped());
        assertEquals(2, report.eventCount());
        assertEquals(3, report.chunkCount());
        assertEquals(1, report.attachmentCount());
        assertEquals(2, report.outcomes().size());
        assertTrue(report.issues().isEmpty());
    }

    @Test
    void materializedAttachmentIsRejectedWithoutBlockingTheSession() {
        HarnessImportFixture fixture = HarnessImportFixture.standard();
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = service(
                fixture, store, new ArrayList<>(), new AtomicInteger());

        HarnessImportService.ImportReport report = service.run(OWNER, false);

        assertEquals(1, report.failed());
        assertEquals(1, store.sessionCount());
        assertTrue(store.allAttachmentLinks().stream()
                .anyMatch(link -> link.status() == AttachmentStatus.REJECTED
                        && "sessions/s1/artifact.bin".equals(link.sourceRef())));
        assertTrue(report.issues().stream()
                .anyMatch(issue -> "ATTACHMENT_FILE_REJECTED".equals(issue.code())));
    }

    @Test
    void changedEventReplacesStaleChunks() {
        HarnessImportFixture fixture = HarnessImportFixture.single();
        fixture.setEventContent("s1", "e1", "x".repeat(4_100), "hash-long");
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = service(
                fixture, store, new ArrayList<>(), new AtomicInteger());

        service.run(OWNER, false);
        assertEquals(3, store.chunkCount());

        fixture.setEventContent("s1", "e1", "x", "hash-short");
        fixture.setHashAndCursor("s1", "hash-v2", "cursor-2");
        service.run(OWNER, false);

        assertEquals(1, store.chunkCount());
        assertEquals(1, store.eventCount());
    }

    @Test
    void sameHashImportsNewEventsWithoutDroppingExistingOnes() {
        HarnessImportFixture fixture = HarnessImportFixture.single();
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = service(
                fixture, store, new ArrayList<>(), new AtomicInteger());

        assertEquals(1, service.run(OWNER, false).imported());
        assertEquals(1, store.eventCount());

        fixture.appendEvent("s1", new HarnessSourceAdapter.SourceEvent(
                "e2", 2, "assistant", "message", "second event", null,
                Instant.EPOCH.plusSeconds(2), "hash-e2", List.of()));
        HarnessImportService.ImportReport report = service.run(OWNER, false);

        assertEquals(1, report.imported());
        assertEquals(1, report.eventCount());
        assertEquals(2, store.eventCount());
        assertTrue(store.listEvents(null, store.onlySession().id()).stream()
                .anyMatch(event -> "e1".equals(event.sourceEventId())));
    }

    @Test
    void failedEventCanBeRetriedWithoutDuplicatingSuccessfulEvents() {
        HarnessImportFixture fixture = HarnessImportFixture.single();
        fixture.appendEvent("s1", new HarnessSourceAdapter.SourceEvent(
                "bad", -1, "user", "message", "malformed", null,
                Instant.EPOCH, "hash-bad", List.of()));
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = service(
                fixture, store, new ArrayList<>(), new AtomicInteger());

        HarnessImportService.ImportReport first = service.run(OWNER, false);
        assertEquals(1, first.imported());
        assertEquals(1, first.eventCount());
        assertEquals(1, store.eventCount());

        fixture.removeEvent("s1", "bad");
        fixture.appendEvent("s1", new HarnessSourceAdapter.SourceEvent(
                "e2", 2, "assistant", "message", "recovered event", null,
                Instant.EPOCH.plusSeconds(2), "hash-e2", List.of()));
        HarnessImportService.ImportReport retried = service.run(OWNER, false);

        assertEquals(1, retried.imported());
        assertEquals(1, retried.eventCount());
        assertEquals(2, store.eventCount());
        assertTrue(store.listEvents(null, store.onlySession().id()).stream()
                .anyMatch(event -> "e2".equals(event.sourceEventId())));
    }

    @Test
    void oversizedEventBodyIsStoredOutsidePostgresWithABoundedPreview() {
        HarnessImportFixture fixture = HarnessImportFixture.single();
        String content = "x".repeat(HarnessEventBodyStore.INLINE_EVENT_CHARS + 50);
        fixture.setEventContent("s1", "e1", content, "hash-large");
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        RecordingMaterializer materializer = new RecordingMaterializer();
        HarnessImportService service = new HarnessImportService(
                store,
                fixture,
                (principal, kind) -> {
                },
                event -> {
                },
                materializer,
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));

        HarnessImportService.ImportReport report =
                service.run(UUID.randomUUID().toString(), false);

        assertEquals(1, report.imported());
        HarnessEvent event = store.listEvents(null, store.onlySession().id()).getFirst();
        assertEquals(materializer.fileId, event.rawFileId());
        assertTrue(event.contentText().contains("[truncated"));
        assertTrue(event.contentText().length() < content.length());
        assertEquals(content.length(), materializer.bytesRead);
    }

    @Test
    void changedRawEventBodyReplacesOldFileAfterBatchSuccess() {
        HarnessImportFixture fixture = HarnessImportFixture.single();
        String firstContent = "a".repeat(HarnessEventBodyStore.INLINE_EVENT_CHARS + 10);
        fixture.setEventContent("s1", "e1", firstContent, "hash-first");
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        RotatingMaterializer materializer = new RotatingMaterializer();
        HarnessImportService service = new HarnessImportService(
                store,
                fixture,
                (principal, kind) -> {
                },
                event -> {
                },
                materializer,
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));
        String owner = UUID.randomUUID().toString();

        assertEquals(1, service.run(owner, false).imported());
        UUID firstRaw = store.listEvents(null, store.onlySession().id()).getFirst().rawFileId();
        fixture.setEventContent("s1", "e1",
                "b".repeat(HarnessEventBodyStore.INLINE_EVENT_CHARS + 20), "hash-second");
        assertEquals(1, service.run(owner, false).imported());

        HarnessEvent event = store.listEvents(null, store.onlySession().id()).getFirst();
        assertNotEquals(firstRaw, event.rawFileId());
        assertEquals(List.of(firstRaw), materializer.discarded);
    }

    @Test
    void changedRawEventBodyThatFitsInlineClearsTheRawPointer() {
        HarnessImportFixture fixture = HarnessImportFixture.single();
        fixture.setEventContent("s1", "e1",
                "a".repeat(HarnessEventBodyStore.INLINE_EVENT_CHARS + 10), "hash-first");
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        RotatingMaterializer materializer = new RotatingMaterializer();
        HarnessImportService service = new HarnessImportService(
                store,
                fixture,
                (principal, kind) -> {
                },
                event -> {
                },
                materializer,
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));
        String owner = UUID.randomUUID().toString();

        assertEquals(1, service.run(owner, false).imported());
        UUID firstRaw = store.listEvents(null, store.onlySession().id()).getFirst().rawFileId();
        fixture.setEventContent("s1", "e1", "short", "hash-short");
        assertEquals(1, service.run(owner, false).imported());

        HarnessEvent event = store.listEvents(null, store.onlySession().id()).getFirst();
        assertNull(event.rawFileId());
        assertEquals("short", event.contentText());
        assertEquals(firstRaw, materializer.discarded.getFirst());
    }

    @Test
    void importedRowsAreReadableAndAuditOnlyCarriesMetadata() {
        HarnessImportFixture fixture = HarnessImportFixture.single();
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        List<HarnessImportHooks.AuditEvent> audit = new ArrayList<>();
        HarnessImportService service = service(
                fixture, store, audit, new AtomicInteger());

        service.run(OWNER, false);

        HarnessSession session = store.onlySession();
        List<HarnessEvent> events = store.listEvents(null, session.id());
        assertEquals(1, events.size());
        assertEquals("e1", events.get(0).sourceEventId());
        assertNotNull(events.get(0).contentHash());
        assertEquals(1, audit.size());
        assertEquals(OWNER, audit.get(0).ownerPrincipalId());
        assertFalse(audit.get(0).toString().contains("single event"));
    }

    @Test
    void oneMalformedEventDoesNotBlockTheRestOfTheSession() {
        HarnessImportFixture fixture = HarnessImportFixture.single();
        fixture.appendEvent("s1", new HarnessSourceAdapter.SourceEvent(
                "bad", -1, "user", "message", "malformed", null,
                Instant.EPOCH, "bad-hash", List.of()));
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = service(
                fixture, store, new ArrayList<>(), new AtomicInteger());

        HarnessImportService.ImportReport report = service.run(OWNER, false);

        assertEquals(1, report.imported());
        assertEquals(1, report.eventCount());
        assertEquals(1, store.eventCount());
        assertTrue(report.issues().stream()
                .anyMatch(issue -> "EVENT_INVALID".equals(issue.code())));
    }

    private static HarnessImportService service(
            HarnessSourceAdapter adapter,
            HarnessHistoryStore store,
            List<HarnessImportHooks.AuditEvent> audit,
            AtomicInteger authorized) {
        return new HarnessImportService(
                store,
                adapter,
                (owner, kind) -> authorized.incrementAndGet(),
                audit::add,
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));
    }

    private static String chunkText(HarnessHistoryStore.HarnessEventChunk chunk) {
        return chunk.text();
    }

    private static boolean endsWithHighSurrogate(String value) {
        return !value.isEmpty() && Character.isHighSurrogate(value.charAt(value.length() - 1));
    }

    private static final class RecordingMaterializer implements HarnessAttachmentMaterializer {
        private final UUID fileId = UUID.randomUUID();
        private int bytesRead;

        @Override
        public UUID materialize(
                UUID workspaceId,
                UUID ownerUserId,
                String filename,
                String mimeType,
                long sizeBytes,
                InputStream content) {
            try {
                bytesRead = content.readAllBytes().length;
            } catch (java.io.IOException error) {
                throw new IllegalStateException(error);
            }
            return fileId;
        }
    }

    private static final class RotatingMaterializer implements HarnessAttachmentMaterializer {
        private final List<UUID> discarded = new ArrayList<>();

        @Override
        public UUID materialize(
                UUID workspaceId,
                UUID ownerUserId,
                String filename,
                String mimeType,
                long sizeBytes,
                InputStream content) {
            return UUID.randomUUID();
        }

        @Override
        public void discard(UUID workspaceId, UUID ownerUserId, UUID fileId) {
            discarded.add(fileId);
        }
    }
}
