package com.cc01cc.p.xihe.cp.workspace.service;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** The bounded path normalisation and glob matching used by the context tree sources. */
public final class WorkspaceTreePathMatcher {

    private WorkspaceTreePathMatcher() {
    }

    public static String safeRelativePath(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String path = raw.replace('\\', '/');
        if (path.startsWith("/") || path.matches("^[A-Za-z]:.*")) {
            return null;
        }
        List<String> parts = new java.util.ArrayList<>();
        for (String part : path.split("/+")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                return null;
            }
            parts.add(part);
        }
        return parts.isEmpty() ? null : String.join("/", parts);
    }

    public static boolean excluded(List<Pattern> patterns, String path) {
        return patterns.stream().anyMatch(pattern -> pattern.matcher(path).matches());
    }

    public static Pattern glob(String raw) {
        String normalized = fold(raw.replace('\\', '/'));
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c == '*' && i + 1 < normalized.length() && normalized.charAt(i + 1) == '*') {
                regex.append(".*");
                i++;
            } else if (c == '*') {
                regex.append("[^/]*");
            } else if (c == '?') {
                regex.append("[^/]");
            } else {
                if (".(){}+$^|[]\\".indexOf(c) >= 0) {
                    regex.append('\\');
                }
                regex.append(c);
            }
        }
        return Pattern.compile(regex.append('$').toString());
    }

    public static String fold(String value) {
        return value.replace('\\', '/').toLowerCase(Locale.ROOT);
    }
}
