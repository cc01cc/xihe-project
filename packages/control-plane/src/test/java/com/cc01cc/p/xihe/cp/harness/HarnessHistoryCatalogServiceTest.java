package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessHistoryCatalogServiceTest {

    private static final UUID OWNER = UUID.fromString(
            "11111111-1111-4111-8111-111111111111");
    private static final UUID WORKSPACE = UUID.fromString(
            "22222222-2222-4222-8222-222222222222");

    private final InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
    private final InMemoryHarnessIngressStore ingress = new InMemoryHarnessIngressStore();
    private final HarnessHistoryCatalogService catalog = new HarnessHistoryCatalogService(
            new HarnessHistoryReader(store), store, ingress, null, null);

    @Test
    void browseAndDetailCarryVersionCompletenessAndAttachmentFileId() {
        HarnessImportService.ImportReport report = importFixture(HarnessImportFixture.standard());
        assertEquals(1, report.imported());

        HarnessHistoryCatalogService.CatalogView view =
                catalog.browse(WORKSPACE, OWNER.toString(), HarnessHistoryCatalogService.BrowseFilter.empty());

        assertEquals(1, view.sessions().size());
        HarnessHistoryCatalogService.SessionView session = view.sessions().getFirst();
        assertEquals("fixture", session.sourceKind());
        assertEquals(1, session.formatVersion());
        assertEquals("fixture-adapter/1", session.adapterVersion());
        assertEquals("full", session.completeness());
        assertFalse(session.metadataOnly());
        assertFalse(session.unverified());
        assertTrue(view.detections().stream()
                .anyMatch(detection -> "s2".equals(detection.sourceSessionId())
                        && "failed".equals(detection.status())));

        HarnessHistoryCatalogService.SessionDetailView detail = catalog.detail(
                WORKSPACE, session.sessionId(), OWNER.toString(), true).orElseThrow();
        assertEquals(3, detail.events().size());
        assertTrue(detail.events().stream()
                .flatMap(event -> event.attachments().stream())
                .anyMatch(attachment -> attachment.fileId() != null
                        && attachment.href() != null
                        && attachment.href().endsWith(attachment.fileId().toString())));
        assertTrue(detail.events().stream()
                .flatMap(event -> event.attachments().stream())
                .anyMatch(attachment -> "metadata_only".equals(attachment.status())
                        && attachment.href() == null));
    }

    @Test
    void searchReturnsMetadataOnlyAndNeverEventBodyText() {
        importFixture(HarnessImportFixture.standard());

        List<HarnessHistoryCatalogService.SearchHitView> hits =
                catalog.search(WORKSPACE, OWNER.toString(), "first event", null, 20);

        assertEquals(1, hits.size());
        HarnessHistoryCatalogService.SearchHitView hit = hits.getFirst();
        assertEquals("fixture", hit.sourceKind());
        assertEquals(1, hit.formatVersion());
        assertTrue(hit.eventBodyMatched());
        assertEquals(1, hit.matchedEventCount());
        assertFalse(hit.contextEligible());
        assertFalse(hit.toString().contains("first event"));
    }

    @Test
    void browseFiltersByHarnessProjectAndVisibility() {
        importFixture(HarnessImportFixture.standard());

        assertEquals(1, catalog.browse(
                WORKSPACE, OWNER.toString(),
                new HarnessHistoryCatalogService.BrowseFilter(
                        "fixture", "/fixture", null, null, null, null, 10))
                .sessions().size());
        assertEquals(0, catalog.browse(
                WORKSPACE, OWNER.toString(),
                new HarnessHistoryCatalogService.BrowseFilter(
                        "other", null, null, null, null, null, 10))
                .sessions().size());
        assertEquals(0, catalog.browse(
                WORKSPACE, UUID.randomUUID().toString(),
                HarnessHistoryCatalogService.BrowseFilter.empty())
                .sessions().size());
    }

    @Test
    void lowConfidenceDetectionIsExplicitlyMetadataOnlyAndUnverified() {
        HarnessImportService.ImportReport report = importFixture(lowConfidenceAdapter());
        assertEquals(0, report.imported());
        assertEquals(1, report.skipped());

        HarnessHistoryCatalogService.CatalogView view =
                catalog.browse(WORKSPACE, OWNER.toString(), HarnessHistoryCatalogService.BrowseFilter.empty());

        assertTrue(view.sessions().isEmpty());
        assertEquals(1, view.detections().size());
        HarnessHistoryCatalogService.DetectionView detection = view.detections().getFirst();
        assertEquals("metadata_only", detection.status());
        assertTrue(detection.metadataOnly());
        assertTrue(detection.unverified());
        assertEquals("low", detection.detectionConfidence());
    }

    private HarnessImportService.ImportReport importFixture(HarnessSourceAdapter adapter) {
        store.registerUsableFile(WORKSPACE, HarnessImportFixture.MATERIALIZED_FILE_ID);
        HarnessImportService service = new HarnessImportService(
                store,
                adapter,
                (owner, sourceKind) -> {
                },
                event -> {
                },
                null,
                null,
                Clock.systemUTC(),
                60_000L,
                ingress);
        return service.run(OWNER.toString(), WORKSPACE, false);
    }

    private static HarnessSourceAdapter lowConfidenceAdapter() {
        return new HarnessSourceAdapter() {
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
            public HarnessFormatRegistry.Detection detectFormat(String sourceSessionId) {
                return new HarnessFormatRegistry.Detection(
                        "fixture", "fixture.session", 1,
                        HarnessFormatRegistry.Confidence.LOW, "header ambiguous");
            }

            @Override
            public List<SessionDescriptor> listSessions() {
                return List.of(new SessionDescriptor(
                        "s-low", "Low confidence", null, "hash-low",
                        Instant.EPOCH, Instant.EPOCH.plusSeconds(1), "/fixture/work"));
            }

            @Override
            public SessionPreview preview(String sourceSessionId) {
                return new SessionPreview(sourceSessionId, 0, 0);
            }

            @Override
            public SessionPayload read(String sourceSessionId) {
                return null;
            }
        };
    }
}
