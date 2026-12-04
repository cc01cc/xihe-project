package com.cc01cc.p.xihe.cp.harness;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * Keeps event text at a bounded inline size and sends larger tool/model bodies
 * to the CP file/blob plane. PostgreSQL keeps only the preview and file id.
 */
final class HarnessEventBodyStore {

    static final int INLINE_EVENT_CHARS = 16_000;
    static final int INLINE_TOOL_EVENT_CHARS = 2_000;
    static final int EVENT_PREVIEW_CHARS = 4_000;

    private final HarnessAttachmentMaterializer materializer;
    private final HarnessImportHooks.AttachmentQuota quota;

    HarnessEventBodyStore(
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota quota) {
        this.materializer = materializer;
        this.quota = quota;
    }

    Body store(
            UUID workspaceId,
            UUID ownerUserId,
            String ownerPrincipalId,
            String sourceSessionId,
            HarnessSourceAdapter.SourceEvent event,
            String content,
            UUID previousRawFileId,
            List<HarnessImportService.ImportIssue> issues) {
        boolean tool = event.role() != null
                && "tool".equalsIgnoreCase(event.role())
                || event.eventType() != null
                && event.eventType().toLowerCase(java.util.Locale.ROOT).contains("tool");
        boolean externalize =
                content.length() > (tool ? INLINE_TOOL_EVENT_CHARS : INLINE_EVENT_CHARS);
        if (!externalize) {
            return new Body(content, null);
        }
        if (materializer == null || ownerUserId == null) {
            issues.add(issue(sourceSessionId, event.sourceEventId(),
                    "EVENT_BLOB_UNAVAILABLE", "raw event body materializer is not configured"));
            return null;
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (quota != null && ownerPrincipalId != null) {
            try {
                quota.requireAttachmentBytes(ownerPrincipalId, bytes.length);
            } catch (RuntimeException refused) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "EVENT_BLOB_QUOTA_EXCEEDED", refused.getMessage()));
                return null;
            }
        }
        try {
            UUID rawFileId = materializer.materialize(
                    workspaceId,
                    ownerUserId,
                    rawFilename(event),
                    "text/plain; charset=utf-8",
                    bytes.length,
                    new ByteArrayInputStream(bytes));
            if (rawFileId == null) {
                issues.add(issue(sourceSessionId, event.sourceEventId(),
                        "EVENT_BLOB_FAILED", "no file id was returned"));
                return null;
            }
            return new Body(preview(content), rawFileId);
        } catch (RuntimeException error) {
            issues.add(issue(sourceSessionId, event.sourceEventId(),
                    "EVENT_BLOB_FAILED", error.getClass().getSimpleName()));
            return null;
        }
    }

    static String preview(String content) {
        if (content.length() <= EVENT_PREVIEW_CHARS) {
            return content;
        }
        int end = EVENT_PREVIEW_CHARS;
        if (Character.isHighSurrogate(content.charAt(end - 1))
                && Character.isLowSurrogate(content.charAt(end))) {
            end--;
        }
        return content.substring(0, end)
                + "\n[truncated; full body is stored in CP file storage]";
    }

    private static String rawFilename(HarnessSourceAdapter.SourceEvent event) {
        String id = safe(event.sourceEventId()).replaceAll("[^A-Za-z0-9._-]", "_");
        if (id.isBlank()) {
            id = "seq-" + event.sequence();
        }
        String filename = "event-" + id + ".txt";
        return filename.length() <= 255 ? filename : filename.substring(0, 255);
    }

    private static HarnessImportService.ImportIssue issue(
            String sessionId, String eventId, String code, String detail) {
        return new HarnessImportService.ImportIssue(sessionId, eventId, code, detail);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    record Body(String contentText, UUID rawFileId) {
    }
}
