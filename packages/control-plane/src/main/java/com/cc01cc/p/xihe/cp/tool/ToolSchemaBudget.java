package com.cc01cc.p.xihe.cp.tool;

import tools.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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
