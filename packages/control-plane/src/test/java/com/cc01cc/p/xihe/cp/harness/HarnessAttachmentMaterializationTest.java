package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentSourceKind;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentStatus;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessAttachmentMaterializationTest {

    @Test
    void oversizedContentIsRejectedWithoutBlockingTheSession() {
        AttachmentFixture fixture = new AttachmentFixture(
                Optional.of(new HarnessSourceAdapter.AttachmentContent(
                        new ByteArrayInputStream(new byte[0]),
                        "large.bin",
                        "application/octet-stream",
                        HarnessAttachmentProcessor.MAX_ATTACHMENT_BYTES + 1)));
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();

        HarnessImportService.ImportReport report = importWith(store, fixture, materializer());

        assertEquals(1, report.imported());
        assertEquals(1, store.eventCount());
        assertEquals(AttachmentStatus.METADATA_ONLY,
                store.allAttachmentLinks().getFirst().status());
        assertTrue(report.issues().stream()
                .anyMatch(issue -> "ATTACHMENT_TOO_LARGE".equals(issue.code())));
    }

    @Test
    void unreadableContentIsDowngradedAndReported() {
        AttachmentFixture fixture = new AttachmentFixture(Optional.empty());
        fixture.failOpen = true;
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();

        HarnessImportService.ImportReport report = importWith(store, fixture, materializer());

        assertEquals(1, report.imported());
        assertEquals(AttachmentStatus.METADATA_ONLY,
                store.allAttachmentLinks().getFirst().status());
        assertTrue(report.issues().stream()
                .anyMatch(issue -> "ATTACHMENT_CONTENT_UNAVAILABLE".equals(issue.code())));
    }

    @Test
    void materializerFailureLeavesTheLinkMetadataOnly() {
        AttachmentFixture fixture = new AttachmentFixture(
                Optional.of(new HarnessSourceAdapter.AttachmentContent(
                        new ByteArrayInputStream(new byte[] {1, 2, 3}),
                        "small.bin",
                        "application/octet-stream",
                        3)));
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessAttachmentMaterializer failing = (workspaceId, ownerUserId, filename, mimeType,
                                                 sizeBytes, content) -> null;

        HarnessImportService.ImportReport report = importWith(store, fixture, failing);

        assertEquals(1, report.imported());
        assertEquals(AttachmentStatus.METADATA_ONLY,
                store.allAttachmentLinks().getFirst().status());
        assertTrue(report.issues().stream()
                .anyMatch(issue -> "ATTACHMENT_MATERIALIZE_FAILED".equals(issue.code())));
    }

    @Test
    void quotaRefusalDowngradesTheAttachmentWithoutBlockingTheSession() {
        AttachmentFixture fixture = new AttachmentFixture(
                Optional.of(new HarnessSourceAdapter.AttachmentContent(
                        new ByteArrayInputStream(new byte[] {1, 2, 3}),
                        "small.bin",
                        "application/octet-stream",
                        3)));
        InMemoryHarnessHistoryStore store = new InMemoryHarnessHistoryStore();
        HarnessAttachmentMaterializer materializer = materializer();
        com.cc01cc.p.xihe.cp.config.CpApiException refused =
                new com.cc01cc.p.xihe.cp.config.CpApiException(
                        org.springframework.http.HttpStatus.CONFLICT,
                        "PRINCIPAL_QUOTA_EXCEEDED",
                        "Principal quota exceeded: maxHarnessImportBytesPerUser");

        HarnessImportService.ImportReport report = importWith(
                store, fixture, materializer,
                (principal, bytes) -> {
                    throw refused;
                });

        assertEquals(1, report.imported());
        assertEquals(AttachmentStatus.METADATA_ONLY,
                store.allAttachmentLinks().getFirst().status());
        assertNull(store.allAttachmentLinks().getFirst().fileId());
        assertTrue(report.issues().stream()
                .anyMatch(issue -> "ATTACHMENT_QUOTA_EXCEEDED".equals(issue.code())));
    }

    private static HarnessImportService.ImportReport importWith(
            InMemoryHarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessAttachmentMaterializer materializer) {
        return importWith(store, adapter, materializer, null);
    }

    private static HarnessImportService.ImportReport importWith(
            InMemoryHarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota quota) {
        HarnessImportService service = new HarnessImportService(
                store,
                adapter,
                (principal, kind) -> {
                },
                event -> {
                },
                materializer,
                quota,
                Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC));
        return service.run(UUID.randomUUID().toString(), UUID.randomUUID(), false);
    }

    private static HarnessAttachmentMaterializer materializer() {
        return (workspaceId, ownerUserId, filename, mimeType, sizeBytes, content) ->
                UUID.randomUUID();
    }

    private static final class AttachmentFixture implements HarnessSourceAdapter {

        private final Optional<AttachmentContent> content;
        private boolean failOpen;

        private AttachmentFixture(Optional<AttachmentContent> content) {
            this.content = content;
        }

        @Override
        public String sourceKind() {
            return "attachment-fixture";
        }

        @Override
        public String sourceId() {
            return "attachment-fixture-source";
        }

        @Override
        public String label() {
            return "Attachment fixture";
        }

        @Override
        public List<SessionDescriptor> listSessions() {
            return List.of(new SessionDescriptor(
                    "s1", "Attachment session", "cursor-1", "hash-v1",
                    Instant.EPOCH, Instant.EPOCH.plusSeconds(1), "/fixture"));
        }

        @Override
        public SessionPreview preview(String sourceSessionId) {
            return new SessionPreview(sourceSessionId, 1, 1);
        }

        @Override
        public SessionPayload read(String sourceSessionId) {
            SourceAttachment attachment = new SourceAttachment(
                    AttachmentSourceKind.OTHER,
                    "attachment-1",
                    "file.bin",
                    "application/octet-stream",
                    3,
                    AttachmentStatus.METADATA_ONLY,
                    null);
            return new SessionPayload(
                    listSessions().getFirst(),
                    List.of(new SourceEvent(
                            "e1", 1, "user", "message", "hello", null,
                            Instant.EPOCH, "hash-e1", List.of(attachment))));
        }

        @Override
        public Optional<AttachmentContent> openAttachment(SourceAttachment attachment)
                throws IOException {
            if (failOpen) {
                throw new IOException("source unavailable");
            }
            return content;
        }
    }
}
