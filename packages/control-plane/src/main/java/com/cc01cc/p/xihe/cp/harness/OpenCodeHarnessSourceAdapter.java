package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentSourceKind;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentStatus;
import org.springframework.stereotype.Component;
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
 * Read-only adapter for OpenCode's single SQLite store.
 *
 * <p>User text comes from {@code session_message.data.text}; assistant text
 * and tool calls are expanded from {@code data.content}. Synthetic/idle
 * injection rows are never projected into imported history.</p>
 */
@Component
public class OpenCodeHarnessSourceAdapter implements HarnessSourceAdapter {

    static final int MAX_EVENTS = 20_000;
    static final int MAX_PART_TEXT = 16_000_000;

    private final Path dbPath;
    private final Path root;
    private final ObjectMapper mapper = new ObjectMapper();

    public OpenCodeHarnessSourceAdapter() {
        this(defaultDbPath());
    }

    OpenCodeHarnessSourceAdapter(Path dbPath) {
        this.dbPath = dbPath == null ? null : dbPath.toAbsolutePath().normalize();
        this.root = this.dbPath == null ? null : this.dbPath.getParent();
    }

    @Override
    public String sourceKind() {
        return "opencode";
    }

    @Override
    public String sourceId() {
        return "opencode:" + sha256(dbPath == null ? "" : dbPath.toString()).substring(0, 16);
    }

    @Override
    public String label() {
        return "OpenCode";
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
        return HarnessSqlite.available() ? "OPENCODE_DB_NOT_FOUND"
                : HarnessSqlite.unavailableReason();
    }

    @Override
    public List<SessionDescriptor> listSessions() throws IOException {
        try (HarnessSqlite.Database database = HarnessSqlite.openReadOnly(dbPath)) {
            List<Map<String, Object>> rows = database.query(
                    "SELECT id, title, directory, time_created, time_updated"
                            + " FROM session_v2 ORDER BY time_updated DESC LIMIT 2000");
            String hash = sourceHash();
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
                        firstNonBlank(text(row, "title"), "OpenCode session"),
                        "mtime:" + updated,
                        hash,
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
                    "SELECT COUNT(*) AS n FROM session_message"
                            + " WHERE session_id = ? AND type IN ('user','assistant')",
                    sourceSessionId);
            List<Map<String, Object>> attachments = database.query(
                    "SELECT COALESCE(SUM(json_array_length(coalesce("
                            + "json_extract(data, '$.files'), json('[]')))), 0) AS n"
                            + " FROM session_message WHERE session_id = ? AND type = 'user'"
                            + " AND json_valid(data)",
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
                            + " FROM session_v2 WHERE id = ?",
                    sourceSessionId);
            if (sessions.isEmpty()) {
                throw new IOException("OpenCode session was not found");
            }
            Map<String, Object> session = sessions.getFirst();
            List<Map<String, Object>> messages = database.query(
                    "SELECT id, type, time_created, data FROM session_message"
                            + " WHERE session_id = ? AND type IN ('user','assistant')"
                            + " AND json_valid(data) AND length(data) <= ?"
                            + " ORDER BY seq LIMIT ?",
                    sourceSessionId, MAX_PART_TEXT, MAX_EVENTS);
            List<SourceEvent> events = new ArrayList<>();
            long sequence = 0;
            for (Map<String, Object> row : messages) {
                JsonNode data = parse(text(row, "data"));
                if (data == null) {
                    continue;
                }
                String id = text(row, "id");
                String type = text(row, "type");
                Instant time = instant(number(data.path("time"), "created",
                        number(row, "time_created")));
                if ("user".equals(type)) {
                    String content = clip(data.path("text").asText(""));
                    if (!content.isBlank()) {
                        events.add(event(id, sequence++, "user", "message", content,
                                null, time, attachments(data.path("files"), id)));
                    }
                } else {
                    JsonNode content = data.path("content");
                    if (content.isArray()) {
                        StringBuilder text = new StringBuilder();
                        for (JsonNode block : content) {
                            String blockType = block.path("type").asText("");
                            if ("text".equals(blockType)) {
                                append(text, block.path("text").asText(""));
                            }
                        }
                        String combined = clip(text.toString());
                        if (!combined.isBlank()) {
                            events.add(event(id, sequence++, "assistant", "message",
                                    combined, null, time, List.of()));
                        }
                        int toolIndex = 0;
                        for (JsonNode block : content) {
                            if (!"tool".equals(block.path("type").asText(""))) {
                                continue;
                            }
                            String tool = firstNonBlank(block.path("name").asText(""), "tool");
                            String status = block.path("state").path("status").asText("");
                            String toolText = status.isBlank()
                                    ? tool : tool + " (" + status + ")";
                            events.add(event(
                                    id + ":tool:" + toolIndex++,
                                    sequence++, "tool", "tool_call", toolText, tool,
                                    time, List.of()));
                        }
                    }
                }
            }
            long created = number(session, "time_created");
            long updated = number(session, "time_updated");
            return new SessionPayload(
                    new SessionDescriptor(
                            sourceSessionId,
                            firstNonBlank(text(session, "title"), "OpenCode session"),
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
                || !attachment.sourceRef().startsWith("message:")) {
            return Optional.empty();
        }
        String[] parts = attachment.sourceRef().split(":");
        if (parts.length != 4 || !"file".equals(parts[2])) {
            return Optional.empty();
        }
        int index;
        try {
            index = Integer.parseInt(parts[3]);
        } catch (NumberFormatException error) {
            return Optional.empty();
        }
        try (HarnessSqlite.Database database = HarnessSqlite.openReadOnly(dbPath)) {
            List<Map<String, Object>> rows = database.query(
                    "SELECT data FROM session_message WHERE id = ?", parts[1]);
            if (rows.isEmpty()) {
                throw new IOException("Attachment message is missing");
            }
            JsonNode data = parse(text(rows.getFirst(), "data"));
            JsonNode files = data == null ? null : data.path("files");
            if (files == null || !files.isArray() || index >= files.size()) {
                return Optional.empty();
            }
            JsonNode file = files.get(index);
            byte[] bytes = decode(file);
            if (bytes == null) {
                return Optional.empty();
            }
            return Optional.of(new AttachmentContent(
                    new ByteArrayInputStream(bytes),
                    firstNonBlank(file.path("filename").asText(""),
                            attachment.originalName()),
                    firstNonBlank(file.path("mime").asText(""),
                            attachment.mimeType()),
                    bytes.length));
        }
    }

    private List<SourceAttachment> attachments(JsonNode files, String messageId) {
        if (files == null || !files.isArray()) {
            return List.of();
        }
        List<SourceAttachment> attachments = new ArrayList<>();
        for (int index = 0; index < files.size(); index++) {
            JsonNode file = files.get(index);
            String data = file.path("data").asText("");
            String url = file.path("url").asText("");
            String filename = firstNonBlank(file.path("filename").asText(""), "attachment");
            String mime = firstNonBlank(file.path("mime").asText(""),
                    "application/octet-stream");
            long size = data.isBlank()
                    ? 0 : Math.max(0, data.length() * 3L / 4);
            AttachmentSourceKind kind = data.isBlank()
                    ? AttachmentSourceKind.FILE_PATH : AttachmentSourceKind.INLINE_BASE64;
            if (url.startsWith("data:")) {
                kind = AttachmentSourceKind.INLINE_BASE64;
                int comma = url.indexOf(',');
                if (comma > 0) {
                    size = Math.max(size, (url.length() - comma) * 3L / 4);
                }
            }
            attachments.add(new SourceAttachment(
                    kind,
                    "message:" + messageId + ":file:" + index,
                    filename,
                    mime,
                    size,
                    AttachmentStatus.METADATA_ONLY,
                    null));
        }
        return List.copyOf(attachments);
    }

    private static byte[] decode(JsonNode file) throws IOException {
        String data = file.path("data").asText("");
        String url = file.path("url").asText("");
        String payload = data;
        if (payload.isBlank() && url.startsWith("data:")) {
            int comma = url.indexOf(',');
            if (comma > 0 && url.substring(0, comma).contains(";base64")) {
                payload = url.substring(comma + 1);
            }
        }
        if (payload.isBlank()) {
            return null;
        }
        if (payload.length() > HarnessAttachmentProcessor.MAX_ATTACHMENT_BYTES * 2) {
            throw new IOException("Attachment is too large");
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(payload);
            if (bytes.length > HarnessAttachmentProcessor.MAX_ATTACHMENT_BYTES) {
                throw new IOException("Attachment is too large");
            }
            return bytes;
        } catch (IllegalArgumentException error) {
            throw new IOException("Attachment base64 is invalid", error);
        }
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

    private static void append(StringBuilder target, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (!target.isEmpty()) {
            target.append('\n');
        }
        target.append(value);
    }

    private static String clip(String value) {
        return HarnessJsonl.text(value, 2_000_000);
    }

    private static Instant instant(long epochMillis) {
        return epochMillis <= 0 ? null : Instant.ofEpochMilli(epochMillis);
    }

    private static long number(JsonNode node, String key, long fallback) {
        long value = node.path(key).asLong(0);
        return value <= 0 ? fallback : value;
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

    private static Path defaultDbPath() {
        String explicit = System.getenv("OPENCODE_DB");
        if (explicit != null && !explicit.isBlank()) {
            return Path.of(explicit.trim());
        }
        String data = System.getenv("OPENCODE_DATA");
        if (data != null && !data.isBlank()) {
            return Path.of(data.trim()).resolve("opencode.db");
        }
        return Path.of(System.getProperty("user.home"), ".local", "share",
                "opencode", "opencode.db");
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
}
