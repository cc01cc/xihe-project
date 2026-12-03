package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentSourceKind;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.AttachmentStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only adapter for Codex Desktop rollout JSONL files.
 *
 * <p>The adapter groups rollout files by thread-level {@code session_id}; the
 * file-level {@code id} is deliberately never used as the session identity.</p>
 */
@Component
public class CodexHarnessSourceAdapter implements HarnessSourceAdapter {

    static final int MAX_FILES = 500;
    static final int MAX_LINES_PER_FILE = 200_000;

    private final Path root;
    private final ObjectMapper mapper;
    private final int maxFiles;
    private volatile Map<String, List<Path>> filesBySession = Map.of();

    public CodexHarnessSourceAdapter() {
        this(defaultRoot());
    }

    CodexHarnessSourceAdapter(Path root) {
        this(root, MAX_FILES);
    }

    CodexHarnessSourceAdapter(Path root, int maxFiles) {
        this.root = root == null ? null : root.toAbsolutePath().normalize();
        this.mapper = new ObjectMapper();
        this.maxFiles = Math.max(1, maxFiles);
    }

    @Override
    public String sourceKind() {
        return "codex";
    }

    @Override
    public String sourceId() {
        return "codex:" + HarnessFileTree.sha256(
                root == null ? "" : root.toString()).substring(0, 16);
    }

    @Override
    public String label() {
        return "Codex Desktop";
    }

    @Override
    public boolean available() {
        return root != null
                && (Files.isDirectory(root.resolve("sessions"))
                || Files.isDirectory(root.resolve("archived_sessions")));
    }

    @Override
    public String unavailableReason() {
        return "CODEX_SESSIONS_NOT_FOUND";
    }

    @Override
    public List<SessionDescriptor> listSessions() throws IOException {
        Map<String, MutableSession> grouped = new LinkedHashMap<>();
        for (Path file : sessionFiles()) {
            Header header = header(file);
            if (header == null || header.sessionId().isBlank()) {
                continue;
            }
            MutableSession session = grouped.computeIfAbsent(
                    header.sessionId(), ignored -> new MutableSession(header));
            session.add(file, header);
        }
        Map<String, List<Path>> snapshot = new LinkedHashMap<>();
        for (MutableSession session : grouped.values()) {
            snapshot.put(session.header.sessionId(), session.files());
        }
        filesBySession = Map.copyOf(snapshot);
        Map<String, String> titles = sessionTitles();
        return grouped.values().stream()
                .sorted(Comparator.comparing(
                        (MutableSession session) -> session.endedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .map(session -> session.descriptor(
                        root,
                        titles.getOrDefault(session.header.sessionId(), "")))
                .toList();
    }

    @Override
    public SessionPreview preview(String sourceSessionId) throws IOException {
        List<Path> files = files(sourceSessionId);
        int events = 0;
        int attachments = 0;
        for (Path file : files) {
            Counter counter = new Counter();
            eachMessage(file, (rootNode, payload) -> {
                counter.events++;
                counter.attachments += attachmentCount(payload.path("content"));
            });
            events += counter.events;
            attachments += counter.attachments;
        }
        return new SessionPreview(sourceSessionId, events, attachments);
    }

    @Override
    public SessionPayload read(String sourceSessionId) throws IOException {
        List<Path> files = files(sourceSessionId);
        if (files.isEmpty()) {
            throw new IOException("Codex session was not found");
        }
        Header header = header(files.getFirst());
        if (header == null) {
            throw new IOException("Codex session metadata is unavailable");
        }
        String title = sessionTitles().getOrDefault(header.sessionId(), "");
        List<SourceEvent> events = new ArrayList<>();
        long sequence = 0;
        for (Path file : files) {
            long[] next = {sequence};
            eachMessage(file, (rootNode, payload) -> {
                String text = textOf(payload.path("content"));
                if (!text.isBlank()) {
                    events.add(new SourceEvent(
                            textId(payload),
                            next[0]++,
                            role(payload.path("role").asText("")),
                            "message",
                            text,
                            null,
                            timestamp(rootNode),
                            "",
                            attachments(payload.path("content"))));
                }
            });
            sequence = next[0];
        }
        return new SessionPayload(
                new SessionDescriptor(
                        header.sessionId(),
                        title.isBlank() ? "Codex session" : title,
                        "mtime:" + lastModified(files),
                        HarnessFileTree.metadataHash(root, files),
                        header.startedAt(),
                        lastModifiedInstant(files),
                        header.cwd()),
                List.copyOf(events));
    }

    private List<Path> files(String sourceSessionId) throws IOException {
        Map<String, List<Path>> snapshot = filesBySession;
        List<Path> cached = snapshot.get(sourceSessionId);
        if (cached != null) {
            return cached;
        }
        listSessions();
        return filesBySession.getOrDefault(sourceSessionId, List.of());
    }

    private List<Path> sessionFiles() throws IOException {
        List<Path> files = new ArrayList<>();
        for (String directory : List.of("sessions", "archived_sessions")) {
            Path source = root.resolve(directory);
            if (Files.isDirectory(source)) {
                files.addAll(HarnessFileTree.files(
                        source,
                        file -> file.getFileName().toString().matches("rollout-.*\\.jsonl"),
                        maxFiles - files.size()));
            }
            if (files.size() >= maxFiles) {
                break;
            }
        }
        files.sort(Comparator.comparing(Path::toString));
        return List.copyOf(files);
    }

    private Header header(Path file) throws IOException {
        Header[] result = {null};
        HarnessJsonl.forEachLine(file, 64, line -> {
            if (result[0] != null) {
                return;
            }
            JsonNode node = parse(line);
            if (node != null && "session_meta".equals(node.path("type").asText())) {
                JsonNode payload = node.path("payload");
                String sessionId = payload.path("session_id").asText(
                        payload.path("id").asText(""));
                result[0] = new Header(
                        sessionId,
                        payload.path("cwd").asText(""),
                        timestamp(node));
            }
        });
        return result[0];
    }

    private Map<String, String> sessionTitles() {
        Path index = root.resolve("session_index.jsonl");
        if (!Files.isRegularFile(index)) {
            return Map.of();
        }
        Map<String, String> titles = new LinkedHashMap<>();
        try {
            HarnessJsonl.forEachLine(index, 50_000, line -> {
                JsonNode node = parse(line);
                String id = node == null ? "" : node.path("id").asText("");
                String title = node == null ? "" : node.path("thread_name").asText("");
                if (!id.isBlank() && !title.isBlank()) {
                    titles.put(id, title);
                }
            });
        } catch (IOException ignored) {
            return Map.of();
        }
        return titles;
    }

    private void eachMessage(Path file, MessageConsumer consumer) throws IOException {
        HarnessJsonl.forEachLine(file, MAX_LINES_PER_FILE, line -> {
            JsonNode node = parse(line);
            if (node == null || !"response_item".equals(node.path("type").asText())) {
                return;
            }
            JsonNode payload = node.path("payload");
            if (!"message".equals(payload.path("type").asText())) {
                return;
            }
            String role = payload.path("role").asText("");
            if (!"user".equals(role) && !"assistant".equals(role)) {
                return;
            }
            consumer.accept(node, payload);
        });
    }

    private JsonNode parse(String line) {
        try {
            return mapper.readTree(line);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static String textOf(JsonNode content) {
        if (!content.isArray()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode block : content) {
            String type = block.path("type").asText("");
            if ("input_text".equals(type)
                    || "output_text".equals(type)
                    || "text".equals(type)) {
                if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(block.path("text").asText(""));
            }
        }
        return HarnessJsonl.text(text.toString(), 2_000_000);
    }

    private static List<SourceAttachment> attachments(JsonNode content) {
        List<SourceAttachment> attachments = new ArrayList<>();
        if (!content.isArray()) {
            return List.of();
        }
        for (JsonNode block : content) {
            String type = block.path("type").asText("");
            if (!"input_image".equals(type)
                    && !"input_file".equals(type)
                    && !"image".equals(type)
                    && !"file".equals(type)) {
                continue;
            }
            String fingerprint = HarnessFileTree.sha256(block.toString());
            attachments.add(new SourceAttachment(
                    "input_image".equals(type) || "image".equals(type)
                            ? AttachmentSourceKind.OTHER : AttachmentSourceKind.FILE_PATH,
                    type + ":" + fingerprint,
                    type,
                    block.path("mime_type").asText("application/octet-stream"),
                    0,
                    AttachmentStatus.METADATA_ONLY,
                    null));
        }
        return List.copyOf(attachments);
    }

    private static int attachmentCount(JsonNode content) {
        if (!content.isArray()) {
            return 0;
        }
        int count = 0;
        for (JsonNode block : content) {
            String type = block.path("type").asText("");
            if ("input_image".equals(type) || "input_file".equals(type)
                    || "image".equals(type) || "file".equals(type)) {
                count++;
            }
        }
        return count;
    }

    private static String textId(JsonNode payload) {
        String id = payload.path("id").asText("");
        return id;
    }

    private static String role(String role) {
        return "assistant".equals(role) ? "assistant" : "user";
    }

    private static Instant timestamp(JsonNode node) {
        Instant parsed = HarnessJsonl.instant(node.path("timestamp").asText(""));
        return parsed == null
                ? HarnessJsonl.instant(node.path("payload").path("timestamp").asText(""))
                : parsed;
    }

    private static Instant lastModifiedInstant(List<Path> files) throws IOException {
        long value = lastModified(files);
        return value == 0 ? null : Instant.ofEpochMilli(value);
    }

    private static long lastModified(List<Path> files) throws IOException {
        long value = 0;
        for (Path file : files) {
            value = Math.max(value, Files.getLastModifiedTime(file).toMillis());
        }
        return value;
    }

    private static Path defaultRoot() {
        String configured = System.getenv("CODEX_HOME");
        return configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".codex")
                : Path.of(configured);
    }

    private record Header(String sessionId, String cwd, Instant startedAt) {
    }

    private static final class MutableSession {
        private final Header header;
        private final List<Path> files = new ArrayList<>();
        private Instant endedAt;

        private MutableSession(Header header) {
            this.header = header;
            this.endedAt = header.startedAt();
        }

        private void add(Path file, Header next) throws IOException {
            files.add(file);
            Instant modified = Instant.ofEpochMilli(
                    Files.getLastModifiedTime(file).toMillis());
            endedAt = later(endedAt, modified);
            if (next.startedAt() != null) {
                endedAt = later(endedAt, next.startedAt());
            }
        }

        private List<Path> files() {
            return List.copyOf(files);
        }

        private SessionDescriptor descriptor(Path sourceRoot, String title) {
            try {
                return new SessionDescriptor(
                        header.sessionId(),
                        title.isBlank() ? "Codex session" : title,
                        "mtime:" + lastModified(files),
                        HarnessFileTree.metadataHash(sourceRoot, files),
                        header.startedAt(),
                        endedAt,
                        header.cwd());
            } catch (IOException error) {
                throw new IllegalArgumentException(
                        "Codex session metadata is unavailable", error);
            }
        }

        private static Instant later(Instant left, Instant right) {
            if (left == null) {
                return right;
            }
            return right == null || left.isAfter(right) ? left : right;
        }
    }

    private static final class Counter {
        private int events;
        private int attachments;
    }

    @FunctionalInterface
    private interface MessageConsumer {
        void accept(JsonNode root, JsonNode payload) throws IOException;
    }
}
