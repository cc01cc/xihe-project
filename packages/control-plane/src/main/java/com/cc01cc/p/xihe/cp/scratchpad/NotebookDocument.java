package com.cc01cc.p.xihe.cp.scratchpad;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure document operations for a single Markdown notebook.
 */
final class NotebookDocument {

    private NotebookDocument() {
    }

    static List<String> lines(String body) {
        String text = body == null ? "" : body;
        if (text.isEmpty()) {
            return List.of();
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.endsWith("\n")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty()) {
            return List.of();
        }
        return List.of(normalized.split("\n", -1));
    }

    static int lineCount(String body) {
        return lines(body).size();
    }

    static int nonEmptyLineCount(String body) {
        return (int) lines(body).stream().filter(line -> !line.isBlank()).count();
    }

    static int paragraphCount(String body) {
        int count = 0;
        boolean inParagraph = false;
        for (String line : lines(body)) {
            if (line.isBlank()) {
                inParagraph = false;
            } else if (!inParagraph) {
                count += 1;
                inParagraph = true;
            }
        }
        return count;
    }

    static int codePointCount(String body) {
        String text = body == null ? "" : body;
        return text.codePointCount(0, text.length());
    }

    static int utf8Bytes(String body) {
        return (body == null ? "" : body).getBytes(StandardCharsets.UTF_8).length;
    }

    static String append(String body, String chunk) {
        String current = body == null ? "" : normalizeNewlines(body);
        String addition = chunk == null ? "" : normalizeNewlines(chunk);
        if (addition.isEmpty()) {
            return current;
        }
        String separator = current.isEmpty() || current.endsWith("\n") ? "" : "\n";
        String suffix = addition.endsWith("\n") ? "" : "\n";
        return current + separator + addition + suffix;
    }

    static String replaceRange(String body, int startLine, int endLine, String replacement) {
        List<String> current = lines(body);
        if (current.isEmpty() && startLine == 1 && endLine == 0) {
            return normalizedDocument(replacement);
        }
        if (startLine < 1 || endLine < startLine
                || startLine > current.size() || endLine > current.size()) {
            throw new ScratchpadRangeException(startLine, endLine, current.size());
        }
        List<String> replacementLines = lines(replacement);
        List<String> next = new ArrayList<>(current.subList(0, startLine - 1));
        next.addAll(replacementLines);
        next.addAll(current.subList(endLine, current.size()));
        return next.isEmpty() ? "" : String.join("\n", next) + "\n";
    }

    static LineSegment readLines(String body, int fromLine, int maxLines,
                                 int everyN, boolean skipEmpty) {
        List<String> all = lines(body);
        if (fromLine < 1 || fromLine > all.size() + 1) {
            throw new ScratchpadRangeException(fromLine, fromLine, all.size());
        }
        StringBuilder text = new StringBuilder();
        int taken = 0;
        int firstLine = 0;
        int lastLine = 0;
        int nextLine = fromLine;
        int step = Math.max(1, everyN);
        while (nextLine <= all.size() && taken < maxLines) {
            int currentLine = nextLine;
            nextLine += step;
            String line = all.get(currentLine - 1);
            if (skipEmpty && line.isBlank()) {
                continue;
            }
            if (taken > 0) {
                text.append('\n');
            }
            text.append(currentLine).append('\t').append(line);
            if (firstLine == 0) {
                firstLine = currentLine;
            }
            lastLine = currentLine;
            taken += 1;
        }
        if (taken >= maxLines && nextLine <= all.size()) {
            nextLine = lastLine + step;
        }
        return new LineSegment(text.toString(), firstLine, lastLine,
                new Cursor(0, nextLine, 0));
    }

    static ParagraphSegment readParagraphs(String body, int fromParagraph, int maxParagraphs) {
        List<Paragraph> paragraphs = paragraphs(body);
        if (fromParagraph < 1 || fromParagraph > paragraphs.size() + 1) {
            throw new ScratchpadRangeException(fromParagraph, fromParagraph, paragraphs.size());
        }
        int startIndex = fromParagraph - 1;
        int endIndex = Math.min(paragraphs.size(), startIndex + maxParagraphs);
        List<Paragraph> selected = paragraphs.subList(startIndex, endIndex);
        String text = selected.stream()
                .map(Paragraph::text)
                .reduce((left, right) -> left + "\n\n" + right)
                .orElse("");
        int startLine = selected.isEmpty() ? 0 : selected.getFirst().startLine();
        int endLine = selected.isEmpty() ? 0 : selected.getLast().endLine();
        return new ParagraphSegment(text, fromParagraph, endIndex,
                startLine, endLine, new Cursor(0, endLine + 1, endIndex + 1));
    }

    static SearchResult search(String body, String keyword, int fromLine, int limit) {
        List<String> all = lines(body);
        if (fromLine < 1 || fromLine > all.size() + 1) {
            throw new ScratchpadRangeException(fromLine, fromLine, all.size());
        }
        String needle = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            throw new ScratchpadRangeException(0, 0, all.size());
        }
        List<LineHit> hits = new ArrayList<>();
        int nextLine = fromLine;
        for (int index = fromLine - 1; index < all.size(); index += 1) {
            nextLine = index + 2;
            String line = all.get(index);
            if (line.toLowerCase(Locale.ROOT).contains(needle)) {
                hits.add(new LineHit(index + 1, line));
                if (hits.size() >= limit) {
                    break;
                }
            }
        }
        return new SearchResult(List.copyOf(hits), nextLine);
    }

    static List<Paragraph> paragraphs(String body) {
        List<String> allLines = lines(body);
        List<Paragraph> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int startLine = 0;
        int endLine = 0;
        for (int index = 0; index < allLines.size(); index += 1) {
            String line = allLines.get(index);
            if (line.isBlank()) {
                if (startLine != 0) {
                    result.add(new Paragraph(current.toString(), startLine, endLine));
                    current.setLength(0);
                    startLine = 0;
                }
                continue;
            }
            if (startLine == 0) {
                startLine = index + 1;
            } else {
                current.append('\n');
            }
            current.append(line);
            endLine = index + 1;
        }
        if (startLine != 0) {
            result.add(new Paragraph(current.toString(), startLine, endLine));
        }
        return List.copyOf(result);
    }

    static Stats stats(String body) {
        return new Stats(lineCount(body), nonEmptyLineCount(body), paragraphCount(body),
                codePointCount(body), utf8Bytes(body));
    }

    private static String normalizedDocument(String body) {
        String normalized = normalizeNewlines(body == null ? "" : body);
        if (normalized.isEmpty() || normalized.endsWith("\n")) {
            return normalized;
        }
        return normalized + "\n";
    }

    private static String normalizeNewlines(String value) {
        return value.replace("\r\n", "\n").replace('\r', '\n');
    }

    record Cursor(long revision, int nextLine, int nextParagraph) {
    }

    record Stats(int lines, int nonEmptyLines, int paragraphs, int codePoints, int utf8Bytes) {
    }

    record LineSegment(String text, int startLine, int endLine, Cursor cursor) {
    }

    record Paragraph(String text, int startLine, int endLine) {
    }

    record ParagraphSegment(String text, int startParagraph, int endParagraph,
                            int startLine, int endLine, Cursor cursor) {
    }

    record LineHit(int line, String text) {
    }

    record SearchResult(List<LineHit> hits, int nextLine) {
    }

    static final class ScratchpadRangeException extends RuntimeException {
        private final int startLine;
        private final int endLine;
        private final int total;

        ScratchpadRangeException(int startLine, int endLine, int total) {
            super("Requested notebook range is outside the current document");
            this.startLine = startLine;
            this.endLine = endLine;
            this.total = total;
        }

        int startLine() { return startLine; }
        int endLine() { return endLine; }
        int total() { return total; }
    }
}
