package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentStatus;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessAttachmentLink;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEvent;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessSession;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.Visibility;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
}
