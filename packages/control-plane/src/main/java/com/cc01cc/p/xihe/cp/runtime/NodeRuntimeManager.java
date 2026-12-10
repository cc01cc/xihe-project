package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Portable Node LTS installed on demand under the XH data directory.
 *
 * <p>The package ships no Node runtime. This manager pins one official LTS archive per host
 * architecture, downloads only after an explicit admin action, verifies the pinned SHA-256, and
 * atomically publishes a directory under the instance data directory
 * ({@code XIHE_DATA_DIR/node/<version>}). It never writes PATH or the registry, and never invokes
 * an installer. A failed download, checksum, extraction or version probe leaves the previous
 * installation untouched and removes all staging residue.</p>
 */
@Service
public class NodeRuntimeManager implements ManagedRuntimeService {

    private static final Logger log = LoggerFactory.getLogger(NodeRuntimeManager.class);
    private static final String STAGING_DIR = ".staging";
    private static final String DOWNLOAD_CACHE_DIR = ".downloads";
    private static final String AUDIT_RESOURCE = "managed_runtime";

    public static final String NODE_RUNTIME_MISSING = "NODE_RUNTIME_MISSING";
    public static final String NODE_RUNTIME_INSTALL_BUSY = "NODE_RUNTIME_INSTALL_BUSY";
    public static final String NODE_RUNTIME_DOWNLOAD_FAILED = "NODE_RUNTIME_DOWNLOAD_FAILED";
    public static final String NODE_RUNTIME_CHECKSUM_MISMATCH = "NODE_RUNTIME_CHECKSUM_MISMATCH";
    public static final String NODE_RUNTIME_ARCHIVE_INVALID = "NODE_RUNTIME_ARCHIVE_INVALID";
    public static final String NODE_RUNTIME_PROBE_FAILED = "NODE_RUNTIME_PROBE_FAILED";
    public static final String NODE_RUNTIME_UNINSTALL_FAILED = "NODE_RUNTIME_UNINSTALL_FAILED";
    public static final String NODE_RUNTIME_COMMAND_UNSUPPORTED =
            "NODE_RUNTIME_COMMAND_UNSUPPORTED";

    private final Path root;
    private final NodeRelease release;
    private final AuditLogger audit;
    private final NodeArchiveInstaller archiveInstaller;
    private final NodeDownloadProxyResolver proxies;
    private final ReentrantLock installLock = new ReentrantLock();
    private volatile OperationProgress progress;

    @Autowired
    public NodeRuntimeManager(
            @Value("${cp.mcp.node.root:}") String rootRaw,
            @Value("${cp.mcp.node.version:24.22.3}") String versionRaw,
            @Value("${cp.mcp.node.mirror-base-url:}") String mirrorBaseRaw,
            @Value("${cp.mcp.node.archive-path:}") String archivePathRaw,
            @Value("${cp.mcp.node.win-x64.sha256:"
                    + "e612af99f626ab415ea225af6bce5c971feb448cb5cae250bb1c3fa50c5f7d9f}")
                    String winX64Sha256,
            @Value("${cp.mcp.node.win-arm64.sha256:"
                    + "b3cc74a295b39d4f273271e96f58c06dd2b35757ca12abec64c7d0598b434f14}")
                    String winArm64Sha256,
            @Value("${cp.mcp.node.win-x64.bytes:37762649}") long winX64Bytes,
            @Value("${cp.mcp.node.win-arm64.bytes:33802073}") long winArm64Bytes,
            AuditLogger audit,
            ObjectMapper json,
            NodeDownloadProxyResolver proxies) {
        this(
                resolveRoot(rootRaw),
                NodeRelease.resolve(versionRaw, mirrorBaseRaw, archivePathRaw,
                        winX64Sha256, winArm64Sha256, winX64Bytes, winArm64Bytes),
                audit,
                json,
                proxies);
    }

    NodeRuntimeManager(Path root, NodeRelease release, AuditLogger audit, ObjectMapper json) {
        this(root, release, audit, json, null);
    }

    private NodeRuntimeManager(
            Path root,
            NodeRelease release,
            AuditLogger audit,
            ObjectMapper json,
            NodeDownloadProxyResolver proxies) {
        this.root = root.toAbsolutePath().normalize();
        this.release = release;
        this.audit = audit;
        this.proxies = proxies;
        this.archiveInstaller = new NodeArchiveInstaller(release, json);
    }

    @Override
    public String kind() {
        return "node";
    }

    @Override
    public RuntimeStatus status() {
        Path installDir = installDir();
        Path executable = installDir.resolve(release.executableName());
        OperationProgress active = progress;
        if (active != null && !STATE_FAILED.equals(active.state())) {
            return status(active.state(), installDir, executable, active.downloadedBytes(),
                    null, active.errorCode(), active.errorDetail());
        }
        if (!Files.isDirectory(installDir)) {
            return status(STATE_NOT_INSTALLED, installDir, executable,
                    active == null ? 0L : active.downloadedBytes(),
                    null,
                    active == null ? NODE_RUNTIME_MISSING : active.errorCode(),
                    active == null
                            ? "Node LTS is not installed; install it explicitly from the MCP runtime panel."
                            : active.errorDetail());
        }
        NodeArchiveInstaller.InstallMarker marker = archiveInstaller.readMarker(installDir);
        if (marker == null) {
            return status(STATE_INVALID, installDir, executable, 0L, null,
                    NODE_RUNTIME_PROBE_FAILED,
                    "The managed Node directory has no readable install marker.");
        }
        if (!release.version().equals(marker.version())
                || !release.platform().equals(marker.platform())) {
            return status(STATE_INVALID, installDir, executable, 0L, marker.version(),
                    NODE_RUNTIME_PROBE_FAILED,
                    "The managed Node install marker does not match the pinned release.");
        }
        if (!Files.isRegularFile(executable)) {
            return status(STATE_INVALID, installDir, executable, 0L, null,
                    NODE_RUNTIME_PROBE_FAILED, "The managed Node executable is missing.");
        }
        String probed;
        try {
            probed = archiveInstaller.probeVersion(executable);
        } catch (CpApiException error) {
            return status(STATE_INVALID, installDir, executable, 0L, marker.version(),
                    error.getCode(), error.getMessage());
        }
        if (!("v" + release.version()).equals(probed)) {
            return status(STATE_INVALID, installDir, executable, 0L, probed,
                    NODE_RUNTIME_PROBE_FAILED,
                    "The managed executable reported " + probed + ", expected v"
                            + release.version());
        }
        return status(STATE_INSTALLED, installDir, executable, release.archiveBytes(),
                probed, null, null);
    }

    @Override
    public RuntimeStatus install(String actorUserId) {
        if (!installLock.tryLock()) {
            throw new CpApiException(HttpStatus.CONFLICT, NODE_RUNTIME_INSTALL_BUSY,
                    "Another Node runtime installation is already running.");
        }
        Path staging = root.resolve(STAGING_DIR)
                .resolve("install-" + UUID.randomUUID())
                .toAbsolutePath()
                .normalize();
        Path backup = null;
        boolean backupCreated = false;
        boolean payloadMoved = false;
        boolean published = false;
        try {
            Files.createDirectories(staging);
            progress = new OperationProgress(STATE_DOWNLOADING, 0L, release.archiveBytes(),
                    null, null);
            NodeDownloadProxyResolver.Decision proxy = proxies == null
                    ? new NodeDownloadProxyResolver.Decision(
                            NodeDownloadProxyResolver.SOURCE_ENVIRONMENT,
                            NodeDownloadProxyResolver.Kind.SYSTEM, "system", null,
                            null, null, 0, null, null, List.of())
                    : proxies.resolve();
            com.cc01cc.p.xihe.cp.proxy.SystemProxyResolver systemProxies = proxies == null
                    ? com.cc01cc.p.xihe.cp.proxy.SystemProxyResolver.fromEnvironment()
                    : proxies.systemProxies();
            Path archive = archiveInstaller.downloadResumable(
                    root.resolve(DOWNLOAD_CACHE_DIR),
                    NodeHttpSupport.newHttpClient(proxy, systemProxies),
                    (state, downloaded, total) ->
                            progress = new OperationProgress(state, downloaded, total, null, null));
            progress = new OperationProgress(STATE_VERIFYING, release.archiveBytes(),
                    release.archiveBytes(), null, null);
            progress = new OperationProgress(STATE_INSTALLING, release.archiveBytes(),
                    release.archiveBytes(), null, null);
            Path payload = archiveInstaller.extractValidated(archive, staging);
            Files.createDirectories(root);
            Path target = installDir();
            if (Files.exists(target)) {
                backup = staging.resolve("previous");
                NodeFileOps.move(target, backup);
                backupCreated = true;
            }
            NodeFileOps.move(payload, target);
            payloadMoved = true;
            archiveInstaller.writeMarker(target);
            progress = null;
            RuntimeStatus installed = status();
            if (!STATE_INSTALLED.equals(installed.state())) {
                throw new CpApiException(HttpStatus.BAD_GATEWAY, NODE_RUNTIME_PROBE_FAILED,
                        installed.errorDetail() == null
                                ? "The managed Node runtime did not pass its post-install probe."
                                : installed.errorDetail());
            }
            published = true;
            try {
                audit.recordInstanceDurableChange(actorUserId, "runtime_installed",
                        AUDIT_RESOURCE, kind(),
                        "version=" + release.version() + " platform=" + release.platform()
                                + " source=" + release.sourceKind()
                                + " proxySource=" + proxy.source()
                                + " proxyKey=" + proxy.proxyKey()
                                + " archiveSha256=" + release.archiveSha256()
                                + " bytes=" + installed.installedBytes());
            } catch (RuntimeException auditFailure) {
                log.warn("Managed Node installed but audit write failed errorType={}",
                        auditFailure.getClass().getSimpleName());
            }
            log.info("Managed Node installed version={} platform={} bytes={}",
                    release.version(), release.platform(), installed.installedBytes());
            return installed;
        } catch (CpApiException error) {
            progress = new OperationProgress(STATE_FAILED,
                    currentDownloaded(downloadCache().resolve(
                            archiveInstaller.downloadRequest(downloadCache()).partialFileName())),
                    release.archiveBytes(), error.getCode(), error.getMessage());
            restoreFailedInstall(backup, backupCreated, payloadMoved, published);
            throw error;
        } catch (Exception error) {
            progress = new OperationProgress(STATE_FAILED,
                    currentDownloaded(downloadCache().resolve(
                            archiveInstaller.downloadRequest(downloadCache()).partialFileName())),
                    release.archiveBytes(), NODE_RUNTIME_DOWNLOAD_FAILED,
                    "Node runtime installation failed.");
            restoreFailedInstall(backup, backupCreated, payloadMoved, published);
            log.warn("Managed Node installation failed version={} platform={} errorType={}",
                    release.version(), release.platform(), error.getClass().getSimpleName());
            throw new CpApiException(HttpStatus.BAD_GATEWAY, NODE_RUNTIME_DOWNLOAD_FAILED,
                    "Node runtime installation failed.", error);
        } finally {
            NodeFileOps.deleteTree(staging);
            installLock.unlock();
        }
    }

    @Override
    public RuntimeStatus uninstall(String actorUserId) {
        if (!installLock.tryLock()) {
            throw new CpApiException(HttpStatus.CONFLICT, NODE_RUNTIME_INSTALL_BUSY,
                    "The Node runtime is being installed and cannot be removed.");
        }
        try {
            Path target = installDir();
            if (!Files.exists(target)) {
                progress = null;
                return status();
            }
            try {
                NodeFileOps.deleteTreeStrict(target);
            } catch (IOException error) {
                throw new CpApiException(HttpStatus.CONFLICT, NODE_RUNTIME_UNINSTALL_FAILED,
                        "The managed Node directory could not be removed; stop processes that "
                                + "still use it and retry.", error);
            }
            progress = null;
            try {
                audit.recordInstanceDurableChange(actorUserId, "runtime_uninstalled",
                        AUDIT_RESOURCE, kind(), "version=" + release.version());
            } catch (RuntimeException auditFailure) {
                log.warn("Managed Node removed but audit write failed errorType={}",
                        auditFailure.getClass().getSimpleName());
            }
            log.info("Managed Node uninstalled version={} platform={}",
                    release.version(), release.platform());
            return status();
        } finally {
            installLock.unlock();
        }
    }

    @Override
    public ResolvedCommand resolve(String command, List<String> arguments) {
        RuntimeStatus current = status();
        if (!STATE_INSTALLED.equals(current.state())) {
            throw new CpApiException(HttpStatus.CONFLICT, NODE_RUNTIME_MISSING,
                    "The MCP package requires the XH-managed Node runtime. Install Node "
                            + "v" + release.version() + " before binding it.");
        }
        String logical = commandName(command);
        List<String> args = arguments == null ? List.of() : List.copyOf(arguments);
        return switch (logical) {
            case "node" -> new ResolvedCommand(current.executablePath(), args);
            case "npx" -> new ResolvedCommand(current.executablePath(),
                    withPrefix(npmCli("npx-cli.js"), args));
            case "npm" -> new ResolvedCommand(current.executablePath(),
                    withPrefix(npmCli("npm-cli.js"), args));
            default -> throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                    NODE_RUNTIME_COMMAND_UNSUPPORTED,
                    "Node-managed MCP packages must use node, npx or npm, not " + command + ".");
        };
    }

    /**
     * Environment for a local plugin runner. The PATH starts with the managed runtime and contains
     * only the operating-system directories needed by child scripts; it never inherits a system
     * Node installation.
     */
    @Override
    public Map<String, String> environment() {
        RuntimeStatus current = status();
        if (!STATE_INSTALLED.equals(current.state())) {
            throw new CpApiException(HttpStatus.CONFLICT, NODE_RUNTIME_MISSING,
                    "The XH-managed Node runtime is not installed.");
        }
        List<String> path = new ArrayList<>();
        path.add(installDir().toString());
        addIfPresent(path, System.getenv("SYSTEMROOT"));
        addIfPresent(path, System.getenv("WINDIR"));
        addIfPresent(path, child(System.getenv("WINDIR"), "System32"));
        addIfPresent(path, child(System.getenv("WINDIR"), "System32", "WindowsPowerShell",
                "v1.0"));
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", String.join(java.io.File.pathSeparator, path));
        env.put("NODE_HOME", installDir().toString());
        env.put("NODE_EXE", current.executablePath());
        env.put("NPM_CONFIG_CACHE", root.resolve(".npm-cache").toString());
        env.put("NPM_CONFIG_PREFIX", root.resolve(".npm-global").toString());
        env.put("NPM_CONFIG_UPDATE_NOTIFIER", "false");
        return Map.copyOf(env);
    }

    private RuntimeStatus status(
            String state,
            Path installDir,
            Path executable,
            long downloadedBytes,
            String probedVersion,
            String errorCode,
            String errorDetail) {
        ResumableDownloader.DownloadState download = downloadState();
        return new RuntimeStatus(
                kind(),
                release.version(),
                release.platform(),
                state,
                installDir.toString(),
                Files.isRegularFile(executable) ? executable.toString() : null,
                release.sourceKind(),
                release.sourceDisplay(),
                release.archiveBytes(),
                Math.max(0L, Math.min(
                        Math.max(downloadedBytes, download.partialBytes()),
                        release.archiveBytes())),
                NodeFileOps.directorySize(installDir),
                probedVersion,
                true,
                errorCode,
                errorDetail,
                download.resumable(),
                download.partialBytes(),
                download.lastAttemptAt(),
                Instant.now());
    }

    private ResumableDownloader.DownloadState downloadState() {
        try {
            return archiveInstaller.downloadState(downloadCache());
        } catch (RuntimeException ignored) {
            return new ResumableDownloader.DownloadState(
                    false, false, 0L, release.archiveBytes(), null, null);
        }
    }

    private void restoreFailedInstall(
            Path backup, boolean backupCreated, boolean payloadMoved, boolean published) {
        Path target = installDir();
        try {
            if (published) {
                return;
            }
            if (payloadMoved && Files.exists(target)) {
                NodeFileOps.deleteTreeStrict(target);
            }
            if (backupCreated && backup != null && Files.exists(backup)) {
                NodeFileOps.move(backup, target);
            }
        } catch (Exception restoreError) {
            log.error("Managed Node rollback failed; previous install may need manual repair");
        }
    }

    private static long currentDownloaded(Path archive) {
        if (archive == null) {
            return 0L;
        }
        try {
            return Files.size(archive);
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private Path installDir() {
        return root.resolve(release.version()).normalize();
    }

    private Path downloadCache() {
        return root.resolve(DOWNLOAD_CACHE_DIR).normalize();
    }

    private Path npmCli(String name) {
        return installDir().resolve("node_modules").resolve("npm").resolve("bin").resolve(name);
    }

    private static List<String> withPrefix(Path prefix, List<String> args) {
        List<String> all = new ArrayList<>(args.size() + 1);
        all.add(prefix.toString());
        all.addAll(args);
        return List.copyOf(all);
    }

    private static String commandName(String command) {
        if (command == null || command.isBlank()) {
            return "";
        }
        Path name = Path.of(command.replace('\\', '/')).getFileName();
        String normalized = name == null ? command : name.toString();
        normalized = normalized.toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".exe") || normalized.endsWith(".cmd")) {
            normalized = normalized.substring(0, normalized.lastIndexOf('.'));
        }
        return normalized;
    }

    private static void addIfPresent(List<String> path, String value) {
        if (value != null && !value.isBlank() && !path.contains(value)) {
            path.add(value);
        }
    }

    private static String child(String base, String... parts) {
        if (base == null || base.isBlank()) {
            return null;
        }
        Path result = Path.of(base);
        for (String part : parts) {
            result = result.resolve(part);
        }
        return result.toString();
    }

    private static Path resolveRoot(String raw) {
        if (raw != null && !raw.isBlank()) {
            return Path.of(raw.trim());
        }
        String dataDir = System.getenv("XIHE_DATA_DIR");
        if (dataDir != null && !dataDir.isBlank()) {
            return Path.of(dataDir.trim(), "node");
        }
        String base = Optional.ofNullable(System.getenv("LOCALAPPDATA"))
                .filter(value -> !value.isBlank())
                .orElseGet(() -> System.getProperty("user.home", "."));
        return Path.of(base, "Xihe", "instances", "default", "data", "node");
    }

    private record OperationProgress(
            String state,
            long downloadedBytes,
            long totalBytes,
            String errorCode,
            String errorDetail) {}
}
