package com.cc01cc.p.xihe.cp.mcp;

import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.InstanceMcpServerView;
import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.UpsertRequest;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.runtime.NodeRuntimeManager;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * task-1677: the curated MCP catalog.
 *
 * <p>The catalog is metadata only. A ready remote entry becomes an instance registry row; stdio
 * entries are surfaced now but installed by the runtime manager (task-1679). Secrets never appear
 * in the catalog file and are never accepted by this service.</p>
 */
@Service
public class McpCatalogService {

    private static final Logger logger = LoggerFactory.getLogger(McpCatalogService.class);
    private static final Set<String> FORBIDDEN_IDS = Set.of("filesystem", "git", "fetch", "memory");
    private static final Set<String> TRANSPORTS = Set.of("http", "sse", "stdio");
    private static final Set<String> RISKS = Set.of("low", "medium", "high");
    private static final Set<String> SIDE_EFFECTS = Set.of("read", "write", "browser", "database");
    private static final Set<String> AVAILABILITY =
            Set.of("ready", "runtime_required", "oauth_required", "phase2");
    private static final String BROWSER_NOT_INSTALLED = "BROWSER_NOT_INSTALLED";

    private final InstanceMcpRegistryService registry;
    private final AuditLogger audit;
    private final ObjectMapper json;
    private final NodeRuntimeManager runtimes;
    private final McpCatalogStartupVerifier startupVerifier;
    private final String catalogPathValue;

    public McpCatalogService(
            InstanceMcpRegistryService registry,
            AuditLogger audit,
            ObjectMapper json,
            @Value("${cp.mcp.catalog-path:}") String catalogPath) {
        this(registry, audit, json, null, null, catalogPath);
    }

    @Autowired
    public McpCatalogService(
            InstanceMcpRegistryService registry,
            AuditLogger audit,
            ObjectMapper json,
            NodeRuntimeManager runtimes,
            McpCatalogStartupVerifier startupVerifier,
            @Value("${cp.mcp.catalog-path:}") String catalogPath) {
        this.registry = registry;
        this.audit = audit;
        this.json = json;
        this.runtimes = runtimes;
        this.startupVerifier = startupVerifier;
        this.catalogPathValue = catalogPath;
    }

    public CatalogView catalog() {
        CatalogFile file = load();
        return new CatalogView(file.version(), file.updatedAt(), file.entries(), file.entries().size());
    }

    public AddResult add(String actorUserId, String catalogId, AddRequest request) {
        CatalogEntry entry = load().entries().stream()
                .filter(candidate -> candidate.id().equals(catalogId))
                .findFirst()
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "MCP_CATALOG_ENTRY_NOT_FOUND", "No MCP catalog entry with id " + catalogId));
        if (!"ready".equals(entry.availability())
                && !"oauth_required".equals(entry.availability())
                && !"runtime_required".equals(entry.availability())) {
            throw new CpApiException(HttpStatus.CONFLICT, "MCP_CATALOG_UNAVAILABLE",
                    "catalog entry " + entry.id() + " is " + entry.availability()
                            + " and cannot be added from this build");
        }
        String command = null;
        List<String> args = null;
        if ("stdio".equals(entry.transport())) {
            command = entry.command();
            args = entry.args() == null ? List.of() : List.copyOf(entry.args());
            if (entry.runtime() != null && "node".equalsIgnoreCase(entry.runtime().kind())) {
                if (runtimes == null) {
                    throw new CpApiException(HttpStatus.CONFLICT,
                            NodeRuntimeManager.NODE_RUNTIME_MISSING,
                            "The MCP catalog entry " + entry.id()
                                    + " requires the XH-managed Node runtime. Install Node from "
                                    + "Settings > Instance > MCP before adding it.");
                }
                NodeRuntimeManager.ResolvedCommand resolved = runtimes.resolve(command, args);
                command = resolved.command();
                args = resolved.arguments();
            }
            args = browserArguments(entry, args);
        }
        boolean credentialRequired = entry.credential() != null && entry.credential().required();
        boolean enabled = request != null && request.enabled() != null
                ? request.enabled() : entry.defaultEnabled();
        if (credentialRequired && enabled) {
            throw new CpApiException(HttpStatus.CONFLICT, "MCP_CREDENTIAL_REQUIRED",
                    "catalog entry " + entry.id() + " requires a credential before it can be enabled");
        }
        String name = request == null || request.name() == null || request.name().isBlank()
                ? entry.id() : request.name().trim();
        String workspaceId = null;
        if (requiresStartupProbe(entry) && enabled) {
            if (startupVerifier == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
                throw new CpApiException(HttpStatus.CONFLICT, "MCP_STARTUP_UNAVAILABLE",
                        "The MCP startup verifier or a valid server name is required.");
            }
            workspaceId = startupVerifier.workspaceFor(actorUserId);
        }
        UpsertRequest upsert = new UpsertRequest(
                name,
                entry.transport(),
                entry.url(),
                command,
                args,
                null,
                enabled,
                entry.toolAllowlist(),
                null,
                null,
                null,
                null,
                null,
                entry.id());
        InstanceMcpServerView server = registry.create(actorUserId, upsert);
        if (workspaceId != null) {
            try {
                startupVerifier.verify(workspaceId, name,
                        requiresToolProbe(entry) ? entry.id() : null);
            } catch (RuntimeException error) {
                boolean stopped = false;
                try {
                    stopped = startupVerifier.stop(workspaceId, name);
                } catch (RuntimeException stopError) {
                    logger.warn("MCP startup rollback could not stop {}: {}", name,
                            stopError.getClass().getSimpleName());
                }
                boolean removed = false;
                try {
                    registry.delete(actorUserId, name);
                    removed = true;
                    startupVerifier.refreshProjection(workspaceId);
                } catch (RuntimeException cleanupError) {
                    logger.warn("MCP catalog rollback failed for {}: {}", name,
                            cleanupError.getClass().getSimpleName());
                }
                throw new CpApiException(HttpStatus.BAD_GATEWAY, "MCP_STARTUP_FAILED",
                        "Startup verification failed; process stop requested=" + stopped
                                + ", registration cleanup=" + removed + ".", error);
            }
        }
        audit.recordInstanceDurableChange(actorUserId, "mcp_catalog_entry_added",
                "mcp_catalog", entry.id(),
                "server=" + name + " transport=" + entry.transport()
                        + " enabled=" + enabled + " credentialRequired=" + credentialRequired);
        return new AddResult(server, credentialRequired, entry.availability());
    }

    private CatalogFile load() {
        Path path = resolvePath();
        try {
            byte[] bytes;
            if (path != null) {
                bytes = Files.readAllBytes(path);
            } else {
                ClassPathResource resource = new ClassPathResource("mcp-catalog.json");
                if (!resource.exists()) {
                    throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                            "MCP_CATALOG_UNAVAILABLE",
                            "cp.mcp.catalog-path is not configured and no config/mcp-catalog.json exists");
                }
                try (InputStream input = resource.getInputStream()) {
                    bytes = input.readAllBytes();
                }
            }
            CatalogFile file = json.readValue(bytes, CatalogFile.class);
            validate(file);
            return file;
        } catch (CpApiException e) {
            throw e;
        } catch (Exception e) {
            logger.warn("MCP catalog load failed: {}", e.getMessage());
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "MCP_CATALOG_INVALID", "MCP catalog could not be read", e);
        }
    }

    private Path resolvePath() {
        if (catalogPathValue != null && !catalogPathValue.isBlank()) {
            return Path.of(catalogPathValue).toAbsolutePath().normalize();
        }
        List<Path> candidates = List.of(
                Path.of("config", "mcp-catalog.json"),
                Path.of("..", "config", "mcp-catalog.json"),
                Path.of("..", "..", "config", "mcp-catalog.json"));
        for (Path candidate : candidates) {
            Path absolute = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(absolute)) {
                return absolute;
            }
        }
        return null;
    }

    private static void validate(CatalogFile file) {
        if (file == null || file.entries() == null || file.entries().isEmpty()) {
            throw invalid("catalog entries are required");
        }
        Set<String> ids = new HashSet<>();
        for (CatalogEntry entry : file.entries()) {
            if (entry == null) {
                throw invalid("catalog entry must not be null");
            }
            if (entry.id() == null || !entry.id().matches("[a-z0-9][a-z0-9._-]{1,127}")) {
                throw invalid("catalog entry id is invalid: " + entry.id());
            }
            if (FORBIDDEN_IDS.contains(entry.id())) {
                throw invalid("catalog must not recommend " + entry.id());
            }
            if (!ids.add(entry.id())) {
                throw invalid("duplicate catalog entry id: " + entry.id());
            }
            if (entry.name() == null || entry.name().isBlank()) {
                throw invalid("catalog entry name is required: " + entry.id());
            }
            String transport = entry.transport() == null
                    ? "" : entry.transport().toLowerCase(Locale.ROOT);
            if (!TRANSPORTS.contains(transport)) {
                throw invalid("catalog entry transport is invalid: " + entry.id());
            }
            if (!RISKS.contains(entry.risk())) {
                throw invalid("catalog entry risk is invalid: " + entry.id());
            }
            if (!SIDE_EFFECTS.contains(entry.sideEffect())) {
                throw invalid("catalog entry sideEffect is invalid: " + entry.id());
            }
            if (!AVAILABILITY.contains(entry.availability())) {
                throw invalid("catalog entry availability is invalid: " + entry.id());
            }
            if ("http".equals(transport) || "sse".equals(transport)) {
                if (entry.url() == null || !entry.url().startsWith("https://")) {
                    throw invalid("remote catalog entry requires an https url: " + entry.id());
                }
            } else if (entry.command() == null || entry.command().isBlank()) {
                throw invalid("stdio catalog entry requires a command: " + entry.id());
            }
            if (entry.browser() != null && !"system".equals(entry.browser().kind())) {
                throw invalid("catalog entry browser.kind must be 'system': " + entry.id());
            }
            if (entry.browser() != null && entry.browser().download()) {
                throw invalid("catalog entry browser.download must be false: " + entry.id());
            }
            if (entry.browser() != null
                    && !Set.of("chrome", "msedge").contains(entry.browser().channel())) {
                throw invalid("catalog entry browser.channel must be chrome or msedge: "
                        + entry.id());
            }
            if (entry.installSizeBytes() != null && entry.installSizeBytes() < 0) {
                throw invalid("catalog entry installSizeBytes must not be negative: " + entry.id());
            }
            boolean credentialRequired = entry.credential() != null && entry.credential().required();
            if (entry.defaultEnabled() && (credentialRequired
                    || (!"playwright".equals(entry.id())
                    && (!"low".equals(entry.risk()) || !"read".equals(entry.sideEffect()))))) {
                throw invalid("defaultEnabled is not allowed for this catalog entry: "
                        + entry.id());
            }
        }
    }

    private static boolean requiresStartupProbe(CatalogEntry entry) {
        return "playwright".equals(entry.id());
    }

    private static boolean requiresToolProbe(CatalogEntry entry) {
        return "playwright".equals(entry.id());
    }

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                "MCP_CATALOG_INVALID", detail);
    }

    private static List<String> browserArguments(CatalogEntry entry, List<String> args) {
        if (entry.browser() == null || "none".equals(entry.browser().kind())) {
            return args;
        }
        String channel = entry.browser().channel();
        String executable = resolveBrowserExecutable(entry, channel);
        List<String> result = new ArrayList<>(args);
        removeFlag(result, "--browser");
        removeFlag(result, "--executable-path");
        result.add("--browser");
        result.add(channel);
        if (executable != null) {
            result.add("--executable-path");
            result.add(executable);
        }
        return List.copyOf(result);
    }

    private static String resolveBrowserExecutable(CatalogEntry entry, String channel) {
        String configured = System.getenv("XIHE_BROWSER_EXECUTABLE");
        if (configured != null && !configured.isBlank()) {
            if (!Files.isRegularFile(Path.of(configured))) {
                throw new CpApiException(HttpStatus.CONFLICT, BROWSER_NOT_INSTALLED,
                        "XIHE_BROWSER_EXECUTABLE does not point to an existing browser executable: "
                                + configured);
            }
            return Path.of(configured).toAbsolutePath().normalize().toString();
        }
        List<String> candidates = switch (channel) {
            case "chrome" -> Arrays.asList(
                    path(System.getenv("PROGRAMFILES"), "Google", "Chrome", "Application", "chrome.exe"),
                    path(System.getenv("PROGRAMFILES(X86)"), "Google", "Chrome", "Application", "chrome.exe"),
                    path(System.getenv("LOCALAPPDATA"), "Google", "Chrome", "Application", "chrome.exe"));
            case "msedge" -> Arrays.asList(
                    path(System.getenv("PROGRAMFILES(X86)"), "Microsoft", "Edge", "Application", "msedge.exe"),
                    path(System.getenv("PROGRAMFILES"), "Microsoft", "Edge", "Application", "msedge.exe"),
                    path(System.getenv("LOCALAPPDATA"), "Microsoft", "Edge", "Application", "msedge.exe"));
            default -> List.of();
        };
        for (String candidate : candidates) {
            if (candidate != null && Files.isRegularFile(Path.of(candidate))) {
                return null;
            }
        }
        String display = "msedge".equals(channel) ? "Microsoft Edge" : "Google Chrome";
        throw new CpApiException(HttpStatus.CONFLICT, BROWSER_NOT_INSTALLED,
                "The MCP catalog entry " + entry.id() + " needs a system "
                        + display
                        + " browser but none was found. Install "
                        + display
                        + ", or set XIHE_BROWSER_EXECUTABLE to its executable path, then retry.");
    }

    private static void removeFlag(List<String> args, String flag) {
        for (int index = args.size() - 1; index >= 0; index--) {
            if (!flag.equals(args.get(index))) {
                continue;
            }
            args.remove(index);
            if (index < args.size()) {
                args.remove(index);
            }
        }
    }

    private static String path(String base, String... parts) {
        if (base == null || base.isBlank()) {
            return null;
        }
        Path value = Path.of(base);
        for (String part : parts) {
            value = value.resolve(part);
        }
        return value.toString();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CatalogFile(int version, String updatedAt, List<CatalogEntry> entries) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CatalogEntry(
            String id,
            String name,
            String category,
            String description,
            String transport,
            String url,
            String command,
            List<String> args,
            RuntimeRequirement runtime,
            BrowserRequirement browser,
            Long installSizeBytes,
            CredentialRequirement credential,
            String risk,
            String sideEffect,
            boolean defaultEnabled,
            List<String> toolAllowlist,
            String homepage,
            String license,
            String versionLabel,
            String availability,
            String notes) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RuntimeRequirement(String kind, String minVersion) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BrowserRequirement(String kind, String channel, boolean download) {
        public BrowserRequirement {
            channel = channel == null || channel.isBlank() ? "msedge" : channel;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CredentialRequirement(boolean required, String kind, List<String> fields) {}

    public record CatalogView(int version, String updatedAt, List<CatalogEntry> entries, int count) {}

    public record AddRequest(String name, Boolean enabled) {}

    public record AddResult(
            InstanceMcpServerView server,
            boolean credentialRequired,
            String availability) {}
}
