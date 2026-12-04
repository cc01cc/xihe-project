package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentStatus;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessAttachmentLink;
import com.cc01cc.p.xihe.cp.harness.HarnessImportService.ImportIssue;
import com.cc01cc.p.xihe.cp.harness.HarnessSourceAdapter.AttachmentContent;
import com.cc01cc.p.xihe.cp.harness.HarnessSourceAdapter.SourceAttachment;
import com.cc01cc.p.xihe.cp.harness.HarnessSourceAdapter.SourceEvent;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Validates and materializes one event's attachment references.
 *
 * <p>Bytes are always copied through {@link HarnessAttachmentMaterializer};
 * the source adapter only supplies a bounded stream. A failed attachment is
 * downgraded to a typed status and never blocks the containing session.</p>
 */
final class HarnessAttachmentProcessor {

    static final int MAX_ATTACHMENTS_PER_EVENT = 32;
    static final long MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024;
    static final long MAX_SESSION_BYTES = 100L * 1024 * 1024;

    private final HarnessHistoryStore store;
    private final HarnessSourceAdapter adapter;
    private final HarnessAttachmentMaterializer materializer;
    private final HarnessImportHooks.AttachmentQuota attachmentQuota;
    private final String ownerPrincipalId;
    private long remainingBytes = MAX_SESSION_BYTES;

    HarnessAttachmentProcessor(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessAttachmentMaterializer materializer) {
        this(store, adapter, materializer, null, null);
    }

    HarnessAttachmentProcessor(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota attachmentQuota,
            String ownerPrincipalId) {
        this.store = store;
        this.adapter = adapter;
        this.materializer = materializer;
        this.attachmentQuota = attachmentQuota;
        this.ownerPrincipalId = ownerPrincipalId;
    }

    Result process(
            UUID workspaceId,
            UUID ownerUserId,
            UUID eventId,
            String sourceSessionId,
            SourceEvent event) {
        List<SourceAttachment> sourceAttachments = event.attachments() == null
                ? List.of() : event.attachments();
        List<ImportIssue> issues = new ArrayList<>();
        if (sourceAttachments.size() > MAX_ATTACHMENTS_PER_EVENT) {
            issues.add(issue(sourceSessionId, event.sourceEventId(),
                    "ATTACHMENT_SCAN_LIMIT",
                    "attachments were truncated to " + MAX_ATTACHMENTS_PER_EVENT));
            sourceAttachments = sourceAttachments.subList(0, MAX_ATTACHMENTS_PER_EVENT);
        }
        List<HarnessAttachmentLink> links = new ArrayList<>();
        for (SourceAttachment attachment : sourceAttachments) {
            if (attachment == null || attachment.sourceKind() == null
                    || attachment.status() == null || blank(attachment.sourceRef())) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "ATTACHMENT_INVALID", "invalid reference"));
                continue;
            }
            LinkResult result = link(
                    workspaceId, ownerUserId, eventId, sourceSessionId, event, attachment);
            links.add(result.link());
            issues.addAll(result.issues());
        }
        return new Result(List.copyOf(links), List.copyOf(issues));
    }

    private LinkResult link(
            UUID workspaceId,
            UUID ownerUserId,
            UUID eventId,
            String sourceSessionId,
            SourceEvent event,
            SourceAttachment attachment) {
        List<ImportIssue> issues = new ArrayList<>();
        long size = Math.max(0, attachment.sizeBytes());
        UUID fileId = attachment.fileId();
        AttachmentStatus status = attachment.status();
        if (status == AttachmentStatus.MATERIALIZED) {
            if (fileId == null || !store.isMaterializedFileUsable(workspaceId, fileId)) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "ATTACHMENT_FILE_REJECTED", "files.id is unavailable"));
                status = AttachmentStatus.REJECTED;
                fileId = null;
            }
        } else if (status != AttachmentStatus.REJECTED
                && materializer != null
                && ownerUserId != null) {
            Optional<AttachmentContent> content;
            try {
                content = adapter.openAttachment(attachment);
            } catch (IOException | RuntimeException error) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "ATTACHMENT_CONTENT_UNAVAILABLE",
                        error.getClass().getSimpleName()));
                content = Optional.empty();
            }
            if (content.isPresent()) {
                Materialized materialized = materialize(
                        workspaceId, ownerUserId, sourceSessionId, event,
                        attachment, content.get(), issues);
                if (materialized != null) {
                    fileId = materialized.fileId();
                    size = materialized.sizeBytes();
                    status = AttachmentStatus.MATERIALIZED;
                }
            }
        } else if (status != AttachmentStatus.REJECTED && fileId != null) {
            issues.add(issue(sourceSessionId, event.sourceEventId(),
                    "ATTACHMENT_FILE_IGNORED", "non-materialized link has files.id"));
            fileId = null;
        }
        return new LinkResult(new HarnessAttachmentLink(
                UUID.randomUUID(),
                eventId,
                fileId,
                attachment.sourceKind(),
                attachment.sourceRef(),
                attachment.originalName(),
                attachment.mimeType(),
                size,
                status), List.copyOf(issues));
    }

    private Materialized materialize(
            UUID workspaceId,
            UUID ownerUserId,
            String sourceSessionId,
            SourceEvent event,
            SourceAttachment attachment,
            AttachmentContent content,
            List<ImportIssue> issues) {
        long declared = content.sizeBytes() > 0 ? content.sizeBytes() : attachment.sizeBytes();
        if (declared > MAX_ATTACHMENT_BYTES || declared > remainingBytes) {
            issues.add(issue(sourceSessionId, event.sourceEventId(),
                    "ATTACHMENT_TOO_LARGE", "attachment exceeds the materialization budget"));
            closeQuietly(content.stream());
            return null;
        }
        // MULTIUSER-001: the importer has no exact per-run byte estimate, so this is a
        // conservative increment: every materialized attachment is checked against the owner
        // total right before its bytes are written. The call sees the declared content size,
        // which the materializer re-enforces as its own max.
        if (attachmentQuota != null && ownerPrincipalId != null) {
            try {
                attachmentQuota.requireAttachmentBytes(ownerPrincipalId, declared);
            } catch (com.cc01cc.p.xihe.cp.config.CpApiException refused) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "ATTACHMENT_QUOTA_EXCEEDED", refused.getMessage()));
                closeQuietly(content.stream());
                return null;
            } catch (RuntimeException unexpected) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "ATTACHMENT_QUOTA_CHECK_FAILED",
                        unexpected.getClass().getSimpleName()));
                closeQuietly(content.stream());
                return null;
            }
        }
        String filename = filename(content.filename(), attachment.originalName());
        String mimeType = mimeType(content.mimeType(), attachment.mimeType());
        try (InputStream stream = content.stream()) {
            UUID fileId = materializer.materialize(
                    workspaceId, ownerUserId, filename, mimeType, Math.max(1, declared), stream);
            if (fileId == null) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "ATTACHMENT_MATERIALIZE_FAILED", "no file id was returned"));
                return null;
            }
            remainingBytes -= declared;
            return new Materialized(fileId, Math.max(0, declared));
        } catch (IOException | RuntimeException error) {
            issues.add(issue(sourceSessionId, event.sourceEventId(),
                    "ATTACHMENT_MATERIALIZE_FAILED", error.getClass().getSimpleName()));
            return null;
        }
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // The attachment is already being downgraded.
        }
    }

    private static String filename(String primary, String fallback) {
        String value = blank(primary) ? fallback : primary;
        if (blank(value)) {
            return "attachment";
        }
        String filename = value.replace('\\', '/');
        int slash = filename.lastIndexOf('/');
        if (slash >= 0) {
            filename = filename.substring(slash + 1);
        }
        filename = filename.replaceAll("[\\p{Cntrl}]", "").strip();
        if (filename.isBlank() || filename.equals(".") || filename.equals("..")) {
            return "attachment";
        }
        return filename.length() <= 255 ? filename : filename.substring(0, 255);
    }

    private static String mimeType(String primary, String fallback) {
        String value = blank(primary) ? fallback : primary;
        if (blank(value)) {
            return "application/octet-stream";
        }
        String mime = value.replaceAll("[\\p{Cntrl}]", "").strip();
        return mime.length() <= 127 ? mime : mime.substring(0, 127);
    }

    private static ImportIssue issue(
            String sourceSessionId, String sourceEventId, String code, String detail) {
        return new ImportIssue(sourceSessionId, sourceEventId, code, detail);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    record Result(List<HarnessAttachmentLink> links, List<ImportIssue> issues) {
    }

    private record LinkResult(HarnessAttachmentLink link, List<ImportIssue> issues) {
    }

    private record Materialized(UUID fileId, long sizeBytes) {
    }
}
