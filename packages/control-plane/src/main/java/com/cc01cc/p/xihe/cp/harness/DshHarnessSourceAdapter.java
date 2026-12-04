package com.cc01cc.p.xihe.cp.harness;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read-only adapter for DeepSeek Harness session logs.
 *
 * <p>DSH appends multi-frame zstd JSONL. Only {@code source.kind=user}
 * messages are treated as human input; AGENTS.md, skill catalogs and runtime
 * context injections are excluded.</p>
 */
@Component
public class DshHarnessSourceAdapter implements HarnessSourceAdapter {

    static final int MAX_FILES = 2_000;
    static final int MAX_EVENTS = 20_000;
    static final long MAX_COMPRESSED_BYTES = 128L * 1024 * 1024;
    static final long MAX_OUTPUT_BYTES = 128L * 1024 * 1024;
    private static final Pattern VERSION =
            Pattern.compile("session\\.v(\\d+)\\.jsonl\\.zstd");

    private final Path root;
    private final Path sessionsRoot;
    private final Path projectionRoot;
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile Map<String, Path> filesBySession = Map.of();

    public DshHarnessSourceAdapter() {
        this(defaultRoot());
    }

    DshHarnessSourceAdapter(Path root) {
        this.root = root == null ? null : root.toAbsolutePath().normalize();
        this.sessionsRoot = this.root == null ? null : this.root.resolve("sessions");
        this.projectionRoot = this.root == null
                ? null : this.root.resolve("storages").resolve("session_projcache")
                        .resolve("sessions");
    }

    @Override
    public String sourceKind() {
        return "dsh";
    }

    @Override
    public String sourceId() {
        return "dsh:" + sha256(root == null ? "" : root.toString()).substring(0, 16);
    }

    @Override
    public String label() {
        return "DeepSeek Harness";
    }

    @Override
    public HarnessFormatRegistry.AdapterFormat format() {
        return new HarnessFormatRegistry.AdapterFormat(
                "dsh",
                "dsh.session",
                4,
                "dsh-adapter/2",
                "harness-dsh-v4/1",
                "harness_dsh_v4",
                Set.of(4),
                Set.of("sessions", "events", "edges", "tasks", "todos",
                        "subagents", "attachments", "raw_snapshot"));
    }

    @Override
    public HarnessFormatRegistry.Detection detectFormat(String sourceSessionId)
            throws IOException {
        Header header = header(file(sourceSessionId));
        if (header == null) {
            return HarnessFormatRegistry.Detection.unverified(
                    "dsh", "dsh.session", 0, "session header is unavailable");
        }
        if (header.formatVersion() <= 0) {
            return HarnessFormatRegistry.Detection.unverified(
                    "dsh", "dsh.session", 0, "session header has no version");
        }
        return new HarnessFormatRegistry.Detection(
                "dsh", "dsh.session", header.formatVersion(),
                HarnessFormatRegistry.Confidence.HIGH,
                "session.header.version=" + header.formatVersion());
    }

    @Override
    public java.util.Optional<HarnessDomainPayload> readDomain(String sourceSessionId)
            throws IOException {
        return java.util.Optional.of(new DshV4DomainReader()
                .read(file(sourceSessionId), sourceSessionId));
    }

    @Override
    public java.util.Optional<RawSnapshot> readRawSnapshot(String sourceSessionId)
            throws IOException {
        Path file = file(sourceSessionId);
        byte[] bytes = Files.readAllBytes(file);
        java.util.List<HarnessZstd.Frame> frames =
                HarnessZstd.frames(bytes, MAX_OUTPUT_BYTES);
        java.util.List<RawFrame> rawFrames = new ArrayList<>();
        String header = "";
        for (HarnessZstd.Frame frame : frames) {
            java.util.List<String> lines = java.util.Arrays.stream(
                            new String(frame.uncompressed(), StandardCharsets.UTF_8)
                                    .split("\n", -1))
                    .map(String::stripTrailing)
                    .filter(line -> !line.isBlank())
                    .toList();
            if (header.isBlank()) {
                header = lines.stream()
                        .filter(line -> line.contains("\"type\":\"session\""))
                        .findFirst().orElse("");
            }
            rawFrames.add(new RawFrame(
                    frame.frameNo(), frame.byteOffset(), frame.compressed().length,
                    sha256(frame.compressed()), frame.uncompressed().length,
                    lines.size()));
        }
        return java.util.Optional.of(new RawSnapshot(
                bytes, sha256(bytes), header, java.util.List.copyOf(rawFrames)));
    }

    @Override
    public boolean available() {
        return HarnessZstd.available()
                && sessionsRoot != null
                && Files.isDirectory(sessionsRoot, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(sessionsRoot);
    }

    @Override
    public String unavailableReason() {
        if (!HarnessZstd.available()) {
            return HarnessZstd.unavailableReason();
        }
        return "DSH_SESSIONS_NOT_FOUND";
    }

    @Override
    public List<SessionDescriptor> listSessions() throws IOException {
        Map<String, Path> selected = new LinkedHashMap<>();
        for (Path file : HarnessFileTree.files(
                sessionsRoot,
                candidate -> VERSION.matcher(candidate.getFileName().toString()).matches(),
                MAX_FILES)) {
            Path directory = file.getParent();
            String key = directory == null ? file.toString() : directory.toString();
            Path current = selected.get(key);
            if (current == null || version(file) > version(current)) {
                selected.put(key, file);
            }
        }
        Map<String, Path> snapshot = new LinkedHashMap<>();
        List<SessionDescriptor> sessions = new ArrayList<>();
        for (Path file : selected.values()) {
            Header header = header(file);
            if (header == null || header.sessionId().isBlank()) {
                continue;
            }
            snapshot.put(header.sessionId(), file);
            long updated = Files.getLastModifiedTime(file).toMillis();
            sessions.add(new SessionDescriptor(
                    header.sessionId(),
                    title(header.sessionId(), header.title()),
                    "mtime:" + updated,
                    HarnessFileTree.metadataHash(root, List.of(file)),
                    header.startedAt(),
                    Instant.ofEpochMilli(updated),
                    header.cwd()));
        }
        filesBySession = Map.copyOf(snapshot);
        sessions.sort(Comparator.comparing(
                SessionDescriptor::endedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return List.copyOf(sessions);
    }

    @Override
    public SessionPreview preview(String sourceSessionId) throws IOException {
        Counter counter = new Counter();
        readRecords(file(sourceSessionId), MAX_OUTPUT_BYTES, record -> {
            String type = record.path("type").asText("");
            if ("user/message".equals(type) && humanUser(record)) {
                counter.events++;
            } else if ("assistant/message".equals(type)) {
                counter.events++;
            } else if ("tool/call".equals(type) || "tool/result".equals(type)) {
                counter.events++;
            }
        });
        return new SessionPreview(sourceSessionId, counter.events, 0);
    }

    @Override
    public SessionPayload read(String sourceSessionId) throws IOException {
        Path file = file(sourceSessionId);
        Header header = header(file);
        if (header == null) {
            throw new IOException("DSH session header is unavailable");
        }
        List<SourceEvent> events = new ArrayList<>();
        long[] sequence = {0};
        String[] title = {header.title()};
        readRecords(file, MAX_OUTPUT_BYTES, record -> {
            if (events.size() >= MAX_EVENTS) {
                return;
            }
            String type = record.path("type").asText("");
            JsonNode data = record.path("data");
            Instant time = instant(record.path("time").asLong(0));
            if ("session/title".equals(type)) {
                title[0] = firstNonBlank(data.path("title").asText(""), title[0]);
            } else if ("user/message".equals(type) && humanUser(record)) {
                String content = text(data.path("content"));
                if (!content.isBlank()) {
                    events.add(event("user:" + sequence[0], sequence[0]++,
                            "user", "message", content, null, time, List.of()));
                }
            } else if ("assistant/message".equals(type)) {
                String content = text(data.path("message").path("content"));
                if (!content.isBlank()) {
                    events.add(event("assistant:" + sequence[0], sequence[0]++,
                            "assistant", "message", content, null, time, List.of()));
                }
            } else if ("tool/call".equals(type)) {
                String tool = firstNonBlank(data.path("name").asText(""), "tool");
                String callId = firstNonBlank(data.path("callId").asText(""),
                        "call:" + sequence[0]);
                events.add(event("tool-call:" + callId, sequence[0]++,
                        "tool", "tool_call", tool, tool, time, List.of()));
            } else if ("tool/result".equals(type)) {
                String content = text(data.path("message").path("content"));
                if (!content.isBlank()) {
                    events.add(event("tool-result:" + sequence[0], sequence[0]++,
                            "tool", "tool_result", content, null, time, List.of()));
                }
            }
        });
        long updated = Files.getLastModifiedTime(file).toMillis();
        return new SessionPayload(
                new SessionDescriptor(
                        sourceSessionId,
                        title(sourceSessionId, firstNonBlank(title[0], header.title())),
                        "mtime:" + updated,
                        HarnessFileTree.metadataHash(root, List.of(file)),
                        header.startedAt(),
                        Instant.ofEpochMilli(updated),
                        header.cwd()),
                List.copyOf(events));
    }

    private Header header(Path file) throws IOException {
        byte[] first = HarnessZstd.decompressFirstFrame(file, 4L * 1024 * 1024);
        try (BufferedReader reader = new BufferedReader(new StringReader(
                new String(first, StandardCharsets.UTF_8)))) {
            String line;
            while ((line = reader.readLine()) != null) {
                JsonNode node = parse(line);
                if (node != null && "session".equals(node.path("type").asText())) {
                    String id = node.path("id").asText("");
                    if (id.isBlank()) {
                        id = file.getParent().getFileName().toString()
                                .replaceFirst("^session-", "");
                    }
                    return new Header(
                            id,
                            node.path("cwd").asText(""),
                            "",
                            instant(node.path("createdAt").asLong(0)),
                            node.path("version").asInt(0),
                            node.path("parentSession").asText(""),
                            node.path("origin").asText(""),
                            node.path("delegationDepth").asInt(0));
                }
            }
        }
        return null;
    }

    private void readRecords(Path file, long maxOutput, RecordConsumer consumer)
            throws IOException {
        byte[] bytes = HarnessZstd.decompressAll(
                file, MAX_COMPRESSED_BYTES, maxOutput);
        try (BufferedReader reader = new BufferedReader(new StringReader(
                new String(bytes, StandardCharsets.UTF_8)))) {
            String line;
            while ((line = reader.readLine()) != null) {
                JsonNode node = parse(line);
                if (node != null) {
                    consumer.accept(node);
                }
            }
        }
    }

    private Path file(String sourceSessionId) throws IOException {
        Path cached = filesBySession.get(sourceSessionId);
        if (cached != null) {
            return cached;
        }
        listSessions();
        Path found = filesBySession.get(sourceSessionId);
        if (found == null) {
            throw new IOException("DSH session was not found");
        }
        return found;
    }

    private String title(String sessionId, String fallback) {
        Path projection = projectionRoot == null ? null : projectionRoot.resolve(sessionId + ".json");
        if (projection != null && Files.isRegularFile(projection, LinkOption.NOFOLLOW_LINKS)) {
            try {
                JsonNode rootNode = mapper.readTree(Files.readString(projection));
                JsonNode rows = rootNode.path("record").path("rows");
                String title = rows.path("title").path("val").asText("");
                if (title.isBlank()) {
                    title = rows.path("titleInput").path("val").path("first")
                            .path("text").asText("");
                }
                if (!title.isBlank()) {
                    return title;
                }
            } catch (IOException | RuntimeException ignored) {
                // Projection cache is advisory; the session header is authoritative.
            }
        }
        return firstNonBlank(fallback, "DSH session");
    }

    private static boolean humanUser(JsonNode record) {
        String kind = record.path("data").path("source").path("kind").asText("");
        return kind.isBlank() || "user".equals(kind);
    }

    private static String text(JsonNode content) {
        if (content.isTextual()) {
            return HarnessJsonl.text(content.asText(""), 2_000_000);
        }
        if (!content.isArray()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode block : content) {
            if (!"text".equals(block.path("type").asText())) {
                continue;
            }
            String value = block.path("text").asText("");
            if (!value.isBlank()) {
                if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(value);
            }
        }
        return HarnessJsonl.text(text.toString(), 2_000_000);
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

    private JsonNode parse(String line) {
        if (line == null || line.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(line);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static long version(Path file) {
        Matcher matcher = VERSION.matcher(file.getFileName().toString());
        return matcher.matches() ? Long.parseLong(matcher.group(1)) : 0;
    }

    private static Instant instant(long epochMillis) {
        return epochMillis <= 0 ? null : Instant.ofEpochMilli(epochMillis);
    }

    private static String firstNonBlank(String first, String second) {
        return first == null || first.isBlank() ? second : first;
    }

    private static Path defaultRoot() {
        String configured = System.getenv("DSH_HOME");
        return configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".dsh")
                : Path.of(configured);
    }

    private static String sha256(String value) {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private record Header(
            String sessionId,
            String cwd,
            String title,
            Instant startedAt,
            int formatVersion,
            String parentSessionId,
            String origin,
            int delegationDepth) {
    }

    private static final class Counter {
        private int events;
    }

    @FunctionalInterface
    private interface RecordConsumer {
        void accept(JsonNode record);
    }
}
