package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.runtime.ResumableDownloadRequest;
import com.cc01cc.p.xihe.cp.runtime.ResumableDownloader;
import com.cc01cc.p.xihe.cp.runtime.ResumableDownloadException;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * task-1676: fetch and unpack the two supported MCP package sources.
 *
 * <p>Url packages are zip archives; directory packages live under the configured source root.
 * Both are bounded (entries, per-file bytes, total bytes) and path-safe before the installer can
 * read a manifest or move a directory into {@code cp.mcp.package-root}.</p>
 */
@Service
public class McpPackageSourceService {

    private static final int MAX_ARCHIVE_BYTES = 64 * 1024 * 1024;
    private static final int MAX_UNCOMPRESSED_BYTES = 256 * 1024 * 1024;
    private static final int MAX_ENTRY_BYTES = 32 * 1024 * 1024;
    private static final int MAX_ENTRIES = 10_000;
    private static final String DOWNLOAD_DIR = ".downloads";

    private final InstanceMcpRegistryService registry;
    private final String packageRootValue;
    private final String sourceRootValue;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public McpPackageSourceService(
            InstanceMcpRegistryService registry,
            ObjectMapper json,
            @Value("${cp.mcp.package-root:${XIHE_DATA_DIR:/data/xihe}/mcp-packages}") String packageRoot,
            @Value("${cp.mcp.package-source-root:}") String sourceRoot) {
        this.registry = registry;
        this.json = json;
        this.packageRootValue = packageRoot;
        this.sourceRootValue = sourceRoot;
    }

    public PreparedSource prepare(String sourceKind, String source, String expectedDigest) {
        Path staging = null;
        try {
            Path stagingRoot = packageRoot().resolve(".staging");
            Files.createDirectories(stagingRoot);
            staging = Files.createTempDirectory(stagingRoot, "mcp-install-");
            if ("url".equals(sourceKind)) {
                return prepareUrl(source, expectedDigest, staging);
            }
            return prepareDirectory(source, expectedDigest, staging);
        } catch (CpApiException e) {
            deleteTree(staging);
            throw e;
        } catch (Exception e) {
            deleteTree(staging);
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "MCP_PACKAGE_DOWNLOAD_FAILED",
                    "MCP package source could not be read", e);
        }
    }

    public Path packageRoot() {
        if (packageRootValue == null || packageRootValue.isBlank()) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "MCP_PACKAGE_INSTALL_FAILED", "cp.mcp.package-root is not configured");
        }
        return Path.of(packageRootValue).toAbsolutePath().normalize();
    }

    private PreparedSource prepareUrl(String source, String expectedDigest, Path staging) throws Exception {
        if (expectedDigest == null) {
            throw invalid("sha256 is required for sourceType=url");
        }
        if (!registry.isAllowedEndpoint(source)) {
            throw invalid("source url is not an allowed outbound endpoint");
        }
        URI uri = URI.create(source.trim());
        ResumableDownloadRequest download = new ResumableDownloadRequest(
                uri,
                downloadDirectory(packageRoot()),
                fileBaseName(expectedDigest) + ".part",
                fileBaseName(expectedDigest) + ".zip",
                0L,
                MAX_ARCHIVE_BYTES,
                expectedDigest,
                Duration.ofSeconds(60),
                candidate -> registry.isAllowedEndpoint(candidate.toString()));
        Path archive;
        try {
            archive = new ResumableDownloader(json, http).download(download,
                    (written, total) -> { });
        } catch (ResumableDownloadException failure) {
            throw mapDownloadFailure(failure);
        }
        long bytes = Files.size(archive);
        if (bytes > MAX_ARCHIVE_BYTES) {
            throw invalid("source archive is larger than " + MAX_ARCHIVE_BYTES + " bytes");
        }
        String digest = sha256(archive);
        if (!digest.equals(expectedDigest)) {
            throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "MCP_PACKAGE_DIGEST_MISMATCH",
                    "source sha256 " + digest + " does not match expected " + expectedDigest);
        }
        extractZip(archive, staging);
        Files.deleteIfExists(archive);
        return new PreparedSource(staging, digest);
    }

    private PreparedSource prepareDirectory(String source, String expectedDigest, Path staging)
            throws Exception {
        if (sourceRootValue == null || sourceRootValue.isBlank()) {
            throw invalid("directory installs require cp.mcp.package-source-root");
        }
        Path root = Path.of(sourceRootValue).toAbsolutePath().normalize();
        Path directory = root.resolve(source).normalize();
        if (!directory.startsWith(root) || directory.equals(root)) {
            throw invalid("source directory must resolve under cp.mcp.package-source-root");
        }
        if (!Files.isDirectory(directory)) {
            throw invalid("source directory does not exist: " + source);
        }
        String digest = copyTree(directory, staging);
        if (expectedDigest != null && !digest.equals(expectedDigest)) {
            throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "MCP_PACKAGE_DIGEST_MISMATCH",
                    "directory sha256 " + digest + " does not match expected " + expectedDigest);
        }
        return new PreparedSource(staging, digest);
    }

    private void extractZip(Path archive, Path targetRoot) throws IOException {
        int entries = 0;
        long total = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new BufferedInputStream(Files.newInputStream(archive)))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries++;
                if (entries > MAX_ENTRIES) {
                    throw invalid("package has more than " + MAX_ENTRIES + " entries");
                }
                String name = entry.getName().replace('\\', '/');
                Path target = safeTarget(targetRoot, name);
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                Files.createDirectories(target.getParent());
                long written = copyBounded(zip, target, MAX_ENTRY_BYTES);
                if (written > MAX_ENTRY_BYTES) {
                    throw invalid("zip entry is larger than " + MAX_ENTRY_BYTES + " bytes: " + name);
                }
                total += written;
                if (total > MAX_UNCOMPRESSED_BYTES) {
                    throw invalid("package expands beyond " + MAX_UNCOMPRESSED_BYTES + " bytes");
                }
            }
        }
        if (entries == 0) {
            throw invalid("package archive is empty");
        }
    }

    private String copyTree(Path sourceRoot, Path targetRoot) throws IOException {
        MessageDigest digest = sha256Digest();
        int entries = 0;
        long total = 0;
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(sourceRoot)) {
            paths = walk.sorted().toList();
        }
        for (Path path : paths) {
            if (path.equals(sourceRoot)) {
                continue;
            }
            entries++;
            if (entries > MAX_ENTRIES) {
                throw invalid("package has more than " + MAX_ENTRIES + " entries");
            }
            if (Files.isSymbolicLink(path)) {
                throw invalid("package must not contain symbolic links: " + sourceRoot.relativize(path));
            }
            Path relative = sourceRoot.relativize(path);
            Path target = safeTarget(targetRoot, relative.toString());
            if (Files.isDirectory(path)) {
                Files.createDirectories(target);
                continue;
            }
            Files.createDirectories(target.getParent());
            long written = copyBounded(Files.newInputStream(path), target, MAX_ENTRY_BYTES);
            if (written > MAX_ENTRY_BYTES) {
                throw invalid("package file is larger than " + MAX_ENTRY_BYTES + " bytes: " + relative);
            }
            total += written;
            if (total > MAX_UNCOMPRESSED_BYTES) {
                throw invalid("package expands beyond " + MAX_UNCOMPRESSED_BYTES + " bytes");
            }
            digest.update(relative.toString().replace('\\', '/').getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(Files.readAllBytes(path));
        }
        if (entries == 0) {
            throw invalid("package directory is empty");
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Path safeTarget(Path root, String rawName) {
        String name = rawName == null ? "" : rawName.replace('\\', '/');
        if (name.isBlank() || name.startsWith("/") || name.matches("^[A-Za-z]:.*")
                || name.indexOf(':') >= 0) {
            throw invalid("package contains an unsafe path: " + rawName);
        }
        for (String segment : name.split("/")) {
            if ("..".equals(segment)) {
                throw invalid("package path escapes the install root: " + rawName);
            }
        }
        Path target = root.resolve(name).normalize();
        if (!target.startsWith(root)) {
            throw invalid("package path escapes the install root: " + rawName);
        }
        return target;
    }

    private static long copyBounded(InputStream input, Path target, long limit) throws IOException {
        long total = 0;
        byte[] buffer = new byte[16 * 1024];
        try (var output = Files.newOutputStream(target)) {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                total += read;
                if (total > limit) {
                    return total;
                }
                output.write(buffer, 0, read);
            }
        }
        return total;
    }

    public static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicFailed) {
            Files.move(from, to);
        }
    }

    /**
     * Clear the retained partial for a URL package. Explicit admin action only; a successful
     * install removes it as part of extracting the package.
     */
    public void clearDownload(String source, String expectedDigest) throws IOException {
        String key = digestKey(expectedDigest);
        new ResumableDownloader(json, http).clear(new ResumableDownloadRequest(
                URI.create(source.trim()), downloadDirectory(packageRoot()),
                key + ".part", key + ".zip", 0L, MAX_ARCHIVE_BYTES, expectedDigest,
                Duration.ofSeconds(60), candidate -> registry.isAllowedEndpoint(candidate.toString())));
    }

    private Path downloadDirectory(Path base) {
        return base.resolve(DOWNLOAD_DIR).toAbsolutePath().normalize();
    }

    private static String digestKey(String expectedDigest) {
        return expectedDigest == null || expectedDigest.isBlank()
                ? "package" : "package-" + expectedDigest.substring(0, 12).toLowerCase(java.util.Locale.ROOT);
    }

    private static String fileBaseName(String expectedDigest) {
        return digestKey(expectedDigest);
    }

    private static CpApiException mapDownloadFailure(ResumableDownloadException failure) {
        return switch (failure.failureKind()) {
            case RETRYABLE -> new CpApiException(HttpStatus.BAD_GATEWAY,
                    "MCP_PACKAGE_DOWNLOAD_FAILED",
                    "source url download failed and can be resumed: " + failure.code(), failure);
            case RESTART_REQUIRED -> new CpApiException(HttpStatus.BAD_GATEWAY,
                    "MCP_PACKAGE_DOWNLOAD_FAILED",
                    "source url download must restart: " + failure.code(), failure);
            case PERMANENT -> new CpApiException(HttpStatus.BAD_REQUEST,
                    "MCP_PACKAGE_SOURCE_INVALID",
                    "source url is not a valid package source: " + failure.code(), failure);
        };
    }

    public static long directorySize(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).mapToLong(path -> {
                try {
                    return Files.size(path);
                } catch (IOException e) {
                    return 0L;
                }
            }).sum();
        }
    }

    public static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Best-effort cleanup; the install row remains the source of truth.
                }
            });
        } catch (IOException ignored) {
            // Best-effort cleanup.
        }
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = sha256Digest();
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "MCP_PACKAGE_SOURCE_INVALID", detail);
    }

    public record PreparedSource(Path staging, String digest) {}
}
