package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentStatus;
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
import com.cc01cc.p.xihe.cp.harness.HarnessSourceAdapter.SourceAttachment;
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
    public static final int MAX_ATTACHMENTS_PER_EVENT = 32;
    public static final int MAX_EVENT_CHARS = 2_000_000;
    public static final int MAX_SESSIONS_PER_RUN = 2_000;

    private final HarnessHistoryStore store;
    private final HarnessSourceAdapter adapter;
    private final HarnessImportHooks.Authorizer authorizer;
    private final HarnessImportHooks.AuditSink audit;
    private final Clock clock;

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit) {
        this(store, adapter, authorizer, audit, Clock.systemUTC());
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.authorizer = Objects.requireNonNull(authorizer, "authorizer");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.clock = Objects.requireNonNull(clock, "clock");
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
            return report(dryRun, sourceKind, 0, 0, 0, 1, 0, 0, 0,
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

        int imported = 0;
        int skipped = 0;
        int failed = 0;
        int eventCount = 0;
        int chunkCount = 0;
        int attachmentCount = 0;
        List<SessionOutcome> outcomes = new ArrayList<>();
        for (SessionDescriptor descriptor : descriptors) {
            String sessionId = descriptor == null ? "" : safe(descriptor.sourceSessionId());
            try {
                SessionOutcome outcome = runSession(
                        ownerPrincipalId, workspaceId, sourceKind, source, descriptor,
                        dryRun, issues);
                outcomes.add(outcome);
                switch (outcome.status()) {
                    case IMPORTED -> imported++;
                    case SKIPPED -> skipped++;
                    case WOULD_IMPORT, WOULD_SKIP -> {
                        // Dry-run outcomes are not counted as persisted imports.
                    }
                    case FAILED -> failed++;
                }
                eventCount += outcome.eventCount();
                chunkCount += outcome.chunkCount();
                attachmentCount += outcome.attachmentCount();
            } catch (Exception error) {
                failed++;
                SessionOutcome outcome = new SessionOutcome(
                        sessionId, SessionStatus.FAILED, 0, 0, 0,
                        "SESSION_IMPORT_FAILED", detail(error));
                outcomes.add(outcome);
                issues.add(issue(sessionId, "", "SESSION_IMPORT_FAILED",
                        error.getClass().getSimpleName()));
                audit.record(new HarnessImportHooks.AuditEvent(
                        "harness.import.session", ownerPrincipalId, sourceKind,
                        sessionId, "FAILED", 0, 0, 0,
                        "SESSION_IMPORT_FAILED"));
            }
        }
        return report(
                dryRun, sourceKind, descriptors.size(), imported, skipped, failed,
                eventCount, chunkCount, attachmentCount, outcomes, issues);
    }

    private SessionOutcome runSession(
            String ownerPrincipalId,
            UUID workspaceId,
            String sourceKind,
            HarnessHistoryStore.HarnessSource source,
            SessionDescriptor descriptor,
            boolean dryRun,
            List<ImportIssue> issues) throws IOException {
        String sourceSessionId = requireText(
                descriptor == null ? null : descriptor.sourceSessionId(), "sourceSessionId");
        String sourceHash = requireText(
                descriptor.sourceHash(), "sourceHash");
        Optional<HarnessSession> existing = source == null
                ? Optional.empty()
                : store.findSession(workspaceId, source.id(), sourceSessionId);
        if (existing.isPresent() && sourceHash.equals(existing.get().sourceHash())) {
            SessionOutcome outcome = new SessionOutcome(
                    sourceSessionId, dryRun ? SessionStatus.WOULD_SKIP : SessionStatus.SKIPPED,
                    0, 0, 0, null, null);
            audit.record(auditEvent(
                    ownerPrincipalId, sourceKind, sourceSessionId,
                    outcome.status().name(), outcome));
            return outcome;
        }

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
        int eventIndex = 0;
        for (SourceEvent sourceEvent : sourceEvents) {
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
            boolean eventChanged = event == null
                    || !Objects.equals(event.contentHash(), contentHash);
            List<HarnessEventChunk> chunkRows;
            if (eventChanged) {
                event = new HarnessEvent(
                        existingEvent.map(HarnessEvent::id).orElse(UUID.randomUUID()),
                        sessionId,
                        sourceEventId,
                        sourceEvent.sequence(),
                        sourceEvent.role(),
                        sourceEvent.eventType(),
                        content,
                        sourceEvent.toolName(),
                        sourceEvent.occurredAt(),
                        contentHash);
                List<String> eventChunks = chunks(content);
                chunkRows = new ArrayList<>();
                for (int chunkNo = 0; chunkNo < eventChunks.size(); chunkNo++) {
                    chunkRows.add(new HarnessEventChunk(
                            UUID.randomUUID(), event.id(), chunkNo, eventChunks.get(chunkNo)));
                }
                chunks += chunkRows.size();
                events++;
            } else {
                chunkRows = store.listChunks(workspaceId, event.id());
            }
            List<HarnessAttachmentLink> attachmentRows = new ArrayList<>();
            List<SourceAttachment> sourceAttachments = safeAttachments(
                    workspaceId, sourceSessionId, sourceEvent, issues);
            for (SourceAttachment attachment : sourceAttachments) {
                attachmentRows.add(new HarnessAttachmentLink(
                        UUID.randomUUID(),
                        event.id(),
                        attachment.fileId(),
                        attachment.sourceKind(),
                        attachment.sourceRef(),
                        attachment.originalName(),
                        attachment.mimeType(),
                        attachment.sizeBytes(),
                        attachment.status()));
            }
            attachments += attachmentRows.size();
            eventBatches.add(new EventBatch(event, List.copyOf(chunkRows),
                    List.copyOf(attachmentRows)));
        }

        store.applySession(workspaceId, new SessionBatch(session, List.copyOf(eventBatches)));
        SessionOutcome outcome = new SessionOutcome(
                sourceSessionId, SessionStatus.IMPORTED, events, chunks, attachments,
                null, null);
        audit.record(auditEvent(
                ownerPrincipalId, sourceKind, sourceSessionId,
                outcome.status().name(), outcome));
        return outcome;
    }

    private List<SourceAttachment> safeAttachments(
            UUID workspaceId,
            String sourceSessionId,
            SourceEvent event,
            List<ImportIssue> issues) {
        List<SourceAttachment> sourceAttachments = event.attachments() == null
                ? List.of() : event.attachments();
        if (sourceAttachments.size() > MAX_ATTACHMENTS_PER_EVENT) {
            issues.add(issue(sourceSessionId, event.sourceEventId(),
                    "ATTACHMENT_SCAN_LIMIT",
                    "attachments were truncated to " + MAX_ATTACHMENTS_PER_EVENT));
            sourceAttachments = sourceAttachments.subList(0, MAX_ATTACHMENTS_PER_EVENT);
        }
        List<SourceAttachment> safe = new ArrayList<>();
        for (SourceAttachment attachment : sourceAttachments) {
            if (attachment == null || attachment.sourceKind() == null
                    || attachment.status() == null || blank(attachment.sourceRef())) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "ATTACHMENT_INVALID", "invalid reference"));
                continue;
            }
            long size = Math.max(0, attachment.sizeBytes());
            UUID fileId = attachment.fileId();
            AttachmentStatus status = attachment.status();
            if (status == AttachmentStatus.MATERIALIZED
                    && (fileId == null
                    || !store.isMaterializedFileUsable(workspaceId, fileId))) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "ATTACHMENT_FILE_REJECTED", "files.id is unavailable"));
                status = AttachmentStatus.REJECTED;
                fileId = null;
            } else if (status != AttachmentStatus.MATERIALIZED && fileId != null) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "ATTACHMENT_FILE_IGNORED", "non-materialized link has files.id"));
                fileId = null;
            }
            safe.add(new SourceAttachment(
                    attachment.sourceKind(), attachment.sourceRef(),
                    attachment.originalName(), attachment.mimeType(), size, status, fileId));
        }
        return List.copyOf(safe);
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

    private static List<String> chunks(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        List<String> chunks = new ArrayList<>();
        int offset = 0;
        while (offset < content.length()) {
            int end = Math.min(content.length(), offset + CHUNK_CHARS);
            if (end < content.length()
                    && end > offset
                    && Character.isHighSurrogate(content.charAt(end - 1))
                    && Character.isLowSurrogate(content.charAt(end))) {
                end--;
            }
            chunks.add(content.substring(offset, end));
            offset = end;
        }
        return List.copyOf(chunks);
    }

    private static ImportReport report(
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
        return new ImportReport(
                dryRun, sourceKind, listed, imported, skipped, failed,
                eventCount, chunkCount, attachmentCount, List.copyOf(outcomes),
                List.copyOf(issues));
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
