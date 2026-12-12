package com.cc01cc.p.xihe.cp.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;

/** Extracted helpers. */
final class RuntimeCheckpointClientSupport {
    private static final Logger logger = LoggerFactory.getLogger(RuntimeCheckpointClient.class);
    private final RuntimeCheckpointClient owner;

    RuntimeCheckpointClientSupport(RuntimeCheckpointClient owner) {
        this.owner = owner;
    }
    RuntimeCheckpointClient.RevertResult transportRevert(String reason) {
        return new RuntimeCheckpointClient.RevertResult(RuntimeCheckpointClient.Outcome.TRANSPORT, null, null, List.of(), 0L, List.of(), List.of(),
                Map.of(), reason);
    }
    List<RuntimeCheckpointClient.NestedRepoAffected> parseNestedRepoAffected(Object raw) {
        if (!(raw instanceof List<?> items)) {
            return List.of();
        }
        List<RuntimeCheckpointClient.NestedRepoAffected> parsed = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            parsed.add(new RuntimeCheckpointClient.NestedRepoAffected(
                    map.get("repoPath") == null ? "" : String.valueOf(map.get("repoPath")),
                    map.get("kind") == null ? "" : String.valueOf(map.get("kind")),
                    Boolean.TRUE.equals(map.get("dirty")),
                    Boolean.TRUE.equals(map.get("headMoved"))));
        }
        return parsed;
    }
    static RuntimeCheckpointClient.Outcome failureOutcome(int status, Map<String, Object> problem) {
        if (status == 404) {
            return RuntimeCheckpointClient.Outcome.NOT_FOUND;
        }
        if (status == 400) {
            return RuntimeCheckpointClient.Outcome.INVALID_REQUEST;
        }
        if (status == 409) {
            String code = stringValue(problem, "code");
            if (code == null) {
                return RuntimeCheckpointClient.Outcome.TRANSPORT;
            }
            return switch (code) {
                case "CHECKPOINT_NOT_SEALED" -> RuntimeCheckpointClient.Outcome.NOT_SEALED;
                case "CHECKPOINT_TYPE_CHANGES_UNACKNOWLEDGED" -> RuntimeCheckpointClient.Outcome.TYPE_CHANGES_UNACKNOWLEDGED;
                case "CHECKPOINT_RESTORE_LOCKED" -> RuntimeCheckpointClient.Outcome.RESTORE_LOCKED;
                case "NESTED_REPO_DIRTY" -> RuntimeCheckpointClient.Outcome.NESTED_REPO_DIRTY;
                case "NESTED_REPO_UNCONFIRMED" -> RuntimeCheckpointClient.Outcome.NESTED_REPO_UNCONFIRMED;
                default -> RuntimeCheckpointClient.Outcome.TRANSPORT;
            };
        }
        if (status == 413) {
            return RuntimeCheckpointClient.Outcome.TOO_LARGE;
        }
        if (status == 503) {
            return RuntimeCheckpointClient.Outcome.UNAVAILABLE;
        }
        return RuntimeCheckpointClient.Outcome.TRANSPORT;
    }
    static RuntimeCheckpointClient.PreviewCounts parsePreviewCounts(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return new RuntimeCheckpointClient.PreviewCounts(0, 0, 0);
        }
        return new RuntimeCheckpointClient.PreviewCounts(intValue(map.get("restore")), intValue(map.get("delete")),
                intValue(map.get("typeConflict")));
    }
    static RuntimeCheckpointClient.ExecuteCounts parseExecuteCounts(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return new RuntimeCheckpointClient.ExecuteCounts(0, 0, 0);
        }
        return new RuntimeCheckpointClient.ExecuteCounts(intValue(map.get("restored")), intValue(map.get("deleted")),
                intValue(map.get("failed")));
    }
    static List<RuntimeCheckpointClient.PreviewEntry> parsePreviewEntries(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<RuntimeCheckpointClient.PreviewEntry> entries = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                entries.add(new RuntimeCheckpointClient.PreviewEntry(asString(map.get("path")), asString(map.get("action")),
                        asString(map.get("state")), asString(map.get("reason"))));
            }
        }
        return List.copyOf(entries);
    }
    static List<RuntimeCheckpointClient.ExecuteEntry> parseExecuteEntries(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<RuntimeCheckpointClient.ExecuteEntry> entries = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                entries.add(new RuntimeCheckpointClient.ExecuteEntry(asString(map.get("path")), asString(map.get("outcome")),
                        asString(map.get("reason"))));
            }
        }
        return List.copyOf(entries);
    }
    static List<RuntimeCheckpointClient.GitStatusEntry> parseGitStatusEntries(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<RuntimeCheckpointClient.GitStatusEntry> entries = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                String status = asString(map.get("status"));
                String path = asString(map.get("path"));
                if (status != null || path != null) {
                    entries.add(new RuntimeCheckpointClient.GitStatusEntry(status, path));
                }
            }
        }
        return List.copyOf(entries);
    }
    static List<RuntimeCheckpointClient.GitLogEntry> parseGitLogEntries(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<RuntimeCheckpointClient.GitLogEntry> entries = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> entry = toObjectMap(map);
                Object subject = entry.get("subject");
                entries.add(new RuntimeCheckpointClient.GitLogEntry(
                        asString(entry.get("hash")), asString(entry.get("shortHash")),
                        asString(entry.get("author")), asString(entry.get("committedAt")),
                        subject instanceof String text ? text : null));
            }
        }
        return List.copyOf(entries);
    }
    static List<String> parseStringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (Object item : list) {
            String value = asString(item);
            if (value != null) {
                values.add(value);
            }
        }
        return List.copyOf(values);
    }
    static int intValue(Object raw) {
        return raw instanceof Number number ? number.intValue() : 0;
    }
    static long longValue(Object raw) {
        return raw instanceof Number number ? number.longValue() : 0L;
    }
    static String encodeQuery(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }
    static String errorReason(int status, String body) {
        try {
            Map<String, Object> parsed = RuntimeCheckpointClient.OBJECT_MAPPER.readValue(
                    body == null || body.isBlank() ? "{}" : body,
                    new TypeReference<Map<String, Object>>() {});
            Object reason = parsed.get("reason");
            if (reason instanceof String value && !value.isBlank()) {
                return value;
            }
            Object code = parsed.get("code");
            if (code instanceof String value && !value.isBlank()) {
                return value;
            }
        } catch (Exception e) {
            RuntimeCheckpointClient.logger.debug("[LIFECYCLE] service=cp event=runtime_checkpoint_error_reason_unparsable "
                    + "status={} failureType={}", status, e.getClass().getName());
        }
        return "http_" + status;
    }
    Map<String, Object> parseBody(String body) {
        try {
            if (body == null || body.isBlank()) {
                return Map.of();
            }
            return RuntimeCheckpointClient.OBJECT_MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            RuntimeCheckpointClient.logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_body_unparsable error={}", e.getMessage());
            return Map.of();
        }
    }
    static List<RuntimeCheckpointClient.ChangedFile> parseChangedFiles(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<RuntimeCheckpointClient.ChangedFile> files = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                String status = asString(map.get("status"));
                String path = asString(map.get("path"));
                if (status != null || path != null) {
                    files.add(new RuntimeCheckpointClient.ChangedFile(status, path));
                }
            }
        }
        return List.copyOf(files);
    }
    static Map<String, Object> toObjectMap(Map<?, ?> raw) {
        Map<String, Object> mapped = new LinkedHashMap<>();
        raw.forEach((key, value) -> mapped.put(String.valueOf(key), value));
        return mapped;
    }
    static String stringValue(Map<String, Object> body, String key) {
        return asString(body.get(key));
    }
    static String asString(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }
    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
