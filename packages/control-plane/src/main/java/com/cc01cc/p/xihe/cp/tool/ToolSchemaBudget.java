package com.cc01cc.p.xihe.cp.tool;

import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * task-2207: the tool-schema count/token reading and its hard cap.
 *
 * <p>The model pays for every schema it can see, not only for the tools it calls. Before this
 * class the tool face had no observable size: a run could be handed an unbounded list and only
 * discover the cost when the provider rejected the request. The reading is deliberately the same
 * {@code chars / 4} estimate the context guard uses, so the two numbers are comparable.</p>
 *
 * <p>Caps are a product judgement, not a measurement: 64 tools keeps a realistic workspace
 * (measured run face: 42 faces / 36 provider tools) comfortably inside the list, and 24k estimated
 * tokens is 19% of a 128k window — above that the tool face alone would crowd out the task. The
 * list is trimmed from the tail (built-ins first, then servers in catalog order) and every cut is
 * reported as a diagnostic instead of silently shrinking the face.</p>
 */
public final class ToolSchemaBudget {

    public static final int MAX_TOOLS = 64;
    public static final int MAX_TOKENS = 24_000;

    private ToolSchemaBudget() {
    }

    public record Reading(int count, long tokens, int dropped, boolean truncated) {
        public Map<String, Object> diagnostic() {
            return Map.of(
                    "kind", "tool_budget",
                    "count", count,
                    "tokens", tokens,
                    "dropped", dropped,
                    "truncated", truncated,
                    "maxTools", MAX_TOOLS,
                    "maxTokens", MAX_TOKENS);
        }
    }

    public static Reading measure(List<Map<String, Object>> tools, ObjectMapper json) {
        long tokens = 0L;
        for (Map<String, Object> tool : tools) {
            tokens += tokenEstimate(tool, json);
        }
        return new Reading(tools.size(), tokens, 0, false);
    }

    /** Trims the tail until both caps hold. The returned list is a new, ordered copy. */
    public static Trimmed trim(List<Map<String, Object>> tools, ObjectMapper json) {
        List<Map<String, Object>> kept = new ArrayList<>(tools);
        long tokens = 0L;
        for (Map<String, Object> tool : kept) {
            tokens += tokenEstimate(tool, json);
        }
        int dropped = 0;
        while (!kept.isEmpty() && (kept.size() > MAX_TOOLS || tokens > MAX_TOKENS)) {
            Map<String, Object> removed = kept.remove(kept.size() - 1);
            tokens -= tokenEstimate(removed, json);
            dropped++;
        }
        long finalTokens = Math.max(0L, tokens);
        return new Trimmed(List.copyOf(kept), new Reading(kept.size(), finalTokens, dropped,
                dropped > 0));
    }

    public record Trimmed(List<Map<String, Object>> tools, Reading reading) {
    }

    private static long tokenEstimate(Map<String, Object> tool, ObjectMapper json) {
        try {
            return Math.max(1L, json.writeValueAsString(tool).length() / 4L);
        } catch (RuntimeException unreadable) {
            return 1L;
        }
    }
}
