package com.cc01cc.p.xihe.cp.audit;

import java.util.regex.Pattern;

/**
 * Shared wire-side redaction for audit detail text.
 *
 * <p>The stored row was already sanitized by {@link AuditLogger#sanitize} on the ordinary write
 * path, but audit history can also contain older or externally produced text. Both instance and
 * workspace read models therefore re-apply the same credential/bearer/assignment patterns and cap
 * the result. Keeping this in one helper prevents the two read faces from drifting apart.</p>
 */
final class AuditRedaction {

    static final int MAX_DETAIL_CHARS = 400;

    private static final Pattern CREDENTIAL_OR_KEY_ASSIGNMENT = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(\\\"?)(credential|credentials|token|key|private[_-]?key"
                    + "|signing[_-]?key|encryption[_-]?key)(\\\"?)(\\s*[:=]\\s*)"
                    + "(\\\"(?:\\\\.|[^\\\"])*\\\"|'(?:\\\\.|[^'])*'|\\{[^{}]*\\}"
                    + "|\\[[^\\[\\]]*\\]|[^\\s,;}]+)");

    private AuditRedaction() {}

    /**
     * Redact free text before it leaves CP. A null/blank detail stays absent rather than becoming
     * the literal text "null".
     */
    static String redactDetail(String detail) {
        if (detail == null || detail.isBlank()) {
            return null;
        }
        String redacted = AuditLogger.sanitize(detail);
        if (redacted == null || redacted.isBlank()) {
            return null;
        }
        redacted = CREDENTIAL_OR_KEY_ASSIGNMENT.matcher(redacted)
                .replaceAll("$1$2$3$4***redacted***");
        return redacted.length() > MAX_DETAIL_CHARS
                ? redacted.substring(0, MAX_DETAIL_CHARS) + "..."
                : redacted;
    }
}
