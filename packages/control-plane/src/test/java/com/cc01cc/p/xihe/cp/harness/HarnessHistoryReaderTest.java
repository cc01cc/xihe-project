package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessHistoryReaderTest {

    @Test
    void privateRowsAreVisibleOnlyToTheImporter() {
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = new HarnessImportService(
                store,
                HarnessImportFixture.single(),
                (principal, kind) -> {
                },
                event -> {
                },
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));
        service.run("owner-a", false);
        HarnessHistoryReader reader = new HarnessHistoryReader(store);
        var session = store.onlySession();

        assertEquals(1, reader.listSessions(null, "owner-a").size());
        assertEquals(0, reader.listSessions(null, "owner-b").size());
        assertTrue(reader.read(null, session.id(), "owner-a").isPresent());
        assertTrue(reader.read(null, session.id(), "owner-b").isEmpty());

        store.shareSession(null, session.id());

        assertEquals(1, reader.listSessions(null, "owner-b").size());
        assertTrue(reader.read(null, session.id(), "owner-b").isPresent());
    }

    @Test
    void nullOrBlankViewerCannotReadPrivateRows() {
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = new HarnessImportService(
                store,
                HarnessImportFixture.single(),
                (principal, kind) -> {
                },
                event -> {
                },
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));
        service.run("owner-a", false);
        HarnessHistoryReader reader = new HarnessHistoryReader(store);
        var session = store.onlySession();

        assertEquals(0, reader.listSessions(null, null).size());
        assertEquals(0, reader.listSessions(null, " ").size());
        assertTrue(reader.read(null, session.id(), null).isEmpty());
    }

    @Test
    void searchReturnsOnlyOwnerVisibleMetadata() {
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessImportService service = new HarnessImportService(
                store,
                HarnessImportFixture.single(),
                (principal, kind) -> {
                },
                event -> {
                },
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));
        service.run("owner-a", false);
        HarnessHistoryReader reader = new HarnessHistoryReader(store);

        var byTitle = reader.search(null, "owner-a", "event");
        assertEquals(1, byTitle.size());
        assertEquals("Single session", byTitle.getFirst().session().title());
        assertEquals("fixture", byTitle.getFirst().sourceKind());
        assertEquals(1, byTitle.getFirst().formatVersion());
        assertTrue(byTitle.getFirst().eventBodyMatched());
        assertEquals(1, byTitle.getFirst().matchedEventCount());

        assertEquals(0, reader.search(null, "owner-b", "event").size());
        assertEquals(0, reader.search(null, "owner-a", "").size());
    }
}
