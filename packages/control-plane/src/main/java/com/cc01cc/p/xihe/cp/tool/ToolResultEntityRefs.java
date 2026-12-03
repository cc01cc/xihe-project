package com.cc01cc.p.xihe.cp.tool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Canonical CP-side projection for tool-result {@code entityRefs}.
 *
 * <p>This is a read-only normalization helper. It understands the current
 * CP-owned wire shapes (team task, spawn/session, decision, calendar) and an
 * explicit {@code entityRefs} array. It never mutates the source map and never
 * rewrites the pre-existing {@code refs} field, which remains owned by each
 * tool's own result schema.</p>
 */
public final class ToolResultEntityRefs {

    public static final String KEY = "entityRefs";
    public static final int MAX_REFS = 20;
    private static final int MAX_DEPTH = 5;

    private ToolResultEntityRefs() {
    }

    /**
     * Return normalized, de-duplicated refs from one CP-owned tool output.
     *
     * @param toolName          CP tool name, used only to disambiguate a generic {@code id}
     * @param output            structured tool result (map or list)
     * @param workspaceContext  ambient workspace fallback, may be {@code null}
     */
    public static List<ToolEntityRef> extract(
            String toolName, Object output, String workspaceContext) {
        if (output == null) {
            return List.of();
        }
        List<ToolEntityRef> refs = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        collect(output, null, toolKind(toolName), safeContext(workspaceContext),
                refs, seen, 0);
        return List.copyOf(refs);
    }

    /**
     * Normalize an already-shaped {@code entityRefs} array only.
     *
     * <p>This is the persistence/read-side variant: it deliberately does not infer
     * refs from unrelated fields in the surrounding tool result.</p>
     */
    public static List<ToolEntityRef> normalizeExplicit(Object value, String workspaceContext) {
        if (!(value instanceof List<?>)) {
            return List.of();
        }
        List<ToolEntityRef> refs = new ArrayList<>();
        collectExplicit(value, safeContext(workspaceContext), refs);
        return List.copyOf(refs);
    }

    /** Serialize normalized refs for a JSON response or durable payload. */
    public static List<Map<String, Object>> toWire(List<ToolEntityRef> refs) {
        return refs.stream().map(ToolEntityRef::toWire).toList();
    }

    /**
     * Copy a CP-owned structured output and append {@code entityRefs} when at
     * least one safe, known entity was found. No refs means the original map is
     * returned unchanged.
     */
    public static Map<String, Object> enrich(
            String toolName, Map<String, Object> output, String workspaceContext) {
        if (output == null || output.isEmpty()) {
            Map<String, Object> copy = new LinkedHashMap<>();
            if (output != null) {
                copy.putAll(output);
            }
            return copy;
        }
        List<ToolEntityRef> refs = extract(toolName, output, workspaceContext);
        if (refs.isEmpty()) {
            return output;
        }
        Map<String, Object> enriched = new LinkedHashMap<>(output);
        enriched.put(KEY, refs.stream().map(ToolEntityRef::toWire).toList());
        return enriched;
    }

    private static void collect(
            Object value,
            String contextKind,
            String toolKind,
            String workspaceContext,
            List<ToolEntityRef> refs,
            Set<Object> seen,
            int depth) {
        if (value == null || depth > MAX_DEPTH || refs.size() >= MAX_REFS) {
            return;
        }
        if (value instanceof List<?> list) {
            for (Object item : list) {
                collect(item, contextKind, toolKind, workspaceContext, refs, seen, depth + 1);
            }
            return;
        }
        if (!(value instanceof Map<?, ?> rawMap) || !seen.add(value)) {
            return;
        }
        Map<?, ?> map = rawMap;
        String workspaceId = firstSafeId(map, workspaceContext, "workspaceId", "workspace_id");
        collectExplicit(map.get(KEY), workspaceId, refs);

        if (contextKind != null) {
            addContextRef(contextKind, map, workspaceId, refs);
        } else {
            addDirectRefs(map, workspaceId, refs);
            if (toolKind != null) {
                ToolEntityRef.of(toolKind, map.get("id"), workspaceId,
                                first(map, "label", "title", "subject", "name"))
                        .ifPresent(ref -> add(ref, refs));
            }
            collectNested(map, "task", ToolEntityRef.TASK, workspaceId, toolKind, refs, seen, depth);
            collectNested(map, "tasks", ToolEntityRef.TASK, workspaceId, toolKind, refs, seen, depth);
            collectNested(map, "decision", ToolEntityRef.DECISION, workspaceId, toolKind, refs, seen, depth);
            collectNested(map, "decisions", ToolEntityRef.DECISION, workspaceId, toolKind, refs, seen, depth);
            collectNested(map, "calendarEvent", ToolEntityRef.CALENDAR, workspaceId, toolKind, refs, seen, depth);
            collectNested(map, "event", ToolEntityRef.CALENDAR, workspaceId, toolKind, refs, seen, depth);
            collectNested(map, "events", ToolEntityRef.CALENDAR, workspaceId, toolKind, refs, seen, depth);
            collectNested(map, "session", ToolEntityRef.SESSION, workspaceId, toolKind, refs, seen, depth);
            collectNested(map, "sessions", ToolEntityRef.SESSION, workspaceId, toolKind, refs, seen, depth);
            collectNested(map, "run", ToolEntityRef.RUN, workspaceId, toolKind, refs, seen, depth);
            collectNested(map, "runs", ToolEntityRef.RUN, workspaceId, toolKind, refs, seen, depth);
            for (String wrapper : List.of("result", "structuredContent", "data")) {
                collect(map.get(wrapper), null, toolKind, workspaceId, refs, seen, depth + 1);
            }
        }
    }

    private static void collectNested(
            Map<?, ?> map,
            String key,
            String kind,
            String workspaceContext,
            String toolKind,
            List<ToolEntityRef> refs,
            Set<Object> seen,
            int depth) {
        Object nested = map.get(key);
        if (nested != null) {
            collect(nested, kind, toolKind, workspaceContext, refs, seen, depth + 1);
        }
    }

    private static void addContextRef(
            String kind, Map<?, ?> map, String workspaceId, List<ToolEntityRef> refs) {
        Object id = ToolEntityRef.CALENDAR.equals(kind)
                ? first(map, "calendarEventId", "eventId", "id")
                : first(map, kind + "Id", "id");
        Object label = first(map, "label", "title", "subject", "name");
        ToolEntityRef.of(kind, id, workspaceId, label).ifPresent(ref -> add(ref, refs));
    }

    private static void addDirectRefs(
            Map<?, ?> map, String workspaceId, List<ToolEntityRef> refs) {
        addAlias(map, "taskId", ToolEntityRef.TASK, workspaceId, "subject", refs);
        addAlias(map, "decisionId", ToolEntityRef.DECISION, workspaceId, "title", refs);
        addAlias(map, "calendarEventId", ToolEntityRef.CALENDAR, workspaceId, "title", refs);
        addAlias(map, "eventId", ToolEntityRef.CALENDAR, workspaceId, "title", refs);
        addAlias(map, "sessionId", ToolEntityRef.SESSION, workspaceId, "title", refs);
        addAlias(map, "teamRootSessionId", ToolEntityRef.SESSION, workspaceId, "title", refs);
        addAlias(map, "runId", ToolEntityRef.RUN, workspaceId, "title", refs);
    }

    private static void addAlias(
            Map<?, ?> map,
            String idKey,
            String kind,
            String workspaceId,
            String labelKey,
            List<ToolEntityRef> refs) {
        ToolEntityRef.of(kind, map.get(idKey), workspaceId, map.get(labelKey))
                .ifPresent(ref -> add(ref, refs));
    }

    private static void collectExplicit(
            Object value, String workspaceContext, List<ToolEntityRef> refs) {
        if (!(value instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            ToolEntityRef.of(
                    text(first(map, "kind", "type")),
                    map.get("id"),
                    firstSafeId(map, workspaceContext, "workspaceId", "workspace_id"),
                    map.get("label"))
                    .ifPresent(ref -> add(ref, refs));
        }
    }

    private static void add(ToolEntityRef ref, List<ToolEntityRef> refs) {
        if (refs.size() >= MAX_REFS) {
            return;
        }
        for (ToolEntityRef existing : refs) {
            if (existing.kind().equals(ref.kind())
                    && existing.id().equals(ref.id())
                    && java.util.Objects.equals(existing.workspaceId(), ref.workspaceId())) {
                return;
            }
        }
        refs.add(ref);
    }

    private static String firstSafeId(
            Map<?, ?> map, String fallback, String... keys) {
        for (String key : keys) {
            String value = ToolEntityRef.safeId(map.get(key));
            if (value != null) {
                return value;
            }
        }
        return safeContext(fallback);
    }

    private static String safeContext(String value) {
        return ToolEntityRef.safeId(value);
    }

    private static Object first(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    private static String toolKind(String toolName) {
        String name = toolName == null ? "" : toolName.toLowerCase(java.util.Locale.ROOT);
        if (name.contains("team_task") || name.startsWith("task_")) {
            return ToolEntityRef.TASK;
        }
        if (name.contains("decision")) {
            return ToolEntityRef.DECISION;
        }
        if (name.contains("calendar") || name.contains("event")) {
            return ToolEntityRef.CALENDAR;
        }
        if (name.contains("session")) {
            return ToolEntityRef.SESSION;
        }
        if (name.contains("run")) {
            return ToolEntityRef.RUN;
        }
        return null;
    }
}
