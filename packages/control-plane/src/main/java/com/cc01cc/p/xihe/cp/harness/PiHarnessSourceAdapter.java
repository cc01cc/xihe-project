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

/** Read-only adapter for Pi's one-file-per-session JSONL history. */
@Component
public class PiHarnessSourceAdapter implements HarnessSourceAdapter {

    static final int MAX_FILES = 500;
    static final int MAX_LINES_PER_FILE = 200_000;

    private final Path root;
    private final ObjectMapper mapper;
    private final int maxFiles;
    private volatile Map<String, Path> filesBySession = Map.of();

    public PiHarnessSourceAdapter() {
        this(defaultRoot());
    }

    PiHarnessSourceAdapter(Path root) {
        this(root, MAX_FILES);
    }

    PiHarnessSourceAdapter(Path root, int maxFiles) {
        this.root = root == null ? null : root.toAbsolutePath().normalize();
        this.mapper = new ObjectMapper();
        this.maxFiles = Math.max(1, maxFiles);
    }

    @Override
    public String sourceKind() {
        return "pi";
    }

    @Override
    public String sourceId() {
        return "pi:" + HarnessFileTree.sha256(
                root == null ? "" : root.toString()).substring(0, 16);
    }

    @Override
    public String label() {
        return "Pi";
    }

    @Override
    public boolean available() {
        return root != null && Files.isDirectory(root.resolve("sessions"));
    }

    @Override
    public String unavailableReason() {
        return "PI_SESSIONS_NOT_FOUND";
    }

    @Override
    public List<SessionDescriptor> listSessions() throws IOException {
        Map<String, Info> infos = new LinkedHashMap<>();
        for (Path file : sessionFiles()) {
            Info info = info(file);
            if (info != null && !info.sessionId().isBlank()) {
                infos.putIfAbsent(info.sessionId(), info);
            }
        }
        Map<String, Path> snapshot = new LinkedHashMap<>();
        for (Info info : infos.values()) {
            snapshot.put(info.sessionId(), info.file());
        }
        filesBySession = Map.copyOf(snapshot);
        return infos.values().stream()
                .sorted(Comparator.comparing(Info::updatedAt).reversed())
                .map(info -> new SessionDescriptor(
                        info.sessionId(),
                        info.title(),
                        "mtime:" + info.updatedAt(),
                        HarnessFileTree.metadataHash(root, List.of(info.file())),
                        info.startedAt(),
                        Instant.ofEpochMilli(info.updatedAt()),
                        info.cwd()))
                .toList();
    }

    @Override
    public SessionPreview preview(String sourceSessionId) throws IOException {
        Path file = file(sourceSessionId);
        Counter counter = new Counter();
        eachEvent(file, (node, message, role) -> {
            counter.events++;
            counter.attachments += attachmentCount(message.path("content"));
        });
        return new SessionPreview(sourceSessionId, counter.events, counter.attachments);
    }

    @Override
    public SessionPayload read(String sourceSessionId) throws IOException {
        Path file = file(sourceSessionId);
        Info info = info(file);
        if (info == null) {
            throw new IOException("Pi session metadata is unavailable");
        }
        List<SourceEvent> events = new ArrayList<>();
        long[] sequence = {0};
        eachEvent(file, (node, message, role) -> {
            String text = textOf(message.path("content"));
            if (text.isBlank()) {
                return;
            }
            events.add(new SourceEvent(
                    node.path("id").asText(""),
                    sequence[0]++,
                    role,
                    "message",
                    text,
                    message.path("role").asText("").equals("toolResult")
                            ? message.path("toolName").asText("") : null,
                    timestamp(node),
                    "",
                    attachments(message.path("content"))));
        });
        return new SessionPayload(
                new SessionDescriptor(
                        info.sessionId(),
                        info.title(),
                        "mtime:" + info.updatedAt(),
                        HarnessFileTree.metadataHash(root, List.of(file)),
                        info.startedAt(),
                        Instant.ofEpochMilli(info.updatedAt()),
                        info.cwd()),
                List.copyOf(events));
    }

    private Path file(String sourceSessionId) throws IOException {
        Path cached = filesBySession.get(sourceSessionId);
        if (cached != null) {
            return cached;
        }
        listSessions();
        Path found = filesBySession.get(sourceSessionId);
        if (found == null) {
            throw new IOException("Pi session was not found");
        }
        return found;
    }

    private List<Path> sessionFiles() throws IOException {
        Path sessions = root.resolve("sessions");
        if (!Files.isDirectory(sessions)) {
            return List.of();
        }
        List<Path> files = new ArrayList<>(HarnessFileTree.files(
                sessions,
                file -> file.getFileName().toString().endsWith(".jsonl"),
                maxFiles));
        files.sort(Comparator.comparing(Path::toString));
        return files;
    }

    private Info info(Path file) throws IOException {
        Info[] result = {null};
        HarnessJsonl.forEachLine(file, 256, line -> {
            JsonNode node = parse(line);
            if (node == null) {
                return;
            }
            if (result[0] == null
                    && "session".equals(node.path("type").asText())) {
                String sessionId = node.path("id").asText("");
                if (sessionId.isBlank()) {
                    sessionId = file.getFileName().toString()
                            .replaceFirst("\\.jsonl$", "")
                            .substring(file.getFileName().toString()
                                    .replaceFirst("\\.jsonl$", "").lastIndexOf('_') + 1);
                }
                result[0] = new Info(
                        sessionId,
                        "",
                        node.path("cwd").asText(""),
                        timestamp(node),
                        Files.getLastModifiedTime(file).toMillis(),
                        file);
            } else if (result[0] != null
                    && result[0].title().isBlank()
                    && "message".equals(node.path("type").asText())
                    && "user".equals(node.path("message").path("role").asText())) {
                String title = textOf(node.path("message").path("content"));
                if (!title.isBlank()) {
                    result[0] = new Info(
                            result[0].sessionId(),
                            title.replaceAll("\\s+", " ").substring(
                                    0, Math.min(80, title.replaceAll("\\s+", " ").length())),
                            result[0].cwd(),
                            result[0].startedAt(),
                            result[0].updatedAt(),
                            result[0].file());
                }
            }
        });
        return result[0];
    }

    private void eachEvent(Path file, EventConsumer consumer) throws IOException {
        HarnessJsonl.forEachLine(file, MAX_LINES_PER_FILE, line -> {
            JsonNode node = parse(line);
            if (node == null || !"message".equals(node.path("type").asText())) {
                return;
            }
            JsonNode message = node.path("message");
            String role = message.path("role").asText("");
            if ("system".equals(role)) {
                return;
            }
            if (!"user".equals(role) && !"assistant".equals(role)
                    && !"toolResult".equals(role)) {
                return;
            }
            consumer.accept(node, message, role);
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
        if (content.isTextual()) {
            return HarnessJsonl.text(content.asText(""), 2_000_000);
        }
        if (!content.isArray()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode block : content) {
            if ("text".equals(block.path("type").asText())) {
                if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(block.path("text").asText(""));
            }
        }
        return HarnessJsonl.text(text.toString(), 2_000_000);
    }

    private static List<SourceAttachment> attachments(JsonNode content) {
        if (!content.isArray()) {
            return List.of();
        }
        List<SourceAttachment> attachments = new ArrayList<>();
        for (JsonNode block : content) {
            String type = block.path("type").asText("");
            if (!"image".equals(type) && !"file".equals(type)) {
                continue;
            }
            attachments.add(new SourceAttachment(
                    "image".equals(type) ? AttachmentSourceKind.OTHER
                            : AttachmentSourceKind.FILE_PATH,
                    type + ":" + HarnessFileTree.sha256(block.toString()),
                    type,
                    block.path("mimeType").asText("application/octet-stream"),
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
            if ("image".equals(type) || "file".equals(type)) {
                count++;
            }
        }
        return count;
    }

    private static Instant timestamp(JsonNode node) {
        Instant parsed = HarnessJsonl.instant(node.path("timestamp").asText(""));
        if (parsed != null) {
            return parsed;
        }
        long millis = node.path("message").path("timestamp").asLong(0);
        return millis > 0 ? Instant.ofEpochMilli(millis) : null;
    }

    private static Path defaultRoot() {
        String configured = System.getenv("PI_AGENT_DIR");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("PI_CODING_AGENT_DIR");
        }
        return configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".pi", "agent")
                : Path.of(configured);
    }

    private record Info(
            String sessionId,
            String title,
            String cwd,
            Instant startedAt,
            long updatedAt,
            Path file) {
    }

    private static final class Counter {
        private int events;
        private int attachments;
    }

    @FunctionalInterface
    private interface EventConsumer {
        void accept(JsonNode root, JsonNode message, String role) throws IOException;
    }
}
