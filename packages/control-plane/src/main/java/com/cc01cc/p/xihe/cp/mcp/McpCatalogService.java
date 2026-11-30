package com.cc01cc.p.xihe.cp.mcp;

import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.InstanceMcpServerView;
import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.UpsertRequest;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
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

    private final InstanceMcpRegistryService registry;
    private final AuditLogger audit;
    private final ObjectMapper json;
    private final String catalogPathValue;

    public McpCatalogService(
            InstanceMcpRegistryService registry,
            AuditLogger audit,
            ObjectMapper json,
            @Value("${cp.mcp.catalog-path:}") String catalogPath) {
        this.registry = registry;
        this.audit = audit;
        this.json = json;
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
                && !"oauth_required".equals(entry.availability())) {
            throw new CpApiException(HttpStatus.CONFLICT, "MCP_CATALOG_UNAVAILABLE",
                    "catalog entry " + entry.id() + " is " + entry.availability()
                            + " and cannot be added from this build");
        }
        if ("stdio".equals(entry.transport())) {
            throw new CpApiException(HttpStatus.CONFLICT, "MCP_RUNTIME_MANAGER_REQUIRED",
                    "stdio catalog entries are installed by the runtime manager (task-1679)");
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
        UpsertRequest upsert = new UpsertRequest(
                name,
                entry.transport(),
                entry.url(),
                null,
                null,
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
        audit.recordDurableChange(actorUserId, null, "mcp_catalog_entry_added",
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
            boolean credentialRequired = entry.credential() != null && entry.credential().required();
            if (entry.defaultEnabled()
                    && (!"low".equals(entry.risk()) || credentialRequired
                    || !"read".equals(entry.sideEffect()))) {
                throw invalid("defaultEnabled is only valid for low-risk credential-free reads: "
                        + entry.id());
            }
        }
    }

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                "MCP_CATALOG_INVALID", detail);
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
    public record CredentialRequirement(boolean required, String kind, List<String> fields) {}

    public record CatalogView(int version, String updatedAt, List<CatalogEntry> entries, int count) {}

    public record AddRequest(String name, Boolean enabled) {}

    public record AddResult(
            InstanceMcpServerView server,
            boolean credentialRequired,
            String availability) {}
}
