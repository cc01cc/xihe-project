package com.cc01cc.p.xihe.cp.mcp;

import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.InstanceMcpServerView;
import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.UpsertRequest;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.runtime.NodeRuntimeManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * task-1676: installable MCP server packages.
 *
 * <p>An install fetches a zip (url) or copies a directory, verifies a SHA-256 digest, validates
 * {@code mcp-manifest.json}, and extracts it under {@code cp.mcp.package-root}. The registry row
 * only stores the relative install path and package identity, so the database never carries a
 * host-specific absolute path.</p>
 *
 * <p>v1 intentionally supports SHA-256 only. The card also names signatures; unsigned packages
 * are accepted when the digest is pinned, and a future signing key would be an additive field.
 * stdio env is rejected by {@link McpPackageManifest} before it can reach an instance row.</p>
 */
@Service
public class McpPackageInstallerService {

    private static final Logger logger = LoggerFactory.getLogger(McpPackageInstallerService.class);
    private static final int MAX_MANIFEST_BYTES = 1024 * 1024;
    private static final String AUDIT_RESOURCE = "mcp_package";

    private final McpPackageRepository packages;
    private final InstanceMcpServerRepository servers;
    private final InstanceMcpRegistryService registry;
    private final McpPackageSourceService sources;
    private final NodeRuntimeManager runtimes;
    private final AuditLogger audit;
    private final ObjectMapper json;
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    /** Direct-construction seam; Spring uses the autowired constructor below. */
    McpPackageInstallerService(McpPackageRepository packages, InstanceMcpServerRepository servers,
            InstanceMcpRegistryService registry, McpPackageSourceService sources,
            AuditLogger audit, ObjectMapper json) {
        this(packages, servers, registry, sources, null, audit, json);
    }

    @Autowired
    public McpPackageInstallerService(
            McpPackageRepository packages,
            InstanceMcpServerRepository servers,
            InstanceMcpRegistryService registry,
            McpPackageSourceService sources,
            NodeRuntimeManager runtimes,
            AuditLogger audit,
            ObjectMapper json) {
        this.packages = packages;
        this.servers = servers;
        this.registry = registry;
        this.sources = sources;
        this.runtimes = runtimes;
        this.audit = audit;
        this.json = json;
    }

    public List<PackageView> list() {
        List<McpPackage> rows = packages.findAllByOrderByPackageIdAscInstalledAtDesc();
        Map<String, String> currentVersion = new LinkedHashMap<>();
        for (McpPackage row : rows) {
            currentVersion.putIfAbsent(row.getPackageId(), row.getVersion());
        }
        return rows.stream()
                .map(row -> toView(row, currentVersion.get(row.getPackageId())))
                .toList();
    }

    public long totalBytes() {
        return packages.findAll().stream().mapToLong(McpPackage::getSizeBytes).sum();
    }

    public PackageView install(String actorUserId, InstallRequest request) {
        if (request == null) {
            throw invalid("request body is required");
        }
        String sourceKind = normalizeSourceKind(request.sourceType());
        String source = requireSource(request.source());
        String expectedDigest = normalizeDigest(request.sha256());
        ReentrantLock lock = lockFor(source);
        lock.lock();
        try {
            McpPackageSourceService.PreparedSource prepared =
                    sources.prepare(sourceKind, source, expectedDigest);
            try {
                McpPackageManifest manifest = readManifest(prepared.staging());
                if (request.expectedId() != null && !request.expectedId().isBlank()
                        && !manifest.id().equals(request.expectedId().trim())) {
                    throw invalid("manifest id " + manifest.id() + " does not match expectedId "
                            + request.expectedId().trim());
                }
                Optional<McpPackage> existingVersion =
                        packages.findByPackageIdAndVersion(manifest.id(), manifest.version());
                if (existingVersion.isPresent()) {
                    McpPackage row = existingVersion.get();
                    if (!row.getDigest().equals(prepared.digest())) {
                        throw conflict("MCP_PACKAGE_CONFLICT",
                                "package " + manifest.id() + "@" + manifest.version()
                                        + " is already installed with a different digest");
                    }
                    McpPackageSourceService.deleteTree(prepared.staging());
                    return toView(row, row.getVersion());
                }
                packages.findByPackageIdAndDigest(manifest.id(), prepared.digest()).ifPresent(row -> {
                    throw conflict("MCP_PACKAGE_CONFLICT",
                            "package " + manifest.id() + " already has digest " + row.getDigest());
                });
                Path installDir = installDirectory(manifest.id(), manifest.version());
                if (Files.exists(installDir)) {
                    throw conflict("MCP_PACKAGE_CONFLICT",
                            "install directory already exists: " + installDir);
                }
                Files.createDirectories(installDir.getParent());
                McpPackageSourceService.move(prepared.staging(), installDir);
                long size = McpPackageSourceService.directorySize(installDir);
                String relativePath = manifest.id() + "/" + manifest.version();
                McpPackage row = new McpPackage(manifest.id(), manifest.version(), prepared.digest(),
                        sourceKind, source, relativePath, json.valueToTree(manifest), size);
                packages.save(row);
                audit.recordDurableChange(actorUserId, null, "mcp_package_installed",
                        AUDIT_RESOURCE, manifest.id(),
                        "version=" + manifest.version() + " digest=" + prepared.digest()
                                + " source=" + sourceKind + " bytes=" + size);
                logger.info("MCP package installed id={} version={} bytes={}",
                        manifest.id(), manifest.version(), size);
                return toView(row, row.getVersion());
            } finally {
                McpPackageSourceService.deleteTree(prepared.staging());
            }
        } catch (CpApiException e) {
            throw e;
        } catch (Exception e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "MCP_PACKAGE_INSTALL_FAILED", "MCP package install failed", e);
        } finally {
            lock.unlock();
        }
    }

    public InstallResult installAndBind(String actorUserId, InstallRequest request, String serverName) {
        PackageView installed = install(actorUserId, request);
        InstanceMcpServerView server =
                bind(actorUserId, installed.id(), serverName);
        return new InstallResult(installed, server);
    }

    public InstanceMcpServerView bind(
            String actorUserId, String packageId, String serverName) {
        List<McpPackage> versions = versions(packageId);
        McpPackage current = versions.get(0);
        McpPackageManifest manifest = manifestOf(current);
        ResolvedCommand resolved = resolve(manifest, installDirectory(current));
        String name = serverName == null || serverName.isBlank() ? manifest.id() : serverName.trim();
        Optional<InstanceMcpServer> existing = servers.findByName(name);
        UpsertRequest upsert =
                new UpsertRequest(
                        name,
                        InstanceMcpServer.TRANSPORT_STDIO,
                        null,
                        resolved.command(),
                        resolved.args(),
                        resolved.cwd(),
                        true,
                        manifest.toolAllowlist(),
                        null,
                        null,
                        manifest.id(),
                        manifest.version(),
                        current.getDigest(),
                        null);
        InstanceMcpServerView view;
        if (existing.isPresent()) {
            InstanceMcpServer row = existing.get();
            if (row.getPackageId() != null && !row.getPackageId().equals(manifest.id())) {
                throw conflict("MCP_PACKAGE_BIND_CONFLICT",
                        "server " + name + " is already bound to package " + row.getPackageId());
            }
            view = registry.update(actorUserId, name, upsert);
        } else {
            view = registry.create(actorUserId, upsert);
        }
        audit.recordDurableChange(actorUserId, null, "mcp_package_bound",
                AUDIT_RESOURCE, manifest.id(),
                "server=" + name + " version=" + manifest.version());
        return view;
    }

    public PackageView rollback(String actorUserId, String packageId) {
        List<McpPackage> versions = versions(packageId);
        if (versions.size() < 2) {
            throw conflict("MCP_PACKAGE_NO_ROLLBACK",
                    "package " + packageId + " has no previous version to roll back to");
        }
        McpPackage current = versions.get(0);
        McpPackage previous = versions.get(1);
        McpPackageManifest previousManifest = manifestOf(previous);
        ResolvedCommand resolved = resolve(previousManifest, installDirectory(previous));
        List<InstanceMcpServer> bound = servers.findAllByOrderByNameAsc().stream()
                .filter(row -> packageId.equals(row.getPackageId()))
                .toList();
        for (InstanceMcpServer row : bound) {
            UpsertRequest upsert =
                    new UpsertRequest(
                            row.getName(),
                            InstanceMcpServer.TRANSPORT_STDIO,
                            null,
                            resolved.command(),
                            resolved.args(),
                            resolved.cwd(),
                            row.isEnabled(),
                            previousManifest.toolAllowlist(),
                            row.getCredentialId() == null ? null : row.getCredentialId().toString(),
                            row.getCredentialScope(),
                            packageId,
                            previous.getVersion(),
                            previous.getDigest(),
                            row.getCatalogId());
            registry.update(actorUserId, row.getName(), upsert);
        }
        audit.recordDurableChange(actorUserId, null, "mcp_package_rolled_back",
                AUDIT_RESOURCE, packageId,
                "from=" + current.getVersion() + " to=" + previous.getVersion()
                        + " servers=" + bound.size());
        return toView(previous, previous.getVersion());
    }

    public void uninstall(String actorUserId, String packageId) {
        List<McpPackage> versions = versions(packageId);
        long bound = servers.findAllByOrderByNameAsc().stream()
                .filter(row -> packageId.equals(row.getPackageId()))
                .count();
        if (bound > 0) {
            throw conflict("MCP_PACKAGE_UNINSTALL_BLOCKED",
                    "package " + packageId + " is still bound to " + bound
                            + " instance server(s); delete those server entries first");
        }
        for (McpPackage row : versions) {
            McpPackageSourceService.deleteTree(installDirectory(row));
            packages.delete(row);
        }
        audit.recordDurableChange(actorUserId, null, "mcp_package_uninstalled",
                AUDIT_RESOURCE, packageId, "versions=" + versions.size());
    }

    private McpPackageManifest readManifest(Path staging) throws IOException {
        Path manifestPath = staging.resolve(McpPackageManifest.FILE_NAME);
        if (!Files.isRegularFile(manifestPath)) {
            throw McpPackageManifest.invalid("package has no " + McpPackageManifest.FILE_NAME);
        }
        if (Files.size(manifestPath) > MAX_MANIFEST_BYTES) {
            throw McpPackageManifest.invalid("manifest is larger than " + MAX_MANIFEST_BYTES + " bytes");
        }
        return McpPackageManifest.parse(Files.readAllBytes(manifestPath));
    }

    private List<McpPackage> versions(String packageId) {
        List<McpPackage> versions = packages.findByPackageIdOrderByInstalledAtDesc(packageId);
        if (versions.isEmpty()) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "MCP_PACKAGE_NOT_FOUND",
                    "MCP package is not installed: " + packageId);
        }
        return versions;
    }

    private McpPackageManifest manifestOf(McpPackage row) {
        try {
            return json.treeToValue(row.getManifest(), McpPackageManifest.class);
        } catch (Exception e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "MCP_PACKAGE_MANIFEST_INVALID",
                    "stored manifest is not readable for package " + row.getPackageId(), e);
        }
    }

    private ResolvedCommand resolve(McpPackageManifest manifest, Path installDir) {
        Path cwd = installDir.resolve(manifest.workingDirectory()).normalize();
        if (!cwd.startsWith(installDir)) {
            throw invalid("server.cwd escapes the package directory");
        }
        String program = manifest.server().command();
        List<String> declaredArgs = manifest.argv();
        List<String> runtimePrefix = List.of();
        if (manifest.runtime() != null && manifest.runtime().kind() != null
                && !manifest.runtime().kind().isBlank()) {
            if (!"node".equalsIgnoreCase(manifest.runtime().kind())) {
                throw invalid("unsupported MCP package runtime: " + manifest.runtime().kind());
            }
            requireMinimumNodeVersion(manifest.runtime().minVersion());
            if (runtimes != null) {
                NodeRuntimeManager.ResolvedCommand managed =
                        runtimes.resolve(program, declaredArgs);
                program = managed.command();
                List<String> runtimeArgs = managed.arguments();
                int prefixCount = Math.max(0, runtimeArgs.size() - declaredArgs.size());
                runtimePrefix = runtimeArgs.subList(0, prefixCount);
                declaredArgs = runtimeArgs.subList(prefixCount, runtimeArgs.size());
            }
        }
        if (isRelativePath(program)) {
            Path resolvedProgram = cwd.resolve(program).normalize();
            requireInside(installDir, resolvedProgram, "server.command");
            program = resolvedProgram.toString();
        }
        List<String> args = new ArrayList<>();
        args.addAll(runtimePrefix);
        for (String arg : declaredArgs) {
            Path candidate = cwd.resolve(arg).normalize();
            if ((isRelativePath(arg) || pathLike(arg)) && !candidate.startsWith(installDir)) {
                throw invalid("server.args escapes the package directory: " + arg);
            }
            if (isRelativePath(arg) || (!arg.startsWith("-") && Files.exists(candidate))) {
                args.add(candidate.toString());
                continue;
            }
            args.add(arg);
        }
        return new ResolvedCommand(program, args, cwd.toString());
    }

    private void requireMinimumNodeVersion(String minVersion) {
        if (minVersion == null || minVersion.isBlank()) {
            return;
        }
        String installed = runtimes == null ? "" : runtimes.status().version();
        if (installed.isBlank()) {
            return;
        }
        if (compareVersions(installed, minVersion) < 0) {
            throw invalid("MCP package requires Node " + minVersion + "+, managed version is "
                    + installed);
        }
    }

    private static int compareVersions(String left, String right) {
        String[] a = left.split("[.-]");
        String[] b = right.split("[.-]");
        int length = Math.max(a.length, b.length);
        for (int index = 0; index < length; index++) {
            int av = index < a.length ? numericPart(a[index]) : 0;
            int bv = index < b.length ? numericPart(b[index]) : 0;
            if (av != bv) {
                return Integer.compare(av, bv);
            }
        }
        return 0;
    }

    private static int numericPart(String value) {
        int end = 0;
        while (end < value.length() && Character.isDigit(value.charAt(end))) {
            end++;
        }
        return end == 0 ? 0 : Integer.parseInt(value.substring(0, end));
    }

    private static boolean isRelativePath(String value) {
        if (value == null) {
            return false;
        }
        String normalized = value.replace('\\', '/');
        return normalized.startsWith("./") || normalized.startsWith("../");
    }

    private static boolean pathLike(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String normalized = value.replace('\\', '/');
        return normalized.contains("/") || normalized.startsWith(".");
    }

    private static void requireInside(Path root, Path candidate, String field) {
        if (!candidate.startsWith(root)) {
            throw invalid(field + " escapes the package directory");
        }
    }

    private Path packageRoot() {
        return sources.packageRoot();
    }

    private Path installDirectory(String packageId, String version) {
        return packageRoot().resolve(packageId).resolve(version).normalize();
    }

    private Path installDirectory(McpPackage row) {
        Path root = packageRoot();
        Path path = root.resolve(row.getInstallPath()).normalize();
        if (!path.startsWith(root)) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "MCP_PACKAGE_INSTALL_FAILED", "stored install path escapes the package root");
        }
        return path;
    }

    private static String normalizeSourceKind(String raw) {
        String kind = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!"url".equals(kind) && !"directory".equals(kind)) {
            throw invalid("sourceType must be 'url' or 'directory'");
        }
        return kind;
    }

    private static String requireSource(String raw) {
        String source = raw == null ? "" : raw.trim();
        if (source.isEmpty()) {
            throw invalid("source is required");
        }
        if (source.length() > 1024) {
            throw invalid("source is too long");
        }
        return source;
    }

    private static String normalizeDigest(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String digest = raw.trim().toLowerCase(Locale.ROOT);
        if (!digest.matches("[0-9a-f]{64}")) {
            throw invalid("sha256 must be a 64-character hex digest");
        }
        return digest;
    }

    private ReentrantLock lockFor(String key) {
        return locks.computeIfAbsent(key, ignored -> new ReentrantLock());
    }

    private PackageView toView(McpPackage row, String currentVersion) {
        return new PackageView(
                row.getPackageId(),
                row.getManifest().path("name").asText(row.getPackageId()),
                row.getVersion(),
                row.getDigest(),
                row.getSourceKind(),
                row.getSourceRef(),
                row.getInstallPath(),
                row.getSizeBytes(),
                row.getVersion().equals(currentVersion),
                currentVersion,
                manifestOf(row),
                row.getInstalledAt());
    }

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "MCP_PACKAGE_SOURCE_INVALID", detail);
    }

    private static CpApiException conflict(String code, String detail) {
        return new CpApiException(HttpStatus.CONFLICT, code, detail);
    }

    private record ResolvedCommand(String command, List<String> args, String cwd) {}

    public record InstallRequest(String sourceType, String source, String sha256, String expectedId) {}

    public record PackageView(
            String id,
            String name,
            String version,
            String digest,
            String sourceKind,
            String sourceRef,
            String installPath,
            long sizeBytes,
            boolean current,
            String currentVersion,
            McpPackageManifest manifest,
            Instant installedAt) {}

    public record InstallResult(
            PackageView packageView,
            InstanceMcpServerView server) {}
}
