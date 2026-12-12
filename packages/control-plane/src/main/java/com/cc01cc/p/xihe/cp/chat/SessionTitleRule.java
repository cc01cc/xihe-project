package com.cc01cc.p.xihe.cp.chat;

import java.text.BreakIterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

public final class SessionTitleRule {
    public static final int MAX_TITLE_UNITS = 24;
    public static final String ELLIPSIS = "\u2026";
    public static final List<String> DEFAULT_TITLES =
            List.of("Untitled", "Untitled session", "\u672a\u547d\u540d\u4f1a\u8bdd");
    private static final int SCAN_LIMIT_CODE_POINTS = 512;
    private static final String NOISE = "#*`_~>-+:=|.()[]{}\\/!&;,@^$%";
    private static final Pattern ESCAPED_MARKER =
            Pattern.compile("\\\\([\\\\`*_{}\\[\\]()#+\\-.!>~|])");
    private static final Pattern FENCE_LINE = Pattern.compile("^\\s*(?:```|~~~).*$", Pattern.MULTILINE);
    private static final Pattern IMAGE = Pattern.compile("!\\[([^\\]\\n]*)]\\([^)\\n]*\\)");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]\\n]*)]\\([^)\\n]*\\)");
    private static final Pattern REFERENCE_LINK = Pattern.compile("\\[([^\\]\\n]*)]\\[[^\\]\\n]*]");
    private static final Pattern AUTOLINK = Pattern.compile("<((?:https?|ftp|mailto):[^>\\s]*)>");
    private static final Pattern HTML_TAG = Pattern.compile("</?[A-Za-z][A-Za-z0-9-]*(?:\\s[^>\\n]*)?/?>");
    private static final Pattern RULE_LINE = Pattern.compile("^\\s*(?:[-*_]\\s*){3,}$");
    private static final Pattern SETEXT_LINE = Pattern.compile("^\\s*=+\\s*$");
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("^\\s*\\|?[\\s:|-]+\\|?\\s*$");
    private static final Pattern LINE_PREFIX = Pattern.compile(
            "^(?:\\s*(?:#{1,6}\\s*|>\\s?|[-*+]\\s+|\\d{1,9}[.)]\\s+|\\[[ xX]]\\s+))+");
    private static final Pattern CLOSING_HASHES = Pattern.compile("\\s+#+\\s*$");
    private static final Pattern EMPHASIS = Pattern.compile("\\*\\*|__|~~|`|\\*");
    private static final Pattern UNDERSCORE_EMPHASIS =
            Pattern.compile("(?<![\\p{L}\\p{N}])_+|_+(?![\\p{L}\\p{N}])");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern PIPES = Pattern.compile("\\|");
    private SessionTitleRule() {
    }
    public static String derive(String rawContent) {
        if (rawContent == null || rawContent.isBlank()) {
            return "";
        }
        String text = head(rawContent);
        text = text.replace("\r\n", "\n").replace('\r', '\n').replace('\t', ' ');
        text = stripControlCharacters(text);
        text = ESCAPED_MARKER.matcher(text).replaceAll("$1");
        text = FENCE_LINE.matcher(text).replaceAll("");
        text = IMAGE.matcher(text).replaceAll("$1");
        text = LINK.matcher(text).replaceAll("$1");
        text = REFERENCE_LINK.matcher(text).replaceAll("$1");
        text = AUTOLINK.matcher(text).replaceAll("$1");
        text = HTML_TAG.matcher(text).replaceAll("");
        text = stripLineStructure(text);
        text = EMPHASIS.matcher(text).replaceAll("");
        text = UNDERSCORE_EMPHASIS.matcher(text).replaceAll("");
        text = PIPES.matcher(text).replaceAll(" ");
        text = WHITESPACE.matcher(text).replaceAll(" ").strip();
        text = stripEdgeNoise(text);
        if (!hasVisibleContent(text)) {
            return "";
        }
        return truncate(text);
    }
    public static boolean isDefaultTitle(String title) {
        if (title == null || title.isBlank()) {
            return true;
        }
        return DEFAULT_TITLES.contains(title.strip());
    }
    private static String head(String content) {
        if (content.codePointCount(0, content.length()) <= SCAN_LIMIT_CODE_POINTS) {
            return content;
        }
        return content.substring(0, content.offsetByCodePoints(0, SCAN_LIMIT_CODE_POINTS));
    }
    private static String stripControlCharacters(String text) {
        StringBuilder builder = new StringBuilder(text.length());
        text.codePoints().forEach(codePoint -> {
            if (codePoint == '\n' || !Character.isISOControl(codePoint)) {
                builder.appendCodePoint(codePoint);
            }
        });
        return builder.toString();
    }
    private static String stripLineStructure(String text) {
        StringBuilder builder = new StringBuilder(text.length());
        for (String line : text.split("\n", -1)) {
            if (RULE_LINE.matcher(line).matches()
                    || SETEXT_LINE.matcher(line).matches()
                    || TABLE_SEPARATOR.matcher(line).matches()) {
                builder.append('\n');
                continue;
            }
            String stripped = CLOSING_HASHES.matcher(LINE_PREFIX.matcher(line).replaceAll("")).replaceAll("");
            builder.append(stripped).append('\n');
        }
        return builder.toString();
    }
    private static boolean hasVisibleContent(String text) {
        return text.codePoints().anyMatch(codePoint ->
                !Character.isWhitespace(codePoint) && NOISE.indexOf(codePoint) < 0);
    }
    private static String stripEdgeNoise(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isNoise(text.charAt(start))) {
            start++;
        }
        while (end > start && isNoise(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end).strip();
    }
    private static boolean isNoise(int codePoint) {
        return Character.isWhitespace(codePoint) || NOISE.indexOf(codePoint) >= 0;
    }
    private static String truncate(String text) {
        BreakIterator boundaries = BreakIterator.getCharacterInstance(Locale.ROOT);
        boundaries.setText(text);
        int units = 0;
        int next = boundaries.next();
        while (next != BreakIterator.DONE) {
            units++;
            if (units == MAX_TITLE_UNITS) {
                if (next >= text.length()) {
                    return text;
                }
                return stripDanglingJoiners(text.substring(0, next)) + ELLIPSIS;
            }
            next = boundaries.next();
        }
        return text;
    }
    private static String stripDanglingJoiners(String text) {
        int end = text.length();
        while (end > 0) {
            int codePoint = text.codePointBefore(end);
            if (codePoint == 0x200D || codePoint == 0xFE0F || codePoint == 0xFE0E) {
                end -= Character.charCount(codePoint);
            } else {
                break;
            }
        }
        return text.substring(0, end);
    }
}
