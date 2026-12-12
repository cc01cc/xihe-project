package com.cc01cc.p.xihe.cp.timeout;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ToolTimeoutPolicy {
    private static final Logger logger = LoggerFactory.getLogger(ToolTimeoutPolicy.class);
    public static final String SYSTEM_TOOL_DOMAIN = "agent-config";
    public static final String SYSTEM_TOOL_KEY = "systemToolTimeoutS";
    public static final String OUTPUT_LIMIT_KEY = "toolOutputLimitBytes";
    public static final long DEFAULT_BUDGET_SECONDS = 30L;
    public static final long CP_MARGIN_SECONDS = 2L;
    public static final long AGENT_MARGIN_SECONDS = 4L;
    public static final long MAX_BUDGET_SECONDS = 30L;
    private final Set<String> warnedConfigValues = ConcurrentHashMap.newKeySet();
    public record ToolWaits(long runtimeSeconds, long cpSeconds, long agentSeconds, String origin) {}
    public record PerCallMap(Map<String, Integer> values, String error) {
        public boolean valid() {
            return error == null;
        }
    }
    public PerCallMap validatePerCallMap(Object raw) {
        if (raw == null) {
            return new PerCallMap(Map.of(), null);
        }
        if (!(raw instanceof Map<?, ?> map)) {
            return new PerCallMap(Map.of(), "toolTimeouts must be an object mapping tool names to seconds");
        }
        Map<String, Integer> values = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String tool = entry.getKey() == null ? null : String.valueOf(entry.getKey()).trim();
            if (tool == null || tool.isEmpty()) {
                return new PerCallMap(Map.of(), "toolTimeouts contains a blank tool name");
            }
            Long seconds = parsePerCallValue(entry.getValue());
            if (seconds == null) {
                return new PerCallMap(Map.of(), "toolTimeouts." + tool
                        + " must be a positive integer <= " + MAX_BUDGET_SECONDS
                        + " (got " + entry.getValue() + ")");
            }
            values.put(tool, seconds.intValue());
        }
        return new PerCallMap(values, null);
    }
    private Long parsePerCallValue(Object value) {
        if (value instanceof Boolean) {
            return null;
        }
        if (value instanceof Number number) {
            double asDouble = number.doubleValue();
            if (asDouble != Math.rint(asDouble)) {
                return null;
            }
            return parsePerCall(String.valueOf(number.longValue()));
        }
        if (value instanceof String text) {
            return parsePerCall(text);
        }
        return null;
    }
    public Long parsePerCall(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        long value;
        try {
            value = Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
        if (value <= 0 || value > MAX_BUDGET_SECONDS) {
            return null;
        }
        return value;
    }
    public long budget(Integer perCallSeconds, Integer configSeconds) {
        if (perCallSeconds != null && perCallSeconds > 0) {
            return perCallSeconds;
        }
        if (configSeconds != null && configSeconds > 0) {
            return configSeconds;
        }
        return DEFAULT_BUDGET_SECONDS;
    }
    public String origin(Integer perCallSeconds) {
        return (perCallSeconds != null && perCallSeconds > 0) ? "per-call" : "config";
    }
    public ToolWaits waits(long budgetSeconds, String origin) {
        return new ToolWaits(
                budgetSeconds,
                budgetSeconds + CP_MARGIN_SECONDS,
                budgetSeconds + AGENT_MARGIN_SECONDS,
                origin);
    }
    public ToolWaits resolve(Integer perCallSeconds, Integer configSeconds) {
        long budget = budget(perCallSeconds, configSeconds);
        return waits(budget, origin(perCallSeconds));
    }
    public Integer parseConfigSeconds(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            if (value <= 0) {
                return null;
            }
            if (value > MAX_BUDGET_SECONDS) {
                if (warnedConfigValues.add(String.valueOf(value))) {
                    logger.warn(
                            "Tool timeout config value {} exceeds MAX_BUDGET_SECONDS={}; falling back to default {}",
                            value, MAX_BUDGET_SECONDS, DEFAULT_BUDGET_SECONDS);
                }
                return null;
            }
            return value;
        } catch (NumberFormatException e) {
            return null;
        }
    }
    public Long parsePositiveLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(raw.trim());
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
