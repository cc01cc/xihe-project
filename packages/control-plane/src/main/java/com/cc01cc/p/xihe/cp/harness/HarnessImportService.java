package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.EventBatch;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessAttachmentLink;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEvent;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEventChunk;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessSession;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.SessionBatch;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.Visibility;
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
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Minimal, storage-neutral harness history importer.
 *
 * <p>One source adapter is read-only. The importer persists only through the
 * {@link HarnessHistoryStore} boundary; a JDBC implementation can later wrap
 * each session in one transaction without changing the protocol.</p>
 */
public final class HarnessImportService {

    public static final int CHUNK_CHARS = 2_000;
    public static final int MAX_EVENTS_PER_SESSION = 20_000;
    public static final int MAX_EVENT_CHARS = 2_000_000;
    public static final int MAX_SESSIONS_PER_RUN = 2_000;
    private static final long DEFAULT_RUN_BUDGET_MILLIS = 60_000L;
    private static final int BUDGET_CHECK_INTERVAL = 256;
    private final HarnessHistoryStore store;
    private final HarnessSourceAdapter adapter;
    private final HarnessImportHooks.Authorizer authorizer;
    private final HarnessImportHooks.AuditSink audit;
    private final HarnessAttachmentMaterializer materializer;
    private final HarnessImportHooks.AttachmentQuota attachmentQuota;
    private final Clock clock;
    private final long runBudgetMillis;

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit) {
        this(store, adapter, authorizer, audit, null, null, Clock.systemUTC());
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            Clock clock) {
        this(store, adapter, authorizer, audit, null, null, clock);
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            HarnessAttachmentMaterializer materializer,
            Clock clock) {
        this(store, adapter, authorizer, audit, materializer, null, clock);
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota attachmentQuota,
            Clock clock) {
        this(store, adapter, authorizer, audit, materializer, attachmentQuota, clock,
                DEFAULT_RUN_BUDGET_MILLIS);
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota attachmentQuota,
            Clock clock,
            long runBudgetMillis) {
        this.store = Objects.requireNonNull(store, "store");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.authorizer = Objects.requireNonNull(authorizer, "authorizer");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.materializer = materializer;
        this.attachmentQuota = attachmentQuota;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.runBudgetMillis = Math.max(1, runBudgetMillis);
    }

    public ImportReport run(String ownerPrincipalId, boolean dryRun) {
        return run(ownerPrincipalId, null, dryRun);
    }

    public ImportReport run(String ownerPrincipalId, UUID workspaceId, boolean dryRun) {
        requireText(ownerPrincipalId, "ownerPrincipalId");
        String sourceKind = requireText(adapter.sourceKind(), "sourceKind");
        String sourceId = requireText(adapter.sourceId(), "sourceId");
        authorizer.requireImport(ownerPrincipalId, sourceKind);

        List<SessionDescriptor> descriptors;
        try {
            descriptors = List.copyOf(adapter.listSessions());
        } catch (IOException | RuntimeException error) {
            audit.record(new HarnessImportHooks.AuditEvent(
                    "harness.import.source", ownerPrincipalId, sourceKind, "",
                    "FAILED", 0, 0, 0, "SOURCE_LIST_FAILED"));
            return HarnessImportReports.report(
                    dryRun, sourceKind, 0,
                    new HarnessImportReports.Tally(0, 0, 1, 0, 0, 0),
                    List.of(new SessionOutcome(
                            "", SessionStatus.FAILED, 0, 0, 0,
                            "SOURCE_LIST_FAILED", detail(error))),
                    List.of(issue("", "", "SOURCE_LIST_FAILED",
                            error.getClass().getSimpleName())));
        }

        List<ImportIssue> issues = new ArrayList<>();
        if (descriptors.size() > MAX_SESSIONS_PER_RUN) {
            descriptors = descriptors.subList(0, MAX_SESSIONS_PER_RUN);
            issues.add(issue("", "", "SESSION_SCAN_LIMIT",
                    "listed sessions were truncated to " + MAX_SESSIONS_PER_RUN));
        }
        HarnessHistoryStore.HarnessSource source = dryRun
                ? store.findSource(workspaceId, sourceKind, sourceId).orElse(null)
                : store.ensureSource(workspaceId, new HarnessHistoryStore.NewSource(
                        sourceKind, sourceId, adapter.label(), ownerPrincipalId));

        HarnessImportReports.Tally tally = new HarnessImportReports.Tally();
        List<SessionOutcome> outcomes = new ArrayList<>();
        long deadline = System.nanoTime() + runBudgetMillis * 1_000_000L;
        for (SessionDescriptor descriptor : descriptors) {
            String sessionId = descriptor == null ? "" : safe(descriptor.sourceSessionId());
            if (System.nanoTime() > deadline) {
                tally.failed++;
                SessionOutcome outcome = new SessionOutcome(
                        sessionId, SessionStatus.FAILED, 0, 0, 0,
                        "IMPORT_TIME_BUDGET_EXCEEDED",
                        "remaining sessions were not scanned");
                outcomes.add(outcome);
                issues.add(issue(sessionId, "", "IMPORT_TIME_BUDGET_EXCEEDED",
                        "run exceeded " + runBudgetMillis + " ms"));
                auditFailed(ownerPrincipalId, sourceKind, sessionId, "IMPORT_TIME_BUDGET_EXCEEDED");
                continue;
            }
            try {
                SessionOutcome outcome = runSession(
                        ownerPrincipalId, workspaceId, sourceKind, source, descriptor,
                        dryRun, issues, deadline);
                outcomes.add(outcome);
                tally.add(outcome);
            } catch (Exception error) {
                tally.failed++;
                SessionOutcome outcome = new SessionOutcome(
                        sessionId, SessionStatus.FAILED, 0, 0, 0,
                        "SESSION_IMPORT_FAILED", detail(error));
                outcomes.add(outcome);
                issues.add(issue(sessionId, "", "SESSION_IMPORT_FAILED",
                        error.getClass().getSimpleName()));
                auditFailed(ownerPrincipalId, sourceKind, sessionId, "SESSION_IMPORT_FAILED");
            }
        }
        return HarnessImportReports.report(
                dryRun, sourceKind, descriptors.size(), tally, outcomes, issues);
    }

    private void auditFailed(
            String ownerPrincipalId, String sourceKind, String sessionId, String code) {
        audit.record(new HarnessImportHooks.AuditEvent(
                "harness.import.session", ownerPrincipalId, sourceKind,
                sessionId, "FAILED", 0, 0, 0, code));
    }

    private SessionOutcome runSession(
            String ownerPrincipalId,
            UUID workspaceId,
            String sourceKind,
            HarnessHistoryStore.HarnessSource source,
            SessionDescriptor descriptor,
            boolean dryRun,
            List<ImportIssue> issues,
            long deadline) throws IOException {
        String sourceSessionId = requireText(
                descriptor == null ? null : descriptor.sourceSessionId(), "sourceSessionId");
        String sourceHash = requireText(
                descriptor.sourceHash(), "sourceHash");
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
            audit.record(auditEvent(
                    ownerPrincipalId, sourceKind, sourceSessionId,
                    outcome.status().name(), outcome));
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
                sessionId,
                source.id(),
                sourceSessionId,
                payloadDescriptor.title(),
                payloadDescriptor.cwdLabel(),
                payloadDescriptor.startedAt(),
                payloadDescriptor.endedAt(),
                payloadHash,
                payloadDescriptor.cursor(),
                ownerPrincipalId,
                Visibility.PRIVATE,
                now);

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
            if (eventIndex++ >= MAX_EVENTS_PER_SESSION) {
                issues.add(issue(sourceSessionId, "", "EVENT_SCAN_LIMIT",
                        "events were truncated to " + MAX_EVENTS_PER_SESSION));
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
            String content = sourceEvent.contentText() == null ? "" : sourceEvent.contentText();
            if (content.length() > MAX_EVENT_CHARS) {
                issues.add(issue(sourceSessionId, sourceEvent.sourceEventId(),
                        "EVENT_CONTENT_LIMIT", "content exceeds " + MAX_EVENT_CHARS));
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
                    eventId,
                    sessionId,
                    sourceEventId,
                    sourceEvent.sequence(),
                    sourceEvent.role(),
                    sourceEvent.eventType(),
                    body.contentText(),
                    sourceEvent.toolName(),
                    sourceEvent.occurredAt(),
                    contentHash,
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
            audit.record(auditEvent(
                    ownerPrincipalId, sourceKind, sourceSessionId,
                    outcome.status().name(), outcome));
            return outcome;
        }
        store.applySession(workspaceId, new SessionBatch(session, List.copyOf(eventBatches)));
        discardStaleRawFiles(workspaceId, ownerUserId, sourceSessionId, staleRawFiles, issues);
        SessionOutcome outcome = new SessionOutcome(
                sourceSessionId, SessionStatus.IMPORTED, events, chunks, attachments,
                null, null);
        audit.record(auditEvent(
                ownerPrincipalId, sourceKind, sourceSessionId,
                outcome.status().name(), outcome));
        return outcome;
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

    private HarnessImportHooks.AuditEvent auditEvent(
            String ownerPrincipalId,
            String sourceKind,
            String sourceSessionId,
            String outcome,
            SessionOutcome result) {
        return new HarnessImportHooks.AuditEvent(
                "harness.import.session",
                ownerPrincipalId,
                sourceKind,
                sourceSessionId,
                outcome,
                result.eventCount(),
                result.chunkCount(),
                result.attachmentCount(),
                result.errorCode());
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

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String detail(Exception error) {
        String message = error.getMessage();
        return message == null || message.isBlank()
                ? error.getClass().getSimpleName() : message;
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

    private static UUID principalUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException error) {
            return null;
        }
    }

    public record SessionOutcome(
            String sourceSessionId,
            SessionStatus status,
            int eventCount,
            int chunkCount,
            int attachmentCount,
            String errorCode,
            String errorDetail) {
    }

    public record ImportIssue(
            String sourceSessionId,
            String sourceEventId,
            String code,
            String detail) {
    }

    public record ImportReport(
            boolean dryRun,
            String sourceKind,
            int listed,
            int imported,
            int skipped,
            int failed,
            int eventCount,
            int chunkCount,
            int attachmentCount,
            List<SessionOutcome> outcomes,
            List<ImportIssue> issues) {
    }

    public enum SessionStatus {
        IMPORTED,
        WOULD_IMPORT,
        SKIPPED,
        WOULD_SKIP,
        FAILED
    }
}
