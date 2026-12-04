package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessFormatRegistry.Detection;
import com.cc01cc.p.xihe.cp.harness.HarnessFormatRegistry.Resolution;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.EventBatch;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessAttachmentLink;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEvent;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEventChunk;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessSession;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.SessionBatch;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.SessionFormat;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.Visibility;
import com.cc01cc.p.xihe.cp.harness.HarnessImportService.ImportIssue;
import com.cc01cc.p.xihe.cp.harness.HarnessImportService.SessionOutcome;
import com.cc01cc.p.xihe.cp.harness.HarnessImportService.SessionStatus;
import com.cc01cc.p.xihe.cp.harness.HarnessSourceAdapter.SessionDescriptor;
import com.cc01cc.p.xihe.cp.harness.HarnessSourceAdapter.SessionPayload;
import com.cc01cc.p.xihe.cp.harness.HarnessSourceAdapter.SessionPreview;
import com.cc01cc.p.xihe.cp.harness.HarnessSourceAdapter.SourceEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Imports one source session into the current minimal projection store. */
final class HarnessSessionImporter {

    private static final int BUDGET_CHECK_INTERVAL = 256;

    private final HarnessHistoryStore store;
    private final HarnessSourceAdapter adapter;
    private final HarnessAttachmentMaterializer materializer;
    private final HarnessImportHooks.AttachmentQuota attachmentQuota;
    private final HarnessImportHooks.AuditSink audit;
    private final Clock clock;
    private final HarnessDomainStore domainStore;
    private final HarnessRawSnapshotStore rawSnapshots;

    HarnessSessionImporter(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota attachmentQuota,
            HarnessImportHooks.AuditSink audit,
            Clock clock,
            HarnessDomainStore domainStore,
            HarnessRawSnapshotStore rawSnapshots) {
        this.store = store;
        this.adapter = adapter;
        this.materializer = materializer;
        this.attachmentQuota = attachmentQuota;
        this.audit = audit;
        this.clock = clock;
        this.domainStore = domainStore;
        this.rawSnapshots = rawSnapshots;
    }

    SessionOutcome run(
            String ownerPrincipalId,
            UUID workspaceId,
            String sourceKind,
            HarnessHistoryStore.HarnessSource source,
            SessionDescriptor descriptor,
            boolean dryRun,
            List<ImportIssue> issues,
            long deadline,
            Detection detection,
            Resolution resolution) throws IOException {
        String sourceSessionId = requireText(
                descriptor == null ? null : descriptor.sourceSessionId(), "sourceSessionId");
        String sourceHash = requireText(descriptor.sourceHash(), "sourceHash");
        Optional<HarnessSession> existing = source == null
                ? Optional.empty()
                : store.findSession(workspaceId, source.id(), sourceSessionId);
        SessionPreview preview = adapter.preview(sourceSessionId);
        if (preview == null || !sourceSessionId.equals(preview.sourceSessionId())) {
            throw new IOException("Adapter preview does not match its session");
        }
        if (dryRun) {
            SessionOutcome outcome = new SessionOutcome(
                    sourceSessionId, SessionStatus.WOULD_IMPORT,
                    preview.eventCount(), 0, preview.attachmentCount(), null, null);
            audit.record(auditEvent(ownerPrincipalId, sourceKind, sourceSessionId, outcome));
            return outcome;
        }

        SessionPayload payload = adapter.read(sourceSessionId);
        if (payload == null || payload.descriptor() == null
                || !sourceSessionId.equals(payload.descriptor().sourceSessionId())) {
            throw new IOException("Adapter payload does not match its session");
        }
        SessionDescriptor payloadDescriptor = payload.descriptor();
        String payloadHash = requireText(payloadDescriptor.sourceHash(), "payload sourceHash");
        List<SourceEvent> sourceEvents = payload.events() == null
                ? List.of() : List.copyOf(payload.events());
        UUID sessionId = existing.map(HarnessSession::id).orElse(UUID.randomUUID());
        Instant now = clock.instant();
        UUID ownerUserId = principalUuid(ownerPrincipalId);
        HarnessAttachmentProcessor attachmentProcessor = new HarnessAttachmentProcessor(
                store, adapter, materializer, attachmentQuota, ownerPrincipalId);
        HarnessEventBodyStore eventBodyStore = new HarnessEventBodyStore(
                materializer, attachmentQuota);
        HarnessSession session = new HarnessSession(
                sessionId, source.id(), sourceSessionId, payloadDescriptor.title(),
                payloadDescriptor.cwdLabel(), payloadDescriptor.startedAt(),
                payloadDescriptor.endedAt(), payloadHash, payloadDescriptor.cursor(),
                ownerPrincipalId, Visibility.PRIVATE, now);

        int events = 0;
        int chunks = 0;
        int attachments = 0;
        List<EventBatch> eventBatches = new ArrayList<>();
        List<UUID> staleRawFiles = new ArrayList<>();
        boolean unchanged = true;
        int eventIndex = 0;
        int checkedEvents = 0;
        for (SourceEvent sourceEvent : sourceEvents) {
            if ((checkedEvents++ & (BUDGET_CHECK_INTERVAL - 1)) == 0
                    && System.nanoTime() > deadline) {
                throw new IOException("Harness import exceeded its scan budget");
            }
            if (eventIndex++ >= HarnessImportService.MAX_EVENTS_PER_SESSION) {
                issues.add(issue(sourceSessionId, "", "EVENT_SCAN_LIMIT",
                        "events were truncated to "
                                + HarnessImportService.MAX_EVENTS_PER_SESSION));
                break;
            }
            if (sourceEvent == null) {
                issues.add(issue(sourceSessionId, "", "EVENT_INVALID", "null event"));
                continue;
            }
            if (sourceEvent.sequence() < 0) {
                issues.add(issue(sourceSessionId, sourceEvent.sourceEventId(),
                        "EVENT_INVALID", "negative sequence"));
                continue;
            }
            String content = sourceEvent.contentText() == null
                    ? "" : sourceEvent.contentText();
            if (content.length() > HarnessImportService.MAX_EVENT_CHARS) {
                issues.add(issue(sourceSessionId, sourceEvent.sourceEventId(),
                        "EVENT_CONTENT_LIMIT",
                        "content exceeds " + HarnessImportService.MAX_EVENT_CHARS));
                continue;
            }
            String contentHash = blank(sourceEvent.contentHash())
                    ? sha256(content) : sourceEvent.contentHash();
            String sourceEventId = blank(sourceEvent.sourceEventId())
                    ? "seq:" + sourceEvent.sequence() + ":" + contentHash
                    : sourceEvent.sourceEventId();
            Optional<HarnessEvent> existingEvent =
                    store.findEvent(workspaceId, sessionId, sourceEventId);
            HarnessEvent event = existingEvent.orElse(null);
            if (event != null && Objects.equals(event.contentHash(), contentHash)) {
                continue;
            }
            unchanged = false;
            UUID eventId = existingEvent.map(HarnessEvent::id).orElse(UUID.randomUUID());
            UUID previousRawFileId = event == null ? null : event.rawFileId();
            HarnessEventBodyStore.Body body = eventBodyStore.store(
                    workspaceId, ownerUserId, ownerPrincipalId, sourceSessionId,
                    sourceEvent, content, previousRawFileId, issues);
            if (body == null) {
                continue;
            }
            event = new HarnessEvent(
                    eventId, sessionId, sourceEventId, sourceEvent.sequence(),
                    sourceEvent.role(), sourceEvent.eventType(), body.contentText(),
                    sourceEvent.toolName(), sourceEvent.occurredAt(), contentHash,
                    body.rawFileId());
            List<HarnessEventChunk> chunkRows =
                    HarnessEventChunks.rows(event.id(), body.contentText());
            chunks += chunkRows.size();
            events++;
            if (previousRawFileId != null && !previousRawFileId.equals(body.rawFileId())) {
                staleRawFiles.add(previousRawFileId);
            }
            HarnessAttachmentProcessor.Result attachmentResult = attachmentProcessor.process(
                    workspaceId, ownerUserId, eventId, sourceSessionId, sourceEvent);
            issues.addAll(attachmentResult.issues());
            List<HarnessAttachmentLink> attachmentRows = attachmentResult.links();
            attachments += attachmentRows.size();
            eventBatches.add(new EventBatch(event, List.copyOf(chunkRows),
                    List.copyOf(attachmentRows)));
        }

        if (unchanged && existing.isPresent()
                && sourceHash.equals(existing.get().sourceHash())) {
            SessionOutcome outcome = new SessionOutcome(
                    sourceSessionId, SessionStatus.SKIPPED, 0, 0, 0, null, null);
            audit.record(auditEvent(ownerPrincipalId, sourceKind, sourceSessionId, outcome));
            return outcome;
        }
        store.applySession(workspaceId, new SessionBatch(
                session, List.copyOf(eventBatches),
                new SessionFormat(
                        detection.formatVersion(),
                        resolution.adapterVersion(),
                        resolution.normalizedSchemaVersion(),
                        resolution.completeness().name().toLowerCase(Locale.ROOT),
                        resolution.projectionDomain())));
        HarnessDomainPayload domainPayload = null;
        if (domainStore != null && source != null) {
            domainPayload = adapter.readDomain(sourceSessionId).orElse(null);
            if (domainPayload != null) {
                domainStore.apply(workspaceId, source.id(), domainPayload);
            }
        }
        if (rawSnapshots != null && source != null && ownerUserId != null) {
            saveRawSnapshot(workspaceId, source, sourceSessionId, ownerUserId, domainPayload);
        }
        discardStaleRawFiles(workspaceId, ownerUserId, sourceSessionId, staleRawFiles, issues);
        SessionOutcome outcome = new SessionOutcome(
                sourceSessionId, SessionStatus.IMPORTED, events, chunks, attachments,
                null, null);
        audit.record(auditEvent(ownerPrincipalId, sourceKind, sourceSessionId, outcome));
        return outcome;
    }

    private void saveRawSnapshot(
            UUID workspaceId,
            HarnessHistoryStore.HarnessSource source,
            String sourceSessionId,
            UUID ownerUserId,
            HarnessDomainPayload domainPayload) throws IOException {
        var raw = adapter.readRawSnapshot(sourceSessionId).orElse(null);
        if (raw == null) {
            return;
        }
        DshV4Domain dsh = domainPayload instanceof DshV4Domain domain ? domain : null;
        rawSnapshots.save(new HarnessRawSnapshotStore.SaveRequest(
                workspaceId, source.id(), ownerUserId, sourceSessionId, adapter.format(), raw,
                dsh == null ? 0 : dsh.events().size(),
                dsh == null ? 0 : dsh.edges().size(),
                dsh == null ? 0 : dsh.tasks().size(),
                dsh == null ? 0 : dsh.todos().size(),
                dsh == null ? 0 : dsh.subagents().size(),
                dsh == null ? null : HarnessProjectionHash.dshV4(dsh)));
    }

    private void discardStaleRawFiles(
            UUID workspaceId,
            UUID ownerUserId,
            String sourceSessionId,
            List<UUID> staleRawFiles,
            List<ImportIssue> issues) {
        if (materializer == null || ownerUserId == null) {
            return;
        }
        for (UUID staleRawFile : staleRawFiles) {
            try {
                materializer.discard(workspaceId, ownerUserId, staleRawFile);
            } catch (RuntimeException error) {
                issues.add(issue(sourceSessionId, "", "EVENT_BLOB_DISCARD_FAILED",
                        error.getClass().getSimpleName()));
            }
        }
    }

    private static HarnessImportHooks.AuditEvent auditEvent(
            String ownerPrincipalId,
            String sourceKind,
            String sourceSessionId,
            SessionOutcome result) {
        return new HarnessImportHooks.AuditEvent(
                "harness.import.session", ownerPrincipalId, sourceKind, sourceSessionId,
                result.status().name(), result.eventCount(), result.chunkCount(),
                result.attachmentCount(), result.errorCode());
    }

    private static ImportIssue issue(
            String sourceSessionId, String sourceEventId, String code, String detail) {
        return new ImportIssue(sourceSessionId, sourceEventId, code, detail);
    }

    private static String requireText(String value, String field) {
        if (blank(value)) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static UUID principalUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException error) {
            return null;
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }
}
