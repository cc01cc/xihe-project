package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentSourceKind;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Shared read-only adapter for the Kilo-family SQLite stores (Kilo, MiMo).
 *
 * <p>The transcript is {@code session -> message -> part}; only text, tool
 * calls and file references are projected. Synthetic/ignored text is excluded
 * so AGENTS.md and skill-catalog injections never become imported history.</p>
 */
abstract class KiloFamilyHarnessSourceAdapter implements HarnessSourceAdapter {

    static final int MAX_FILES = 2_000;
    static final int MAX_EVENTS = 20_000;
    static final int MAX_PART_TEXT = 16_000_000;

    private final Path dbPath;
    private final Path root;
    private final String sourceKind;
    private final String label;
    private final String missingReason;
    private final ObjectMapper mapper = new ObjectMapper();

    KiloFamilyHarnessSourceAdapter(
            Path dbPath, String sourceKind, String label, String missingReason) {
        this.dbPath = dbPath == null ? null : dbPath.toAbsolutePath().normalize();
        this.root = this.dbPath == null ? null : this.dbPath.getParent();
        this.sourceKind = sourceKind;
        this.label = label;
        this.missingReason = missingReason;
    }

    static Path defaultDbPath(String environment, String relativePath) {
        String configured = System.getenv(environment);
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.trim());
        }
        return Path.of(System.getProperty("user.home"), ".local", "share")
                .resolve(relativePath);
    }

    @Override
    public String sourceKind() {
        return sourceKind;
    }

    @Override
    public String sourceId() {
        return sourceKind + ":" + sha256(dbPath == null ? "" : dbPath.toString())
                .substring(0, 16);
    }

    @Override
    public String label() {
        return label;
    }

    @Override
    public boolean available() {
        return HarnessSqlite.available()
                && dbPath != null
                && Files.isRegularFile(dbPath, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(dbPath);
    }

    @Override
    public String unavailableReason() {
        if (!HarnessSqlite.available()) {
            return HarnessSqlite.unavailableReason();
        }
        return missingReason;
    }

    @Override
    public List<SessionDescriptor> listSessions() throws IOException {
        try (HarnessSqlite.Database database = HarnessSqlite.openReadOnly(dbPath)) {
            List<Map<String, Object>> rows = database.query(
                    "SELECT id, title, directory, time_created, time_updated"
                            + " FROM session ORDER BY time_updated DESC LIMIT ?",
                    MAX_FILES);
            String sourceHash = sourceHash();
            List<SessionDescriptor> sessions = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                String id = text(row, "id");
                if (id.isBlank()) {
                    continue;
                }
                long created = number(row, "time_created");
                long updated = number(row, "time_updated");
                sessions.add(new SessionDescriptor(
                        id,
                        firstNonBlank(text(row, "title"), sourceKind + " session"),
                        "mtime:" + updated,
                        sourceHash,
                        instant(created),
                        instant(updated),
                        text(row, "directory")));
            }
            return List.copyOf(sessions);
        }
    }

    @Override
    public SessionPreview preview(String sourceSessionId) throws IOException {
        try (HarnessSqlite.Database database = HarnessSqlite.openReadOnly(dbPath)) {
            List<Map<String, Object>> events = database.query(
                    "SELECT COUNT(*) AS n FROM part p JOIN message m ON p.message_id = m.id"
                            + " WHERE m.session_id = ?"
                            + " AND json_extract(p.data, '$.type') IN ('text','tool','file')"
                            + " AND (json_extract(p.data, '$.type') <> 'text'"
                            + " OR (coalesce(json_extract(p.data, '$.synthetic'), 0) NOT IN (1,'true')"
                            + " AND coalesce(json_extract(p.data, '$.ignored'), 0) NOT IN (1,'true')))",
                    sourceSessionId);
            List<Map<String, Object>> attachments = database.query(
                    "SELECT COUNT(*) AS n FROM part p JOIN message m ON p.message_id = m.id"
                            + " WHERE m.session_id = ?"
                            + " AND json_extract(p.data, '$.type') = 'file'",
                    sourceSessionId);
            return new SessionPreview(
                    sourceSessionId,
                    (int) number(events.isEmpty() ? Map.of() : events.getFirst(), "n"),
                    (int) number(attachments.isEmpty() ? Map.of() : attachments.getFirst(), "n"));
        }
    }

    @Override
    public SessionPayload read(String sourceSessionId) throws IOException {
        try (HarnessSqlite.Database database = HarnessSqlite.openReadOnly(dbPath)) {
            List<Map<String, Object>> sessions = database.query(
                    "SELECT id, title, directory, time_created, time_updated"
                            + " FROM session WHERE id = ?",
                    sourceSessionId);
            if (sessions.isEmpty()) {
                throw new IOException("Kilo-family session was not found");
            }
            Map<String, Object> session = sessions.getFirst();
            List<Map<String, Object>> parts = database.query(
                    "SELECT p.id AS part_id, p.data AS part_data,"
                            + " m.time_created AS message_time,"
                            + " json_extract(m.data, '$.role') AS role"
                            + " FROM part p JOIN message m ON p.message_id = m.id"
                            + " WHERE m.session_id = ? AND length(p.data) <= ?"
                            + " ORDER BY m.time_created, m.id, p.id LIMIT ?",
                    sourceSessionId, MAX_PART_TEXT, MAX_EVENTS);
            List<SourceEvent> events = new ArrayList<>();
            long sequence = 0;
            for (Map<String, Object> row : parts) {
                JsonNode part = parse(text(row, "part_data"));
                if (part == null) {
                    continue;
                }
                String type = part.path("type").asText("");
                if ("text".equals(type)) {
                    if (part.path("synthetic").asBoolean(false)
                            || part.path("ignored").asBoolean(false)) {
                        continue;
                    }
                    String content = clip(part.path("text").asText(""));
                    if (content.isBlank()) {
                        continue;
                    }
                    events.add(event(
                            text(row, "part_id"), sequence++,
                            role(text(row, "role")), "message", content, null,
                            epoch(row, "message_time"), List.of()));
                } else if ("tool".equals(type)) {
                    String tool = firstNonBlank(part.path("tool").asText(""), "tool");
                    String status = part.path("state").path("status").asText("");
                    String content = status.isBlank() ? tool : tool + " (" + status + ")";
                    events.add(event(
                            text(row, "part_id"), sequence++,
                            "tool", "tool_call", content, tool,
                            epoch(row, "message_time"), List.of()));
                } else if ("file".equals(type)) {
                    SourceAttachment attachment = attachment(part, text(row, "part_id"));
                    events.add(event(
                            text(row, "part_id"), sequence++,
                            role(text(row, "role")), "attachment",
                            "[attachment] " + attachment.originalName(),
                            null, epoch(row, "message_time"), List.of(attachment)));
                }
            }
            long created = number(session, "time_created");
            long updated = number(session, "time_updated");
            return new SessionPayload(
                    new SessionDescriptor(
                            sourceSessionId,
                            firstNonBlank(text(session, "title"), sourceKind + " session"),
                            "mtime:" + updated,
                            sourceHash(),
                            instant(created),
                            instant(updated),
                            text(session, "directory")),
                    List.copyOf(events));
        }
    }

    @Override
    public Optional<AttachmentContent> openAttachment(SourceAttachment attachment)
            throws IOException {
        if (attachment == null || attachment.sourceRef() == null
                || !attachment.sourceRef().startsWith("part:")) {
            return Optional.empty();
        }
        String partId = attachment.sourceRef().substring("part:".length());
        try (HarnessSqlite.Database database = HarnessSqlite.openReadOnly(dbPath)) {
            List<Map<String, Object>> rows = database.query(
                    "SELECT data FROM part WHERE id = ?", partId);
            if (rows.isEmpty()) {
                throw new IOException("Attachment part is missing");
            }
            JsonNode part = parse(text(rows.getFirst(), "data"));
            if (part == null) {
                throw new IOException("Attachment part is not valid JSON");
            }
            String url = part.path("url").asText("");
            if (!url.startsWith("data:")) {
                return Optional.empty();
            }
            DataUrl decoded = decodeDataUrl(url);
            return Optional.of(new AttachmentContent(
                    new ByteArrayInputStream(decoded.bytes()),
                    firstNonBlank(part.path("filename").asText(""), attachment.originalName()),
                    firstNonBlank(part.path("mime").asText(""), decoded.mimeType()),
                    decoded.bytes().length));
        }
    }

    private SourceAttachment attachment(JsonNode part, String partId) {
        String url = part.path("url").asText("");
        AttachmentSourceKind kind = url.startsWith("data:")
                ? AttachmentSourceKind.INLINE_BASE64 : AttachmentSourceKind.FILE_PATH;
        String filename = firstNonBlank(
                part.path("filename").asText(""), "attachment");
        String mime = firstNonBlank(
                part.path("mime").asText(""), "application/octet-stream");
        long size = 0;
        if (url.startsWith("data:")) {
            int comma = url.indexOf(',');
            if (comma > 0) {
                size = Math.max(0, (url.length() - comma) * 3L / 4);
            }
        }
        return new SourceAttachment(
                kind,
                "part:" + partId,
                filename,
                mime,
                size,
                AttachmentStatus.METADATA_ONLY,
                null);
    }

    private String sourceHash() throws IOException {
        List<Path> files = new ArrayList<>();
        files.add(dbPath);
        for (String suffix : List.of("-wal", "-shm")) {
            Path sidecar = Path.of(dbPath + suffix);
            if (Files.isRegularFile(sidecar, LinkOption.NOFOLLOW_LINKS)) {
                files.add(sidecar);
            }
        }
        files.sort(Comparator.comparing(Path::toString));
        return HarnessFileTree.metadataHash(root, files);
    }

    private JsonNode parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(value);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static SourceEvent event(
            String id,
            long sequence,
            String role,
            String eventType,
            String content,
            String toolName,
            Instant occurredAt,
            List<SourceAttachment> attachments) {
        return new SourceEvent(
                id, sequence, role, eventType, content, toolName,
                occurredAt, sha256(content), List.copyOf(attachments));
    }

    private static String clip(String value) {
        return HarnessJsonl.text(value, 2_000_000);
    }

    private static String role(String value) {
        return value == null || value.isBlank() ? "user" : value;
    }

    private static Instant instant(long epochMillis) {
        return epochMillis <= 0 ? null : Instant.ofEpochMilli(epochMillis);
    }

    private static Instant epoch(Map<String, Object> row, String key) {
        return instant(number(row, key));
    }

    private static long number(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value instanceof Number number ? number.longValue() : 0;
    }

    private static String text(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private static String firstNonBlank(String first, String second) {
        return first == null || first.isBlank() ? second : first;
    }

    private static DataUrl decodeDataUrl(String value) throws IOException {
        int comma = value.indexOf(',');
        if (comma < 0 || !value.substring(0, comma).contains(";base64")) {
            throw new IOException("Attachment is not a base64 data URL");
        }
        String mime = value.substring(5, value.indexOf(';'));
        String payload = value.substring(comma + 1);
        if (payload.length() > HarnessAttachmentProcessor.MAX_ATTACHMENT_BYTES * 2) {
            throw new IOException("Attachment data URL is too large");
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(payload);
            if (bytes.length > HarnessAttachmentProcessor.MAX_ATTACHMENT_BYTES) {
                throw new IOException("Attachment is too large");
            }
            return new DataUrl(bytes, mime);
        } catch (IllegalArgumentException error) {
            throw new IOException("Attachment base64 is invalid", error);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private record DataUrl(byte[] bytes, String mimeType) {
    }
}
