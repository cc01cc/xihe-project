package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.logging.LogRedactor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * task-2279: the CP side of the Agent `childResults` contract.
 *
 * <p>The JSON fixture is owned by task-2274
 * ({@code packages/agent/tests/fixtures/wave3-spawn-join-contract.json}); this record is the
 * producer and validator for the same shape. The Agent rejects unknown/missing fields,
 * duplicate toolCallId/childRunId, non-canonical UUIDs and non-terminal states, so CP must
 * fail closed before a parent is woken: a malformed join payload is never repaired in flight.</p>
 */
public record SpawnJoinChildResult(
        String toolCallId,
        String childSessionId,
        String childRunId,
        String state,
        String summary,
        String errorCode,
        boolean truncated) {

    /** Agent-side contract: at most 32 child results in one continuation. */
    public static final int MAX_RESULTS = 32;

    /** Agent-side contract: summary is limited to 4000 Unicode code points. */
    public static final int MAX_SUMMARY_CODE_POINTS = 4000;

    /** Agent-side contract: the only terminal states accepted in childResults. */
    public static final Set<String> TERMINAL_STATES =
            Set.of("succeeded", "failed", "partial", "ambiguous", "cancelled");

    private static final Pattern ERROR_CODE = Pattern.compile("[A-Z0-9_]{1,64}");

    public SpawnJoinChildResult {
        toolCallId = canonicalUuid(toolCallId, "toolCallId");
        childSessionId = canonicalUuid(childSessionId, "childSessionId");
        childRunId = canonicalUuid(childRunId, "childRunId");
        if (!TERMINAL_STATES.contains(state)) {
            throw new SpawnJoinValidationException("child result state is invalid");
        }
        summary = summary == null ? "" : summary;
        if (summary.codePointCount(0, summary.length()) > MAX_SUMMARY_CODE_POINTS) {
            throw new SpawnJoinValidationException("child result summary exceeds the contract limit");
        }
        if (errorCode != null && !ERROR_CODE.matcher(errorCode).matches()) {
            throw new SpawnJoinValidationException("child result errorCode is invalid");
        }
    }

    /** Wire projection with exactly the seven keys the Agent validator requires. */
    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("toolCallId", toolCallId);
        wire.put("childSessionId", childSessionId);
        wire.put("childRunId", childRunId);
        wire.put("state", state);
        wire.put("summary", summary);
        wire.put("errorCode", errorCode);
        wire.put("truncated", truncated);
        return wire;
    }

    /**
     * Validate a complete fan-out result set.
     *
     * @param knownToolCallIds spawn_agent invocation ids recorded for the parent; a join row
     *                         with any other id is an unknown tool-call reference and is refused.
     */
    public static List<SpawnJoinChildResult> validateForParent(
            List<SpawnJoinChildResult> results, Set<String> knownToolCallIds) {
        if (results == null || results.isEmpty() || results.size() > MAX_RESULTS) {
            throw new SpawnJoinValidationException("child results are absent or exceed the contract limit");
        }
        Set<String> calls = new HashSet<>();
        Set<String> runs = new HashSet<>();
        List<SpawnJoinChildResult> copy = new ArrayList<>(results.size());
        for (SpawnJoinChildResult result : results) {
            if (result == null) {
                throw new SpawnJoinValidationException("child result is missing");
            }
            if (knownToolCallIds != null && !knownToolCallIds.contains(result.toolCallId())) {
                throw new SpawnJoinValidationException("child result references an unknown toolCallId");
            }
            if (!calls.add(result.toolCallId())) {
                throw new SpawnJoinValidationException("child result toolCallId is duplicated");
            }
            if (!runs.add(result.childRunId())) {
                throw new SpawnJoinValidationException("child result childRunId is duplicated");
            }
            copy.add(result);
        }
        return List.copyOf(copy);
    }

    /** Sanitized, code-point-bounded assistant summary. */
    public static Summary summarize(String raw) {
        if (raw == null || raw.isBlank()) {
            return new Summary("", false);
        }
        String redacted = LogRedactor.redact(raw);
        String normalized = redacted.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder readable = new StringBuilder(normalized.length());
        normalized.codePoints().forEach(codePoint -> {
            if (codePoint == '\n' || codePoint == '\t' || codePoint >= 0x20) {
                readable.appendCodePoint(codePoint);
            }
        });
        String stripped = readable.toString().strip();
        if (stripped.codePointCount(0, stripped.length()) <= MAX_SUMMARY_CODE_POINTS) {
            return new Summary(stripped, false);
        }
        int end = stripped.offsetByCodePoints(0, MAX_SUMMARY_CODE_POINTS);
        return new Summary(stripped.substring(0, end).stripTrailing(), true);
    }

    /**
     * Persistable error code. Invalid codes are collapsed to {@code RUN_TERMINAL} instead of
     * being dropped: the child failed, and the parent must see a reason-shaped code.
     */
    public static String normalizeErrorCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return ERROR_CODE.matcher(trimmed).matches() ? trimmed : "RUN_TERMINAL";
    }

    private static String canonicalUuid(String value, String field) {
        if (value == null) {
            throw new SpawnJoinValidationException("child result " + field + " is missing");
        }
        try {
            UUID parsed = UUID.fromString(value);
            if (!parsed.toString().equals(value)) {
                throw new SpawnJoinValidationException("child result " + field + " is not canonical");
            }
            return value;
        } catch (IllegalArgumentException invalid) {
            throw new SpawnJoinValidationException("child result " + field + " is invalid");
        }
    }

    public record Summary(String text, boolean truncated) {
    }

    public static final class SpawnJoinValidationException extends RuntimeException {
        public SpawnJoinValidationException(String message) {
            super(message);
        }
    }
}
