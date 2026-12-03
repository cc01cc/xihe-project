package com.cc01cc.p.xihe.cp.tool;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One navigable entity reference carried beside a tool result.
 *
 * <p>The wire contract is deliberately small: {@code kind}, {@code id}, and the
 * optional {@code workspaceId}/{@code label}. URLs, paths, credentials and
 * arbitrary tool payloads are never copied into this shape. Unknown kinds are
 * omitted by {@link ToolResultEntityRefs}, so the original tool text remains the
 * fallback rendering.</p>
 */
public record ToolEntityRef(String kind, String id, String workspaceId, String label) {

    public static final String TASK = "task";
    public static final String DECISION = "decision";
    public static final String CALENDAR = "calendar";
    public static final String SESSION = "session";
    public static final String RUN = "run";

    private static final Set<String> KINDS = Set.of(TASK, DECISION, CALENDAR, SESSION, RUN);
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern URI_LABEL = Pattern.compile(
            "(?i)(?:https?|file|javascript|data|mailto):");
    private static final Pattern SECRET_LABEL = Pattern.compile(
            "(?i)(?:sk-[A-Za-z0-9_-]{12,}|Bearer\\s+\\S{8,}|AKIA[0-9A-Z]{16}|"
                    + "(?:api[_-]?key|access[_-]?token|secret[_-]?key|client[_-]?secret|"
                    + "password)\\s*[=:]\\s*\\S+)");
    private static final int MAX_LABEL_CHARS = 200;

    public ToolEntityRef {
        if (!KINDS.contains(kind)) {
            throw new IllegalArgumentException("unsupported entity kind");
        }
        if (id == null || !SAFE_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("entity id is not a safe identifier");
        }
        if (workspaceId != null && !SAFE_ID.matcher(workspaceId).matches()) {
            throw new IllegalArgumentException("workspace id is not a safe identifier");
        }
        if (label != null && !isSafeLabel(label)) {
            throw new IllegalArgumentException("entity label is not safe for navigation");
        }
    }

    public static Optional<ToolEntityRef> of(
            String rawKind, Object rawId, Object rawWorkspaceId, Object rawLabel) {
        String kind = lower(rawKind);
        if (!KINDS.contains(kind)) {
            return Optional.empty();
        }
        String id = safeId(rawId);
        if (id == null) {
            return Optional.empty();
        }
        String workspaceId = safeId(rawWorkspaceId);
        String label = safeLabel(rawLabel);
        return Optional.of(new ToolEntityRef(kind, id, workspaceId, label));
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("kind", kind);
        wire.put("id", id);
        if (workspaceId != null) {
            wire.put("workspaceId", workspaceId);
        }
        if (label != null) {
            wire.put("label", label);
        }
        return wire;
    }

    static String safeId(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return SAFE_ID.matcher(text).matches() ? text : null;
    }

    static String safeLabel(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().strip();
        if (text.length() > MAX_LABEL_CHARS) {
            text = text.substring(0, MAX_LABEL_CHARS);
        }
        return isSafeLabel(text) ? text : null;
    }

    private static boolean isSafeLabel(String text) {
        if (text == null || text.isBlank() || text.length() > MAX_LABEL_CHARS) {
            return false;
        }
        for (int index = 0; index < text.length(); index++) {
            char current = text.charAt(index);
            if (Character.isISOControl(current) || current == '/' || current == '\\') {
                return false;
            }
        }
        return !URI_LABEL.matcher(text).find() && !SECRET_LABEL.matcher(text).find();
    }

    private static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
    }
}
