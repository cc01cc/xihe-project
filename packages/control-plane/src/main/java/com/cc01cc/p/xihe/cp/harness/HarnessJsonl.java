package com.cc01cc.p.xihe.cp.harness;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/** Bounded line reader shared by file-backed harness adapters. */
final class HarnessJsonl {

    private static final long DEFAULT_SCAN_BUDGET_MILLIS = 30_000;

    private HarnessJsonl() {
    }

    static void forEachLine(Path file, int maxLines, LineConsumer consumer)
            throws IOException {
        forEachLine(file, maxLines, DEFAULT_SCAN_BUDGET_MILLIS, consumer);
    }

    static void forEachLine(
            Path file, int maxLines, long budgetMillis, LineConsumer consumer)
            throws IOException {
        if (Files.isSymbolicLink(file)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Harness source file is not a regular file");
        }
        long deadline = System.nanoTime() + Math.max(1, budgetMillis) * 1_000_000L;
        int lines = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS),
                StandardCharsets.UTF_8), 64 * 1024)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if ((lines & 0x3ff) == 0 && System.nanoTime() > deadline) {
                    throw new IOException("Harness source scan exceeded time budget");
                }
                if (lines++ >= maxLines) {
                    return;
                }
                if (!line.isBlank()) {
                    consumer.accept(line);
                }
            }
        }
    }

    static Instant instant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException error) {
            return null;
        }
    }

    static String text(String value, int maxChars) {
        if (value == null) {
            return "";
        }
        String normalized = value.strip();
        return normalized.length() <= maxChars
                ? normalized : normalized.substring(0, maxChars);
    }

    @FunctionalInterface
    interface LineConsumer {
        void accept(String line) throws IOException;
    }
}
