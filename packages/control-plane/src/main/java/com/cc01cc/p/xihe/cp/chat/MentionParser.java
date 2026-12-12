package com.cc01cc.p.xihe.cp.chat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class MentionParser {
    public record RosterEntry(UUID participantId, String principalKind, String displayName,
                              String role, String respondPolicy, Instant disabledAt) {
        public boolean enabled() {
            return disabledAt == null;
        }
    }
    public record Mention(UUID participantId, String displayName) {}
    public record ParseResult(boolean all, List<Mention> mentions, List<String> unresolvedTokens) {
        public static ParseResult empty() {
            return new ParseResult(false, List.of(), List.of());
        }
    }
    private MentionParser() {}
    public static boolean isReservedDisplayName(String displayName) {
        return displayName != null && "all".equalsIgnoreCase(displayName.trim());
    }
    public static ParseResult parse(String content, List<RosterEntry> roster) {
        if (content == null || content.isBlank() || roster == null || roster.isEmpty()) {
            return ParseResult.empty();
        }
        List<Mention> mentions = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        boolean all = false;
        boolean[] code = codeMask(content);
        int index = 0;
        while (index < content.length()) {
            int at = content.indexOf('@', index);
            if (at < 0) {
                break;
            }
            if (code[at]) {
                index = at + 1;
                continue;
            }
            int tokenStart = at + 1;
            if (tokenStart < content.length() && !isTokenBoundary(content.charAt(tokenStart - 2 < 0
                    ? 0 : tokenStart - 1)) && at > 0 && !isTokenBoundary(content.charAt(at - 1))) {
                index = tokenStart;
                continue;
            }
            if (content.regionMatches(true, tokenStart, "all", 0, 3)
                    && boundaryAt(content, tokenStart + 3)) {
                all = true;
                index = tokenStart + 3;
                continue;
            }
            RosterEntry match = longestMatch(content, tokenStart, roster);
            if (match == null) {
                int end = tokenEnd(content, tokenStart);
                unresolved.add(content.substring(at, end));
                index = end;
            } else {
                mentions.add(new Mention(match.participantId(), match.displayName()));
                index = tokenStart + match.displayName().length();
                if (index < content.length() && isTokenBoundary(content.charAt(index))) {
                    index += 1;
                }
            }
        }
        return new ParseResult(all, List.copyOf(mentions), List.copyOf(unresolved));
    }
    private static RosterEntry longestMatch(String content, int from, List<RosterEntry> roster) {
        int bestLength = 0;
        int matchesAtBest = 0;
        RosterEntry best = null;
        for (RosterEntry entry : roster) {
            String name = entry.displayName();
            if (!entry.enabled() || name == null || name.isEmpty()) {
                continue;
            }
            if (!content.startsWith(name, from) || !boundaryAt(content, from + name.length())) {
                continue;
            }
            if (name.length() > bestLength) {
                bestLength = name.length();
                matchesAtBest = 1;
                best = entry;
            } else if (name.length() == bestLength) {
                matchesAtBest++;
            }
        }
        return matchesAtBest == 1 ? best : null;
    }
    private static boolean boundaryAt(String content, int index) {
        return index >= content.length() || isTokenBoundary(content.charAt(index));
    }
    private static boolean isTokenBoundary(char c) {
        return Character.isWhitespace(c) || c == '\n' || c == '\r' || c == '\t';
    }
    private static int tokenEnd(String content, int from) {
        int end = from;
        while (end < content.length() && !isTokenBoundary(content.charAt(end))) {
            end++;
        }
        return end;
    }
    private static boolean[] codeMask(String content) {
        boolean[] code = new boolean[content.length()];
        List<int[]> fences = fenceRegions(content);
        for (int[] region : fences) {
            for (int index = region[0]; index < region[1]; index++) {
                code[index] = true;
            }
        }
        int proseStart = 0;
        for (int[] region : fences) {
            maskInlineCodeSpans(content, proseStart, region[0], code);
            proseStart = region[1];
        }
        maskInlineCodeSpans(content, proseStart, content.length(), code);
        return code;
    }
    private static List<int[]> fenceRegions(String content) {
        List<int[]> regions = new ArrayList<>();
        int cursor = 0;
        while (cursor < content.length()) {
            int lineEnd = lineEndOf(content, cursor);
            int markerStart = skipIndent(content, cursor, lineEnd);
            int opening = markerStart < 0 || markerStart >= lineEnd
                    ? 0 : fenceOpeningLength(content, markerStart, lineEnd);
            if (opening == 0) {
                cursor = lineEnd >= content.length() ? content.length() : lineEnd + 1;
                continue;
            }
            char marker = content.charAt(markerStart);
            int closeEnd = -1;
            int probe = lineEnd + 1;
            while (probe < content.length()) {
                int probeEnd = lineEndOf(content, probe);
                if (isClosingFence(content, probe, probeEnd, marker, opening)) {
                    closeEnd = probeEnd;
                    break;
                }
                probe = probeEnd + 1;
            }
            int regionEnd = closeEnd < 0 ? content.length()
                    : Math.min(closeEnd + 1, content.length());
            regions.add(new int[]{cursor, regionEnd});
            cursor = regionEnd;
        }
        return regions;
    }
    private static int fenceOpeningLength(String content, int from, int lineEnd) {
        char marker = content.charAt(from);
        if (marker != '`' && marker != '~') {
            return 0;
        }
        int run = runLength(content, from, lineEnd, marker);
        if (run < 3) {
            return 0;
        }
        if (marker == '`' && content.indexOf('`', from + run) >= 0
                && content.indexOf('`', from + run) < lineEnd) {
            return 0;
        }
        return run;
    }
    private static boolean isClosingFence(String content, int lineStart, int lineEnd,
                                          char marker, int opening) {
        int markerStart = skipIndent(content, lineStart, lineEnd);
        if (markerStart < 0 || runLength(content, markerStart, lineEnd, marker) < opening) {
            return false;
        }
        for (int index = markerStart; index < lineEnd; index++) {
            char c = content.charAt(index);
            if (c != marker && !Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }
    private static void maskInlineCodeSpans(String content, int from, int to, boolean[] code) {
        int index = from;
        while (index < to) {
            if (content.charAt(index) != '`') {
                index++;
                continue;
            }
            int opening = runLength(content, index, to, '`');
            int close = closingBacktickRun(content, index + opening, to, opening);
            if (close < 0) {
                index += opening;
                continue;
            }
            int end = Math.min(close + opening, to);
            for (int marked = index; marked < end; marked++) {
                code[marked] = true;
            }
            index = end;
        }
    }
    private static int closingBacktickRun(String content, int from, int to, int length) {
        int index = from;
        while (index < to) {
            if (content.charAt(index) != '`') {
                index++;
                continue;
            }
            int run = runLength(content, index, to, '`');
            if (run == length) {
                return index;
            }
            index += run;
        }
        return -1;
    }
    private static int lineEndOf(String content, int lineStart) {
        int newline = content.indexOf('\n', lineStart);
        return newline < 0 ? content.length() : newline;
    }
    private static int skipIndent(String content, int from, int to) {
        int index = from;
        while (index < to && content.charAt(index) == ' ') {
            index++;
        }
        return index - from <= 3 ? index : -1;
    }
    private static int runLength(String content, int from, int to, char marker) {
        int index = from;
        while (index < to && content.charAt(index) == marker) {
            index++;
        }
        return index - from;
    }
}
