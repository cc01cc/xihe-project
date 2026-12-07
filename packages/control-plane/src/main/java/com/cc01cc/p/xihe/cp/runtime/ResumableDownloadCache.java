package com.cc01cc.p.xihe.cp.runtime;

import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** File layout, sidecar persistence and digest helpers for {@link ResumableDownloader}. */
final class ResumableDownloadCache {

    private static final int BUFFER_BYTES = 64 * 1024;

    private ResumableDownloadCache() {}

    static Paths paths(ResumableDownloadRequest request) {
        Path base = request.cacheDirectory().toAbsolutePath().normalize();
        String partialName = request.partialFileName();
        String finalName = request.finalFileName();
        if (!safeName(partialName) || !safeName(finalName)) {
            throw escape();
        }
        Path partial = base.resolve(partialName).normalize();
        Path finalFile = base.resolve(finalName).normalize();
        if (!partial.startsWith(base) || !finalFile.startsWith(base)
                || partial.equals(base) || finalFile.equals(base)) {
            throw escape();
        }
        Path sidecar = partial.resolveSibling(partialName + ".json");
        Path sidecarTmp = partial.resolveSibling(partialName + ".json.tmp");
        return new Paths(base, partial, finalFile, sidecar, sidecarTmp);
    }

    static Sidecar readSidecar(Path path, ObjectMapper json) {
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            Map<?, ?> body = json.readValue(
                    Files.readString(path, StandardCharsets.UTF_8), Map.class);
            return new Sidecar(
                    text(body, "source"),
                    text(body, "etag"),
                    text(body, "lastModified"),
                    number(body, "totalBytes"),
                    number(body, "downloadedBytes"),
                    text(body, "sha256"),
                    instant(body, "createdAt"),
                    instant(body, "lastAttemptAt"));
        } catch (Exception error) {
            return null;
        }
    }

    static void writeSidecar(Path target, Sidecar state, ObjectMapper json)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", state.source());
        body.put("etag", state.etag());
        body.put("lastModified", state.lastModified());
        body.put("totalBytes", state.totalBytes());
        body.put("downloadedBytes", state.downloadedBytes());
        body.put("sha256", state.sha256());
        body.put("createdAt", state.createdAt() == null
                ? null : state.createdAt().toString());
        body.put("lastAttemptAt", state.lastAttemptAt() == null
                ? null : state.lastAttemptAt().toString());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(tmp, json.writeValueAsString(body), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicFailed) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static boolean completed(Path file, ResumableDownloadRequest request) throws IOException {
        long size = Files.size(file);
        if (request.expectedBytes() > 0 && size != request.expectedBytes()) {
            return false;
        }
        return request.expectedSha256() == null
                || sha256(file).equalsIgnoreCase(request.expectedSha256());
    }

    static void publish(Paths paths) throws IOException {
        try {
            Files.move(paths.partialFile(), paths.finalFile(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicFailed) {
            Files.move(paths.partialFile(), paths.finalFile(),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        Files.deleteIfExists(paths.sidecar());
        Files.deleteIfExists(paths.sidecarTmp());
    }

    static void discard(Paths paths) throws IOException {
        Files.deleteIfExists(paths.partialFile());
        Files.deleteIfExists(paths.sidecar());
        Files.deleteIfExists(paths.sidecarTmp());
    }

    static void clear(Paths paths) throws IOException {
        discard(paths);
        Files.deleteIfExists(paths.finalFile());
    }

    static String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(path)) {
                byte[] buffer = new byte[BUFFER_BYTES];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (read > 0) {
                        digest.update(buffer, 0, read);
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static String text(Map<?, ?> body, String key) {
        Object value = body.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static long number(Map<?, ?> body, String key) {
        Object value = body.get(key);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static Instant instant(Map<?, ?> body, String key) {
        String value = text(body, key);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static boolean safeName(String name) {
        return name != null && !name.isBlank()
                && !".".equals(name) && !"..".equals(name)
                && name.indexOf('/') < 0 && name.indexOf('\\') < 0
                && name.indexOf(':') < 0;
    }

    private static ResumableDownloadException escape() {
        return new ResumableDownloadException(ResumableDownloader.PATH_ESCAPE,
                "Download target escapes the cache directory", false, false);
    }

    record Paths(
            Path cacheDirectory,
            Path partialFile,
            Path finalFile,
            Path sidecar,
            Path sidecarTmp) {}

    record Sidecar(
            String source,
            String etag,
            String lastModified,
            long totalBytes,
            long downloadedBytes,
            String sha256,
            Instant createdAt,
            Instant lastAttemptAt) {

        String validator() {
            if (etag != null && !etag.isBlank() && !etag.startsWith("W/")) {
                return etag;
            }
            if (lastModified != null && !lastModified.isBlank()) {
                return lastModified;
            }
            return etag != null && !etag.isBlank() ? etag : null;
        }

        Sidecar withProgress(long bytes, Instant at) {
            return new Sidecar(source, etag, lastModified, totalBytes, bytes, sha256,
                    createdAt, at);
        }
    }
}
