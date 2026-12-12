package com.cc01cc.p.xihe.cp.policy;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

public final class PathKey {
    private PathKey() {}
    public static String lexical(String raw) {
        if (raw == null) {
            return null;
        }
        if (hasDotSegments(raw) || isUncOrExtended(raw)) {
            return null;
        }
        if (isSchemeValue(raw)) {
            return collapseLexically(raw);
        }
        try {
            String normalized = Path.of(raw).normalize().toString().replace('\\', '/');
            int end = normalized.length();
            while (end > 1 && normalized.charAt(end - 1) == '/') {
                end--;
            }
            return normalized.substring(0, end).toLowerCase(java.util.Locale.ROOT);
        } catch (InvalidPathException invalid) {
            return null;
        }
    }
    public static String lexicalPattern(String raw) {
        if (raw == null) {
            return null;
        }
        if (hasDotSegments(raw) || isUncOrExtended(raw)) {
            return null;
        }
        return collapseLexically(raw);
    }
    public static String runtimeHostPath(String lexical) {
        if (lexical == null || lexical.length() != 2) {
            return lexical;
        }
        if (lexical.charAt(1) != ':' || !Character.isLetter(lexical.charAt(0))) {
            return lexical;
        }
        return lexical + "/";
    }
    private static String collapseLexically(String raw) {
        String normalized = raw.replace('\\', '/');
        int end = normalized.length();
        while (end > 1 && normalized.charAt(end - 1) == '/') {
            end--;
        }
        return normalized.substring(0, end).toLowerCase(java.util.Locale.ROOT);
    }
    static boolean isSchemeValue(String raw) {
        int colon = raw.indexOf(':');
        if (colon < 0) {
            return false;
        }
        if (colon == 1 && Character.isLetter(raw.charAt(0))) {
            return false;
        }
        int separator = -1;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '/' || c == '\\') {
                separator = i;
                break;
            }
        }
        return separator < 0 || colon < separator;
    }
    public static String real(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Path.of(raw).toRealPath().toString().replace('\\', '/')
                    .toLowerCase(java.util.Locale.ROOT);
        } catch (IOException | InvalidPathException notResolvable) {
            return null;
        }
    }
    public static boolean sameLexical(String a, String b) {
        String normalized = lexical(a);
        return normalized != null && normalized.equals(lexical(b));
    }
    public static boolean withinLexical(String candidate, String base) {
        String normalizedBase = lexical(base);
        String normalizedCandidate = lexical(candidate);
        if (normalizedBase == null || normalizedCandidate == null || normalizedBase.isEmpty()) {
            return false;
        }
        return normalizedCandidate.equals(normalizedBase)
                || normalizedCandidate.startsWith(normalizedBase + "/");
    }
    public static boolean sameReal(String a, String b) {
        String normalized = real(a);
        return normalized != null && normalized.equals(real(b));
    }
    public static boolean hasDotSegments(String raw) {
        if (raw == null) {
            return false;
        }
        for (String segment : raw.replace('\\', '/').split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                return true;
            }
        }
        return false;
    }
    public static boolean isUncOrExtended(String raw) {
        return raw != null && raw.replace('/', '\\').startsWith("\\\\");
    }
    public static String phys(String raw) {
        String normalized = lexical(raw);
        return normalized == null ? null : "phys:" + normalized;
    }
}
