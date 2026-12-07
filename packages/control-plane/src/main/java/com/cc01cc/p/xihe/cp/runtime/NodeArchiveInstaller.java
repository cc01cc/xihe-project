package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Download and atomic archive handling for the pinned Node release.
 *
 * <p>Network failures keep the partial archive for a ranged retry. All verification and extraction
 * work happens in a per-install staging directory; the caller publishes the validated payload.</p>
 */
final class NodeArchiveInstaller {

    private static final Logger log = LoggerFactory.getLogger(NodeArchiveInstaller.class);
    private static final int MAX_ENTRIES = 20_000;
    private static final long MAX_ENTRY_BYTES = 128L * 1024 * 1024;
    private static final long MAX_UNCOMPRESSED_BYTES = 512L * 1024 * 1024;
    private static final int DOWNLOAD_ATTEMPTS = 3;
    private static final String INSTALL_MARKER = "install.json";

    private final NodeRelease release;
    private final ObjectMapper json;
    private final HttpClient http;

    NodeArchiveInstaller(NodeRelease release, ObjectMapper json, HttpClient http) {
        this.release = release;
        this.json = json;
        this.http = http;
    }

    NodeArchiveInstaller(NodeRelease release, ObjectMapper json) {
        this(release, json, HttpClient.newHttpClient());
    }

    void download(Path archive, HttpClient http, ProgressListener progress)
            throws IOException, InterruptedException {
        Files.createDirectories(archive.getParent());
        if ("file".equalsIgnoreCase(release.sourceUri().getScheme())) {
            copyLocal(archive, progress);
            return;
        }
        if (!"https".equalsIgnoreCase(release.sourceUri().getScheme())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    NodeRuntimeManager.NODE_RUNTIME_DOWNLOAD_FAILED,
                    "The Node runtime mirror must use https.");
        }
        Exception lastFailure = null;
        for (int attempt = 1; attempt <= DOWNLOAD_ATTEMPTS; attempt++) {
            try {
                downloadOnce(archive, http, progress);
                return;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } catch (Exception failure) {
                lastFailure = failure;
                if (Files.exists(archive) && Files.size(archive) > release.archiveBytes()) {
                    Files.deleteIfExists(archive);
                }
                log.warn("Node runtime download attempt {} failed errorType={}",
                        attempt, failure.getClass().getSimpleName());
            }
        }
        throw new CpApiException(HttpStatus.BAD_GATEWAY,
                NodeRuntimeManager.NODE_RUNTIME_DOWNLOAD_FAILED,
                "Node runtime download failed after " + DOWNLOAD_ATTEMPTS + " attempts.",
                lastFailure);
    }

    Path extractValidated(Path archive, Path staging) throws IOException {
        String actualDigest = sha256(archive);
        if (!release.archiveSha256().equalsIgnoreCase(actualDigest)) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    NodeRuntimeManager.NODE_RUNTIME_CHECKSUM_MISMATCH,
                    "Node archive checksum mismatch; nothing was installed.");
        }
        Path extracted = staging.resolve("extracted");
        extractZip(archive, extracted);
        Path payload = distributionRoot(extracted);
        Path stagedExecutable = payload.resolve(release.executableName());
        if (!Files.isRegularFile(stagedExecutable)) {
            throw invalidArchive("Node archive does not contain " + release.executableName() + ".");
        }
        String stagedVersion = probeVersion(stagedExecutable);
        if (!("v" + release.version()).equals(stagedVersion)) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY,
                    NodeRuntimeManager.NODE_RUNTIME_PROBE_FAILED,
                    "Downloaded Node reported " + stagedVersion + ", expected v"
                            + release.version() + ".");
        }
        return payload;
    }

    String probeVersion(Path executable) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(executable.toString(), "--version");
            builder.directory(executable.getParent().toFile());
            builder.redirectErrorStream(true);
            Map<String, String> environment = builder.environment();
            environment.clear();
            copyEnv(environment, "SYSTEMROOT");
            copyEnv(environment, "WINDIR");
            copyEnv(environment, "TEMP");
            copyEnv(environment, "TMP");
            process = builder.start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new CpApiException(HttpStatus.BAD_GATEWAY,
                        NodeRuntimeManager.NODE_RUNTIME_PROBE_FAILED,
                        "Managed Node version probe timed out.");
            }
            String output = new String(process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8).trim();
            if (process.exitValue() != 0 || output.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_GATEWAY,
                        NodeRuntimeManager.NODE_RUNTIME_PROBE_FAILED,
                        "Managed Node version probe failed.");
            }
            return output.lines().findFirst().orElse("").trim();
        } catch (CpApiException error) {
            throw error;
        } catch (Exception error) {
            if (process != null) {
                process.destroyForcibly();
            }
            throw new CpApiException(HttpStatus.BAD_GATEWAY,
                    NodeRuntimeManager.NODE_RUNTIME_PROBE_FAILED,
                    "Managed Node could not be executed.", error);
        }
    }

    void writeMarker(Path installDir) throws IOException {
        Path executable = installDir.resolve(release.executableName());
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("kind", "node");
        marker.put("version", release.version());
        marker.put("platform", release.platform());
        marker.put("archiveSha256", release.archiveSha256());
        marker.put("archiveBytes", release.archiveBytes());
        marker.put("executable", release.executableName());
        marker.put("executableSha256", sha256(executable));
        marker.put("sourceKind", release.sourceKind());
        marker.put("installedAt", Instant.now().toString());
        Files.writeString(installDir.resolve(INSTALL_MARKER),
                json.writeValueAsString(marker), StandardCharsets.UTF_8);
    }

    InstallMarker readMarker(Path installDir) {
        Path marker = installDir.resolve(INSTALL_MARKER);
        if (!Files.isRegularFile(marker)) {
            return null;
        }
        try {
            Map<?, ?> body = json.readValue(Files.readString(marker), Map.class);
            return new InstallMarker(
                    readString(body, "version"),
                    readString(body, "platform"),
                    readString(body, "archiveSha256"));
        } catch (Exception error) {
            return null;
        }
    }

    private void copyLocal(Path archive, ProgressListener progress) throws IOException {
        Path local = Path.of(release.sourceUri()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(local)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    NodeRuntimeManager.NODE_RUNTIME_DOWNLOAD_FAILED,
                    "Configured local Node archive does not exist.");
        }
        long size = Files.size(local);
        if (size != release.archiveBytes()) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY,
                    NodeRuntimeManager.NODE_RUNTIME_DOWNLOAD_FAILED,
                    "Local Node archive size mismatch; expected " + release.archiveBytes()
                            + " bytes, got " + size + ".");
        }
        Files.copy(local, archive, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        progress.update(ManagedRuntimeService.STATE_DOWNLOADING, size, release.archiveBytes());
    }

    private void downloadOnce(Path archive, HttpClient http, ProgressListener progress)
            throws IOException, InterruptedException {
        long offset = Files.isRegularFile(archive) ? Files.size(archive) : 0L;
        if (offset > release.archiveBytes()) {
            Files.deleteIfExists(archive);
            offset = 0L;
        }
        if (offset == release.archiveBytes()) {
            progress.update(ManagedRuntimeService.STATE_DOWNLOADING, offset,
                    release.archiveBytes());
            return;
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(release.sourceUri())
                .timeout(Duration.ofMinutes(10))
                .GET();
        if (offset > 0) {
            builder.header("Range", "bytes=" + offset + "-");
        }
        HttpResponse<InputStream> response =
                http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        int status = response.statusCode();
        boolean append = false;
        if (status == 206 && offset > 0) {
            append = true;
        } else if (status == 200) {
            offset = 0L;
        } else if (status == 416 && offset == release.archiveBytes()) {
            return;
        } else {
            throw new IOException("Node archive answered HTTP " + status);
        }
        long written = offset;
        StandardOpenOption[] options = append
                ? new StandardOpenOption[] {
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND
                }
                : new StandardOpenOption[] {
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE
                };
        try (InputStream input = response.body();
                OutputStream output = Files.newOutputStream(archive, options)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                written += read;
                if (written > release.archiveBytes()) {
                    throw new IOException("Node archive exceeded the pinned size");
                }
                output.write(buffer, 0, read);
                progress.update(ManagedRuntimeService.STATE_DOWNLOADING, written,
                        release.archiveBytes());
            }
        }
        if (written != release.archiveBytes()) {
            throw new IOException("Node archive ended at " + written + " of "
                    + release.archiveBytes() + " bytes");
        }
    }

    private void extractZip(Path archive, Path targetRoot) throws IOException {
        Files.createDirectories(targetRoot);
        Set<String> seen = new LinkedHashSet<>();
        long total = 0L;
        int count = 0;
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                count++;
                if (count > MAX_ENTRIES) {
                    throw invalidArchive("Node archive has too many entries.");
                }
                String name = normalizeZipName(entry.getName());
                if (!seen.add(name)) {
                    throw invalidArchive("Node archive contains a duplicate entry.");
                }
                Path target = safeTarget(targetRoot, name);
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                if (entry.getSize() > MAX_ENTRY_BYTES) {
                    throw invalidArchive("Node archive contains an oversized file.");
                }
                Files.createDirectories(target.getParent());
                try (InputStream input = zip.getInputStream(entry);
                        OutputStream output = Files.newOutputStream(target,
                                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    total += copyBounded(input, output, MAX_ENTRY_BYTES);
                    if (total > MAX_UNCOMPRESSED_BYTES) {
                        throw invalidArchive("Node archive expands beyond the allowed size.");
                    }
                }
            }
        } catch (CpApiException error) {
            throw error;
        } catch (Exception error) {
            throw invalidArchive("Node archive could not be extracted.");
        }
        if (count == 0) {
            throw invalidArchive("Node archive is empty.");
        }
    }

    private Path distributionRoot(Path extracted) throws IOException {
        try (Stream<Path> children = Files.list(extracted)) {
            List<Path> rows = children.toList();
            if (rows.size() == 1
                    && Files.isDirectory(rows.get(0))
                    && Files.isRegularFile(rows.get(0).resolve(release.executableName()))) {
                return rows.get(0);
            }
        }
        return extracted;
    }

    private static String normalizeZipName(String raw) {
        String name = raw == null ? "" : raw.replace('\\', '/');
        if (name.isBlank() || name.startsWith("/") || name.matches("^[A-Za-z]:.*")
                || name.indexOf(':') >= 0) {
            throw invalidArchive("Node archive contains an unsafe path.");
        }
        for (String segment : name.split("/")) {
            if ("..".equals(segment)) {
                throw invalidArchive("Node archive path escapes the staging directory.");
            }
        }
        return name;
    }

    private static Path safeTarget(Path root, String name) {
        Path target = root.resolve(name).normalize();
        if (!target.startsWith(root)) {
            throw invalidArchive("Node archive path escapes the staging directory.");
        }
        return target;
    }

    private static long copyBounded(InputStream input, OutputStream output, long limit)
            throws IOException {
        long total = 0L;
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read == 0) {
                continue;
            }
            total += read;
            if (total > limit) {
                throw new IOException("Entry exceeds the configured byte limit");
            }
            output.write(buffer, 0, read);
        }
        return total;
    }

    private static void copyEnv(Map<String, String> target, String key) {
        String value = System.getenv(key);
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    private static String readString(Map<?, ?> body, String key) {
        Object value = body.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private static CpApiException invalidArchive(String detail) {
        return new CpApiException(HttpStatus.BAD_GATEWAY,
                NodeRuntimeManager.NODE_RUNTIME_ARCHIVE_INVALID, detail);
    }

    private static String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(path)) {
                byte[] buffer = new byte[64 * 1024];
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

    @FunctionalInterface
    interface ProgressListener {
        void update(String state, long downloadedBytes, long totalBytes);
    }

    record InstallMarker(String version, String platform, String archiveSha256) {}
}
