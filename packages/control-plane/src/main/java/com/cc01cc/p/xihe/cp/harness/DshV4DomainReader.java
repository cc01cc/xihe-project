package com.cc01cc.p.xihe.cp.harness;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads one DSH {@code session.v4} file into its versioned projection domain.
 *
 * <p>Header fields are authoritative for identity and tree shape. The
 * {@code subagent/catalog} stream is only a cross-check. Team tasks fold by
 * revision; team-task writes are full snapshots keyed by {@code seq}.</p>
 */
final class DshV4DomainReader {

    static final int MAX_DATA_JSON_CHARS = 32_000;
    static final int MAX_EVENTS = 20_000;

    private final ObjectMapper mapper = new ObjectMapper();

    DshV4Domain read(Path file, String sourceSessionId) throws IOException {
        return readFrames(HarnessZstd.decompressFrames(
                file, DshHarnessSourceAdapter.MAX_COMPRESSED_BYTES,
                DshHarnessSourceAdapter.MAX_OUTPUT_BYTES), sourceSessionId);
    }

    DshV4Domain readFrames(List<byte[]> frames, String sourceSessionId) throws IOException {
        Header header = null;
        String title = "";
        List<DshV4Domain.Event> events = new ArrayList<>();
        Map<String, TaskAccumulator> tasks = new LinkedHashMap<>();
        List<DshV4Domain.Todo> todos = new ArrayList<>();
        long todoSeq = -1;
        List<DshV4Domain.Subagent> subagents = new ArrayList<>();
        long fallbackSeq = 0;

        for (int frameNo = 0; frameNo < frames.size(); frameNo++) {
            String frame = new String(frames.get(frameNo), StandardCharsets.UTF_8);
            String[] lines = frame.split("\n", -1);
            for (int lineNo = 0; lineNo < lines.length; lineNo++) {
                String line = lines[lineNo].stripTrailing();
                if (line.isBlank()) {
                    continue;
                }
                JsonNode record = parse(line);
                if (record == null) {
                    continue;
                }
                String type = record.path("type").asText("");
                long seq = record.path("seq").asLong(fallbackSeq);
                fallbackSeq = Math.max(fallbackSeq, seq) + 1;
                if ("session".equals(type) && header == null) {
                    header = new Header(
                            record.path("id").asText(sourceSessionId),
                            record.path("parentSession").asText(""),
                            record.path("origin").asText(""),
                            record.path("delegationDepth").asInt(0),
                            record.path("version").asInt(0),
                            record.path("cwd").asText(""),
                            instant(record.path("createdAt").asLong(0)),
                            record.path("agentPreset").asText(""));
                    if (header.sessionId().isBlank()) {
                        header = new Header(sourceSessionId, header.parentSessionId(),
                                header.origin(), header.delegationDepth(),
                                header.formatVersion(), header.cwd(),
                                header.startedAt(), header.agentPreset());
                    }
                }
                JsonNode data = record.path("data");
                if ("session/title".equals(type)) {
                    title = firstNonBlank(data.path("title").asText(""), title);
                }
                if ("team/task".equals(type)) {
                    foldTask(tasks, data, seq);
                } else if ("todo/write".equals(type)) {
                    if (seq >= todoSeq) {
                        todoSeq = seq;
                        todos = todos(data.path("todos"), todoSeq);
                    }
                } else if ("subagent/catalog".equals(type)
                        || "subagent/descriptor".equals(type)) {
                    subagents.add(subagent(type, data, seq, line));
                }
                if (events.size() < MAX_EVENTS) {
                    events.add(event(record, type, seq, frameNo + 1, lineNo + 1, data));
                }
            }
        }
        if (header == null) {
            throw new IOException("DSH session header is unavailable");
        }
        List<DshV4Domain.Edge> edges = header.parentSessionId().isBlank()
                ? List.of()
                : List.of(new DshV4Domain.Edge(
                        header.parentSessionId(), header.sessionId(),
                        header.origin().isBlank() ? "child" : header.origin(),
                        header.delegationDepth(), 0));
        Instant endedAt = events.stream()
                .map(DshV4Domain.Event::occurredAt)
                .filter(java.util.Objects::nonNull)
                .max(Instant::compareTo)
                .orElse(header.startedAt());
        DshV4Domain.Session session = new DshV4Domain.Session(
                header.parentSessionId(), header.origin(), header.delegationDepth(),
                header.formatVersion(), "dsh-adapter/2", "harness-dsh-v4/1",
                firstNonBlank(title, "DSH session"), header.cwd(), header.startedAt(),
                endedAt, header.agentPreset(), "full", "");
        return new DshV4Domain(
                header.sessionId(), session, edges, List.copyOf(events),
                tasks.values().stream().map(TaskAccumulator::toTask).toList(),
                List.copyOf(todos), List.copyOf(subagents), List.of());
    }

    static String eventContent(JsonNode data) {
        JsonNode content = data.has("message")
                ? data.path("message").path("content") : data.path("content");
        String text = text(content);
        if (!text.isBlank()) {
            return text;
        }
        if (data.has("todos")) {
            return data.path("todos").toString();
        }
        return data.isMissingNode() ? "" : data.toString();
    }

    private DshV4Domain.Event event(
            JsonNode record, String type, long seq, int frameNo, int lineNo, JsonNode data) {
        String raw = record.toString();
        String dataJson = bounded(raw);
        String fullContent = eventContent(data);
        String content = bounded(fullContent);
        return new DshV4Domain.Event(
                seq, frameNo, lineNo, type, role(type), toolName(type, data),
                instant(record.path("time").asLong(0)), content,
                dataJson, sha256(dataJson),
                dataJson.length() < raw.length() || content.length() < fullContent.length());
    }

    private void foldTask(
            Map<String, TaskAccumulator> tasks, JsonNode data, long seq) {
        JsonNode task = data.path("task");
        String teamId = data.path("teamId").asText("");
        String taskId = task.path("id").asText("");
        if (teamId.isBlank() || taskId.isBlank()) {
            return;
        }
        long revision = task.path("revision").asLong(0);
        String key = teamId + "\0" + taskId;
        TaskAccumulator current = tasks.get(key);
        if (current != null && revision <= current.revision) {
            current.sourceSeqLast = Math.max(current.sourceSeqLast, seq);
            return;
        }
        tasks.put(key, new TaskAccumulator(
                teamId, taskId, revision,
                task.path("subject").asText(""),
                task.path("description").asText(""),
                task.path("status").asText(""),
                task.path("ownerId").asText(""),
                task.path("ownerName").asText(""),
                task.path("blockedBy").toString(),
                task.path("writeScopes").toString(),
                current == null ? seq : current.sourceSeqFirst,
                seq,
                "deleted".equals(task.path("status").asText(""))));
    }

    private List<DshV4Domain.Todo> todos(JsonNode rows, long snapshotSeq) {
        List<DshV4Domain.Todo> todos = new ArrayList<>();
        if (!rows.isArray()) {
            return todos;
        }
        int position = 0;
        for (JsonNode row : rows) {
            todos.add(new DshV4Domain.Todo(
                    snapshotSeq, position++, row.path("content").asText(""),
                    row.path("status").asText("")));
        }
        return todos;
    }

    private DshV4Domain.Subagent subagent(
            String type, JsonNode data, long seq, String line) {
        String childId = firstNonBlank(data.path("childId").asText(""),
                firstNonBlank(data.path("childSessionId").asText(""),
                        data.path("id").asText("")));
        return new DshV4Domain.Subagent(
                childId,
                "subagent/catalog".equals(type) ? "catalog" : "descriptor",
                data.path("label").asText(""),
                data.path("mode").asText(""),
                seq, bounded(line));
    }

    private static String role(String type) {
        if (type.startsWith("user/")) {
            return "user";
        }
        if (type.startsWith("assistant/")) {
            return "assistant";
        }
        if (type.startsWith("tool/") || "job/registered".equals(type)
                || "job/settled".equals(type)) {
            return "tool";
        }
        return "system";
    }

    private static String toolName(String type, JsonNode data) {
        if (!type.startsWith("tool/")) {
            return "";
        }
        return firstNonBlank(data.path("name").asText(""),
                firstNonBlank(data.path("tool").asText(""),
                        data.path("toolName").asText("")));
    }

    private static String text(JsonNode content) {
        if (content.isTextual()) {
            return content.asText("");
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
        return text.toString();
    }

    private static String bounded(String value) {
        if (value.length() <= MAX_DATA_JSON_CHARS) {
            return value;
        }
        int end = MAX_DATA_JSON_CHARS;
        if (Character.isHighSurrogate(value.charAt(end - 1))
                && Character.isLowSurrogate(value.charAt(end))) {
            end--;
        }
        return value.substring(0, end);
    }

    private JsonNode parse(String line) {
        try {
            return mapper.readTree(line);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static Instant instant(long epochMillis) {
        return epochMillis <= 0 ? null : Instant.ofEpochMilli(epochMillis);
    }

    private static String firstNonBlank(String first, String second) {
        return first == null || first.isBlank() ? second : first;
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

    private record Header(
            String sessionId,
            String parentSessionId,
            String origin,
            int delegationDepth,
            int formatVersion,
            String cwd,
            Instant startedAt,
            String agentPreset) {
    }

    private static final class TaskAccumulator {
        private final String teamId;
        private final String taskId;
        private final long revision;
        private final String subject;
        private final String description;
        private final String status;
        private final String ownerId;
        private final String ownerName;
        private final String blockedByJson;
        private final String writeScopesJson;
        private final long sourceSeqFirst;
        private long sourceSeqLast;
        private final boolean deleted;

        private TaskAccumulator(
                String teamId, String taskId, long revision, String subject,
                String description, String status, String ownerId, String ownerName,
                String blockedByJson, String writeScopesJson,
                long sourceSeqFirst, long sourceSeqLast, boolean deleted) {
            this.teamId = teamId;
            this.taskId = taskId;
            this.revision = revision;
            this.subject = subject;
            this.description = description;
            this.status = status;
            this.ownerId = ownerId;
            this.ownerName = ownerName;
            this.blockedByJson = blockedByJson;
            this.writeScopesJson = writeScopesJson;
            this.sourceSeqFirst = sourceSeqFirst;
            this.sourceSeqLast = sourceSeqLast;
            this.deleted = deleted;
        }

        private DshV4Domain.Task toTask() {
            return new DshV4Domain.Task(
                    teamId, taskId, revision, subject, description, status,
                    ownerId, ownerName, blockedByJson, writeScopesJson,
                    sourceSeqFirst, sourceSeqLast, deleted);
        }
    }
}
