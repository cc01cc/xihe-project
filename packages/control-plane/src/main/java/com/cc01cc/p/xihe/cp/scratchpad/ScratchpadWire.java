package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadContainer;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadNotebook;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * task-2205 request guards and view shaping for the multi-notebook scratchpad surface.
 *
 * <p>A container is owner-private; every text unit inside it carries its own title, body,
 * revision, TTL and archive state. The owner is always derived server-side.</p>
 */
final class ScratchpadWire {

    private ScratchpadWire() {
    }

    static Map<String, Object> request(Map<String, Object> body, Set<String> allowed) {
        if (body == null || body.isEmpty()) {
            throw invalid("A scratchpad write requires a request body");
        }
        if (!allowed.containsAll(body.keySet())) {
            throw invalid("The request contains a field this notebook operation does not accept");
        }
        return new LinkedHashMap<>(body);
    }

    static void validateFields(Map<String, Object> input, Set<String> allowed) {
        if (input == null || input.isEmpty() || !allowed.containsAll(input.keySet())) {
            throw invalid("Request contains missing or unsupported fields");
        }
        requiredOperationKey(input);
    }

    static void validateOptionalFields(Map<String, Object> input, Set<String> allowed) {
        if (input != null && !allowed.containsAll(input.keySet())) {
            throw invalid("Request contains unsupported fields");
        }
    }

    static void requireIdentity(String ownerType, UUID ownerId) {
        if (!(ScratchpadService.OWNER_USER.equals(ownerType)
                || ScratchpadService.OWNER_AGENT_PRINCIPAL.equals(ownerType))) {
            throw invalid("A valid owner principal is required");
        }
        if (ownerId == null) {
            throw invalid("A valid owner principal is required");
        }
    }

    static void requireContext(UUID workspaceId) {
        if (workspaceId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_WORKSPACE_ID",
                    "A workspace context is required for Agent Scratchpad access");
        }
    }

    static long requiredRevision(Map<String, Object> input) {
        return requiredLong(input, "revision", -1);
    }

    static String requiredOperationKey(Map<String, Object> input) {
        String value = requiredText(input, "operationKey", true);
        if (value.length() > ScratchpadService.MAX_OP_KEY_LENGTH) {
            throw invalid("operationKey must not exceed "
                    + ScratchpadService.MAX_OP_KEY_LENGTH + " characters");
        }
        return value;
    }

    static String requiredTitle(Map<String, Object> input) {
        String value = requiredText(input, "title", true);
        if (value.length() > ScratchpadService.MAX_TITLE_LENGTH) {
            throw invalid("title must not exceed " + ScratchpadService.MAX_TITLE_LENGTH
                    + " characters");
        }
        return value;
    }

    static String optionalTitle(Map<String, Object> input) {
        if (input == null || !input.containsKey("title")) {
            return null;
        }
        return requiredTitle(input);
    }

    static String requiredText(Map<String, Object> input, String field, boolean trim) {
        if (input == null || !(input.get(field) instanceof String text) || text.isBlank()) {
            throw invalid(field + " is required");
        }
        return trim ? text.trim() : text;
    }

    static String optionalBody(Map<String, Object> input, String fallback) {
        if (input == null || !input.containsKey("body") || input.get("body") == null) {
            return fallback;
        }
        if (!(input.get("body") instanceof String value)) {
            throw invalid("body must be a string");
        }
        return value;
    }

    static String optionalString(Map<String, Object> input, String field, String fallback) {
        if (input == null || !input.containsKey(field) || input.get(field) == null) {
            return fallback;
        }
        if (!(input.get(field) instanceof String value)) {
            throw invalid(field + " must be a string");
        }
        return value;
    }

    static int requiredInt(Map<String, Object> input, String field, int fallback) {
        if (input == null || !input.containsKey(field) || input.get(field) == null) {
            return fallback;
        }
        Object raw = input.get(field);
        if (!(raw instanceof Number number) || number.doubleValue() != number.intValue()
                || number.intValue() < 0) {
            throw invalid(field + " must be a non-negative integer");
        }
        return number.intValue();
    }

    static int ttlDays(Map<String, Object> input, int fallback) {
        int ttl = requiredInt(input, "ttlDays", fallback);
        if (!ScratchpadService.TTL_OPTIONS.contains(ttl)) {
            throw invalid("ttlDays must be one of 3, 7, or 14");
        }
        return ttl;
    }

    static void validateBodyCapacity(String body) {
        if (NotebookDocument.utf8Bytes(body) > ScratchpadService.MAX_BODY_BYTES) {
            throw quotaExceeded("Notebook capacity would be exceeded; nothing was written");
        }
    }

    static UUID requiredNotebookId(Map<String, Object> input) {
        String value = requiredText(input, "notebookId", true);
        return parseUuid(value);
    }

    static int cursorLine(Map<String, Object> input, int fallback) {
        if (input != null && input.containsKey("cursorLine")) {
            return requiredInt(input, "cursorLine", 1);
        }
        return requiredInt(input, "fromLine", fallback);
    }

    static int cursorParagraph(Map<String, Object> input, int fallback) {
        if (input != null && input.containsKey("cursorParagraph")) {
            return requiredInt(input, "cursorParagraph", 1);
        }
        return requiredInt(input, "fromParagraph", fallback);
    }

    static void validateCursor(ScratchpadNotebook notebook, Map<String, Object> input) {
        if (input == null) {
            return;
        }
        boolean hasCursor =
                input.containsKey("cursorLine") || input.containsKey("cursorParagraph");
        if (!hasCursor && !input.containsKey("cursorRevision")) {
            return;
        }
        long cursorRevision = requiredLong(input, "cursorRevision", -1);
        if (cursorRevision < 0 || cursorRevision != notebook.getRevision()) {
            throw new CpApiException(HttpStatus.CONFLICT, "SCRATCHPAD_CURSOR_STALE",
                    "The notebook changed after this cursor was issued");
        }
        if (input.containsKey("cursorLine") && input.containsKey("cursorParagraph")) {
            throw invalid("A cursor can carry either a line or paragraph position, not both");
        }
    }

    static Map<String, Object> notebookView(
            ScratchpadNotebook notebook, ScratchpadContainer container, Instant now) {
        boolean readable = notebook.isReadable(now);
        String body = readable ? notebook.getBodyMarkdown() : "";
        NotebookDocument.Stats stats = NotebookDocument.stats(body);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", notebook.getId());
        result.put("containerId", notebook.getContainerId());
        result.put("title", notebook.getTitle());
        result.put("ownerPrincipalType", container.getOwnerPrincipalType());
        result.put("ownerPrincipalId", container.getOwnerPrincipalId());
        result.put("homeScope", ScratchpadService.HOME_SCOPE_INSTANCE);
        result.put("revision", notebook.getRevision());
        result.put("ttlDays", (int) notebook.getTtlDays());
        result.put("expiresAt", notebook.getExpiresAt());
        result.put("archivedAt", notebook.getArchivedAt());
        result.put("createdAt", notebook.getCreatedAt());
        result.put("updatedAt", notebook.getUpdatedAt());
        result.put("stats", Map.of(
                "lines", stats.lines(),
                "nonEmptyLines", stats.nonEmptyLines(),
                "paragraphs", stats.paragraphs(),
                "codePoints", stats.codePoints(),
                "utf8Bytes", stats.utf8Bytes()));
        result.put("readable", readable);
        return result;
    }

    static Map<String, Object> exportView(
            ScratchpadNotebook notebook, ScratchpadContainer container, Instant now, String source) {
        Map<String, Object> result = notebookView(notebook, container, now);
        result.put("bodyMarkdown", notebook.getBodyMarkdown());
        result.put("source", source);
        return result;
    }

    static Map<String, Object> listView(
            ScratchpadContainer container, List<ScratchpadNotebook> notebooks, Instant now) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("containerId", container == null ? null : container.getId());
        result.put("ownerPrincipalType",
                container == null ? null : container.getOwnerPrincipalType());
        result.put("ownerPrincipalId",
                container == null ? null : container.getOwnerPrincipalId());
        result.put("homeScope", ScratchpadService.HOME_SCOPE_INSTANCE);
        result.put("notebooks", notebooks.stream()
                .map(notebook -> notebookView(notebook, container, now))
                .toList());
        return result;
    }

    static Map<String, Object> disclosureView(
            Map<String, Object> view, boolean masked, String maskedReason) {
        Map<String, Object> result = new LinkedHashMap<>(view);
        result.put("masked", masked);
        result.put("maskedReason", masked ? maskedReason : null);
        if (masked) {
            result.put("bodyMarkdown", "");
            Map<String, Object> zeroStats = Map.of(
                    "lines", 0,
                    "nonEmptyLines", 0,
                    "paragraphs", 0,
                    "codePoints", 0,
                    "utf8Bytes", 0);
            result.put("stats", zeroStats);
            result.put("status", zeroStats);
        }
        return result;
    }

    static Map<String, Object> readLines(ScratchpadNotebook notebook,
                                         ScratchpadContainer container,
                                         Map<String, Object> input,
                                         Instant now, boolean skipEmpty, int everyN) {
        int fromLine = cursorLine(input, 1);
        int maxLines = requiredInt(input, "maxLines", 50);
        if (maxLines < 1 || maxLines > ScratchpadService.MAX_READ_LINES) {
            throw invalid("maxLines must contain 1.." + ScratchpadService.MAX_READ_LINES);
        }
        NotebookDocument.LineSegment segment = NotebookDocument.readLines(
                notebook.getBodyMarkdown(), fromLine, maxLines, everyN, skipEmpty);
        Map<String, Object> result = notebookView(notebook, container, now);
        result.put("text", segment.text());
        result.put("fromLine", segment.startLine());
        result.put("toLine", segment.endLine());
        result.put("truncated", segment.cursor().nextLine()
                <= NotebookDocument.lineCount(notebook.getBodyMarkdown()));
        result.put("sampled", everyN > 1);
        result.put("mode", skipEmpty ? "skip_empty" : everyN > 1 ? "sampled" : "lines");
        result.put("cursor", Map.of(
                "revision", notebook.getRevision(),
                "nextLine", segment.cursor().nextLine()));
        result.put("source", "notebook.read");
        return result;
    }

    static Map<String, Object> readParagraphs(ScratchpadNotebook notebook,
                                              ScratchpadContainer container,
                                              Map<String, Object> input, Instant now) {
        int fromParagraph = cursorParagraph(input, 1);
        int maxParagraphs = requiredInt(input, "maxParagraphs", 20);
        if (maxParagraphs < 1 || maxParagraphs > ScratchpadService.MAX_READ_PARAGRAPHS) {
            throw invalid("maxParagraphs must contain 1.."
                    + ScratchpadService.MAX_READ_PARAGRAPHS);
        }
        NotebookDocument.ParagraphSegment segment = NotebookDocument.readParagraphs(
                notebook.getBodyMarkdown(), fromParagraph, maxParagraphs);
        Map<String, Object> result = notebookView(notebook, container, now);
        result.put("text", segment.text());
        result.put("fromParagraph", segment.startParagraph());
        result.put("toParagraph", segment.endParagraph());
        result.put("fromLine", segment.startLine());
        result.put("toLine", segment.endLine());
        result.put("truncated", segment.cursor().nextParagraph()
                <= NotebookDocument.paragraphCount(notebook.getBodyMarkdown()));
        result.put("sampled", false);
        result.put("mode", "paragraphs");
        result.put("cursor", Map.of(
                "revision", notebook.getRevision(),
                "nextLine", segment.cursor().nextLine(),
                "nextParagraph", segment.cursor().nextParagraph()));
        result.put("source", "notebook.read");
        return result;
    }

    static Map<String, Object> readSearch(ScratchpadNotebook notebook,
                                          ScratchpadContainer container,
                                          Map<String, Object> input, Instant now) {
        String query = requiredText(input, "query", true);
        int limit = requiredInt(input, "maxLines", 20);
        if (limit < 1 || limit > ScratchpadService.MAX_SEARCH_RESULTS) {
            throw invalid("maxLines must contain 1.."
                    + ScratchpadService.MAX_SEARCH_RESULTS + " in search mode");
        }
        int fromLine = cursorLine(input, 1);
        NotebookDocument.SearchResult search = NotebookDocument.search(
                notebook.getBodyMarkdown(), query, fromLine, limit);
        Map<String, Object> result = notebookView(notebook, container, now);
        result.put("hits", search.hits().stream().map(hit -> Map.of(
                "line", hit.line(), "text", hit.text())).toList());
        result.put("fromLine", fromLine);
        result.put("toLine", search.hits().isEmpty()
                ? Math.max(0, search.nextLine() - 1)
                : search.hits().getLast().line());
        result.put("truncated", search.nextLine()
                <= NotebookDocument.lineCount(notebook.getBodyMarkdown()));
        result.put("sampled", false);
        result.put("mode", "search");
        result.put("cursor", Map.of(
                "revision", notebook.getRevision(),
                "nextLine", search.nextLine()));
        result.put("source", "notebook.search");
        return result;
    }

    static String writeHash(String operation, Map<String, Object> input) {
        Map<String, Object> material = new LinkedHashMap<>();
        if (input != null) {
            input.forEach((key, value) -> {
                if (!"operationKey".equals(key) && !"revision".equals(key) && value != null) {
                    material.put(key, value);
                }
            });
        }
        StringBuilder canonical = new StringBuilder(operation);
        new TreeMap<>(material).forEach((key, value) -> canonical.append('\n')
                .append(key).append('=').append(value));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    static String importedBlock(String filename, String content) {
        String name = filename == null || filename.isBlank()
                ? "Imported file" : filename.replace("\r", " ").replace("\n", " ");
        return "## Imported: " + name + "\n\n" + content;
    }

    static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "SCRATCHPAD_NOTEBOOK_NOT_FOUND",
                "Scratchpad notebook not found");
    }

    static CpApiException expired() {
        return new CpApiException(HttpStatus.GONE, "SCRATCHPAD_NOTEBOOK_EXPIRED",
                "The expired notebook is awaiting recovery");
    }

    static CpApiException conflict(long actual, long expected) {
        return new CpApiException(HttpStatus.CONFLICT, "SCRATCHPAD_CONFLICT",
                "Notebook revision is " + actual + ", caller read " + expected
                        + "; re-read before writing");
    }

    static CpApiException quotaExceeded(String message) {
        return new CpApiException(HttpStatus.TOO_MANY_REQUESTS, "SCRATCHPAD_QUOTA_EXCEEDED",
                message);
    }

    static CpApiException invalid(String message) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }

    static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A valid UUID is required", error);
        }
    }

    private static long requiredLong(Map<String, Object> input, String field, long fallback) {
        if (input == null || !input.containsKey(field)) {
            if (fallback >= 0) {
                return fallback;
            }
            throw invalid(field + " is required");
        }
        Object raw = input.get(field);
        if (!(raw instanceof Number number) || number.longValue() < 0
                || number.doubleValue() != number.longValue()) {
            throw invalid(field + " must be a non-negative integer");
        }
        return number.longValue();
    }
}
