package com.cc01cc.p.xihe.cp.mcp;

import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.InstanceMcpServerView;
import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.UpsertRequest;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialEnvelope;
import com.cc01cc.p.xihe.cp.entity.Credential;
import com.cc01cc.p.xihe.cp.repository.CredentialRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * task-1493: the instance-level MCP registry (CRUD, credential reference validation and an
 * outbound-host gate). Design §3 makes the instance the only registration point; §7.1 requires the
 * entry to reference an existing credential instead of inventing a second secret store.
 *
 * <p>The outbound gate mirrors the existing OAuth endpoint policy
 * ({@code cp.oauth.allowed-hosts}): https only (plain http only for loopback /
 * {@code host.docker.internal}), no private address, no custom https port, and — when the allowlist
 * is configured — only declared hosts or {@code *.suffix} wildcards. An empty allowlist keeps the
 * existing OAuth semantics (no host restriction, structural checks still apply); operators restrict
 * it with the Spring property {@code cp.mcp.allowed-hosts} (env {@code CP_MCP_ALLOWED_HOSTS}) or the
 * OAuth list. Workspace rows are untouched: this registry is the
 * phase-1 catalog and does not rewrite the live workspace MCP execution path.</p>
 */
@Service
public class InstanceMcpRegistryService {

    private static final Logger logger = LoggerFactory.getLogger(InstanceMcpRegistryService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_NAME_LENGTH = 255;
    private static final int MAX_ENDPOINT_LENGTH = 512;
    private static final int MAX_TOOL_NAME_LENGTH = 128;
    public static final String STDIO_COMMAND_LINE_UNSUPPORTED = "STDIO_COMMAND_LINE_UNSUPPORTED";
    private static final Set<String> TRANSPORTS = Set.of(
            InstanceMcpServer.TRANSPORT_HTTP,
            InstanceMcpServer.TRANSPORT_SSE,
            InstanceMcpServer.TRANSPORT_STDIO);

    private final InstanceMcpServerRepository servers;
    private final CredentialRepository credentials;
    private final CredentialEnvelope credentialEnvelope;
    private final AuditLogger audit;
    private final String allowedHosts;

    public InstanceMcpRegistryService(
            InstanceMcpServerRepository servers,
            CredentialRepository credentials,
            CredentialEnvelope credentialEnvelope,
            AuditLogger audit,
            @Value("${cp.mcp.allowed-hosts:${cp.oauth.allowed-hosts:}}") String allowedHosts) {
        this.servers = servers;
        this.credentials = credentials;
        this.credentialEnvelope = credentialEnvelope;
        this.audit = audit;
        this.allowedHosts = allowedHosts;
    }

    @Transactional(readOnly = true)
    public List<InstanceMcpServerView> list() {
        return servers.findAllByOrderByNameAsc().stream()
                .map(InstanceMcpRegistryService::toView)
                .toList();
    }

    @Transactional
    public InstanceMcpServerView create(String actorUserId, UpsertRequest request) {
        if (request == null) {
            throw badRequest("Request body is required");
        }
        String name = requireName(request.name());
        if (servers.existsByName(name)) {
            throw new CpApiException(HttpStatus.CONFLICT, "MCP_SERVER_EXISTS",
                    "An instance MCP server named '" + name + "' already exists");
        }
        InstanceMcpServer row = new InstanceMcpServer();
        row.setName(name);
        apply(row, request, true);
        servers.save(row);
        audit.recordDurableChange(actorUserId, null, "mcp_server_created",
                RESOURCE_TYPE, row.getId().toString(), auditDetail(row));
        return toView(row);
    }

    @Transactional
    public InstanceMcpServerView update(String actorUserId, String pathKey, UpsertRequest request) {
        if (request == null) {
            throw badRequest("Request body is required");
        }
        InstanceMcpServer row = require(pathKey);
        if (request.name() != null && !request.name().isBlank()
                && !request.name().trim().equals(row.getName())) {
            throw badRequest("The server name is immutable; register under a new name and delete the old one");
        }
        apply(row, request, false);
        servers.save(row);
        audit.recordDurableChange(actorUserId, null, "mcp_server_updated",
                RESOURCE_TYPE, row.getId().toString(), auditDetail(row));
        return toView(row);
    }

    @Transactional
    public void delete(String actorUserId, String pathKey) {
        InstanceMcpServer row = require(pathKey);
        String detail = auditDetail(row);
        servers.delete(row);
        audit.recordDurableChange(actorUserId, null, "mcp_server_deleted",
                RESOURCE_TYPE, row.getId().toString(), detail);
    }

    @Transactional(readOnly = true)
    public InstanceMcpServer require(String pathKey) {
        if (pathKey == null || pathKey.isBlank()) {
            throw notFound(pathKey);
        }
        String key = pathKey.trim();
        try {
            Optional<InstanceMcpServer> byId = servers.findById(UUID.fromString(key));
            if (byId.isPresent()) {
                return byId.get();
            }
        } catch (IllegalArgumentException notUuid) {
            // A registry name is not a UUID; fall through to the name lookup.
        }
        return servers.findByName(key).orElseThrow(() -> notFound(key));
    }

    /**
     * Resolves the credential plaintext for the probe path. Never logs the value and never returns
     * it on the wire; only the probe transport reads it. {@code null} when no credential is bound.
     */
    @Transactional(readOnly = true)
    public String bearerTokenFor(InstanceMcpServer row) {
        if (row.getCredentialId() == null) {
            return null;
        }
        Credential credential = credentials.findByIdAndDeletedAtIsNull(row.getCredentialId())
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT, "CREDENTIAL_NOT_FOUND",
                        "The credential referenced by this server no longer exists"));
        if (!Credential.OWNER_INSTANCE.equals(credential.getOwnerType())
                || !Credential.STATUS_ACTIVE.equals(credential.getStatus())) {
            return null;
        }
        if (!Credential.KIND_TOKEN.equals(credential.getKind())) {
            return null;
        }
        String plaintext = credentialEnvelope.decrypt(credential);
        return extractToken(plaintext);
    }

    public boolean isAllowedEndpoint(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(url.trim());
            return endpointProblem(uri, true) == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private void apply(InstanceMcpServer row, UpsertRequest request, boolean create) {
        if (create || request.transport() != null) {
            row.setTransport(requireTransport(request.transport()));
        }
        if (InstanceMcpServer.TRANSPORT_STDIO.equals(row.getTransport())) {
            applyStdio(row, request, create);
        } else {
            applyRemote(row, request, create);
        }
        if (create) {
            row.setEnabled(request.enabled() == null || request.enabled());
        } else if (request.enabled() != null) {
            row.setEnabled(request.enabled());
        }
        if (create || request.toolAllowlist() != null) {
            row.setToolAllowlist(normalizeToolAllowlist(request.toolAllowlist()));
        }
        if (create || request.credentialId() != null) {
            applyCredential(row, request.credentialId(), request.credentialScope());
        } else if (request.credentialScope() != null) {
            applyCredential(row, row.getCredentialId() == null ? null : row.getCredentialId().toString(),
                    request.credentialScope());
        }
    }

    /**
     * task-1676: stdio is a structured program + argv pair. The old single command line is
     * refused instead of parsed, so a shell string can never sneak back into the execution face.
     */
    private void applyStdio(InstanceMcpServer row, UpsertRequest request, boolean create) {
        if (request.url() != null && !request.url().isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, STDIO_COMMAND_LINE_UNSUPPORTED,
                    "stdio transport takes command + args, not a single url command line");
        }
        if (request.command() != null || create) {
            row.setCommand(InstanceMcpStdioFields.validateCommand(request.command()));
        }
        if (create || request.args() != null) {
            row.setArgs(InstanceMcpStdioFields.normalizeArgs(request.args()));
        }
        if (request.cwd() != null || create) {
            row.setCwd(InstanceMcpStdioFields.validateCwd(request.cwd()));
        }
        if (create || request.packageId() != null) {
            row.setPackageId(InstanceMcpStdioFields.validateOptionalLength(
                    "packageId", request.packageId(), 128));
        }
        if (create || request.packageVersion() != null) {
            row.setPackageVersion(InstanceMcpStdioFields.validateOptionalLength(
                    "packageVersion", request.packageVersion(), 64));
        }
        if (create || request.packageDigest() != null) {
            row.setPackageDigest(InstanceMcpStdioFields.validateDigest(request.packageDigest()));
        }
        if (create || request.catalogId() != null) {
            row.setCatalogId(InstanceMcpStdioFields.validateOptionalLength(
                    "catalogId", request.catalogId(), 128));
        }
    }

    private void applyRemote(InstanceMcpServer row, UpsertRequest request, boolean create) {
        if (request.command() != null || request.args() != null || request.cwd() != null
                || request.packageId() != null || request.packageVersion() != null
                || request.packageDigest() != null) {
            throw badRequest("command/args/cwd/package fields are only valid for transport=stdio");
        }
        if (create || request.url() != null) {
            row.setEndpoint(validateEndpointValue(request.url(), row.getTransport()));
        } else if (row.getEndpoint() == null || row.getEndpoint().isBlank()) {
            throw badRequest("url is required for transport=" + row.getTransport());
        }
        if (create || request.catalogId() != null) {
            row.setCatalogId(InstanceMcpStdioFields.validateOptionalLength(
                    "catalogId", request.catalogId(), 128));
        }
    }

    private void applyCredential(InstanceMcpServer row, String rawCredentialId, String rawScope) {
        if (rawScope != null && !rawScope.isBlank()
                && !InstanceMcpServer.SCOPE_INSTANCE.equals(rawScope.trim())) {
            throw badRequest("MCP credentials are instance-scoped in the MVP; credentialScope must be 'instance'");
        }
        if (rawCredentialId == null || rawCredentialId.isBlank()) {
            row.setCredentialId(null);
            row.setCredentialScope(InstanceMcpServer.SCOPE_INSTANCE);
            return;
        }
        UUID credentialId;
        try {
            credentialId = UUID.fromString(rawCredentialId.trim());
        } catch (IllegalArgumentException invalid) {
            throw badRequest("credentialId must be a UUID");
        }
        Credential credential = credentials.findByIdAndDeletedAtIsNull(credentialId)
                .filter(row2 -> Credential.OWNER_INSTANCE.equals(row2.getOwnerType()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "CREDENTIAL_NOT_FOUND",
                        "No instance credential with this id"));
        if (!Credential.STATUS_ACTIVE.equals(credential.getStatus())) {
            throw new CpApiException(HttpStatus.CONFLICT, "CREDENTIAL_DISABLED",
                    "The referenced credential is disabled");
        }
        row.setCredentialId(credentialId);
        row.setCredentialScope(InstanceMcpServer.SCOPE_INSTANCE);
    }

    private static String requireName(String rawName) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) {
            throw badRequest("name is required");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw badRequest("name must be at most " + MAX_NAME_LENGTH + " characters");
        }
        if (name.startsWith("__")) {
            throw badRequest("name must not start with '__' (reserved for CP-owned tools)");
        }
        return name;
    }

    private static String requireTransport(String rawTransport) {
        String transport = rawTransport == null ? "" : rawTransport.trim().toLowerCase(Locale.ROOT);
        if (!TRANSPORTS.contains(transport)) {
            throw badRequest("transport must be one of http, sse, stdio");
        }
        return transport;
    }

    private String validateEndpointValue(String rawUrl, String transport) {
        String url = rawUrl == null ? "" : rawUrl.trim();
        if (url.isEmpty()) {
            throw badRequest("url is required for transport=" + transport);
        }
        if (url.length() > MAX_ENDPOINT_LENGTH) {
            throw badRequest("url must be at most " + MAX_ENDPOINT_LENGTH + " characters");
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException invalid) {
            throw badRequest("url is not a valid absolute URL");
        }
        String problem = endpointProblem(uri, false);
        if (problem != null) {
            if ("missing_host".equals(problem)) {
                throw badRequest("url must be an absolute URL with a host");
            }
            throw new CpApiException(HttpStatus.BAD_REQUEST, "MCP_ENDPOINT_NOT_ALLOWED",
                    "Endpoint rejected by the outbound policy: " + problem);
        }
        return url;
    }

    /**
     * Structural egress check shared by create/update and the probe. Returns a machine-readable
     * reason or {@code null} when the URL passes. {@code allowUnresolvable} keeps a DNS failure out
     * of the probe's rejection path so it can report {@code unreachable} instead.
     */
    private String endpointProblem(URI uri, boolean allowUnresolvable) {
        if (uri.getUserInfo() != null || uri.getHost() == null) {
            return "missing_host";
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        boolean localHost = isLoopbackHost(host) || "host.docker.internal".equalsIgnoreCase(host);
        if (!isAllowedHost(host)) {
            return "host_not_allowed:" + host;
        }
        boolean localHttp = "http".equals(scheme) && localHost;
        if (!"https".equals(scheme) && !localHttp) {
            return "scheme_not_allowed:" + scheme;
        }
        if ("https".equals(scheme) && uri.getPort() != -1 && uri.getPort() != 443) {
            return "port_not_allowed:" + uri.getPort();
        }
        if (!localHost) {
            try {
                for (InetAddress address : InetAddress.getAllByName(host)) {
                    if (address.isAnyLocalAddress() || address.isLoopbackAddress()
                            || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                            || address.isMulticastAddress()) {
                        return "private_address:" + address.getHostAddress();
                    }
                }
            } catch (UnknownHostException unresolvable) {
                return allowUnresolvable ? null : "dns_failed:" + host;
            }
        }
        return null;
    }

    /**
     * Empty configuration keeps the {@code cp.oauth.allowed-hosts} behaviour (no host restriction);
     * a configured list accepts exact hosts and {@code *.suffix} wildcards only.
     */
    private boolean isAllowedHost(String host) {
        if (allowedHosts == null || allowedHosts.isBlank()) {
            return true;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        for (String configured : allowedHosts.split(",")) {
            String allowed = configured.trim().toLowerCase(Locale.ROOT);
            if (allowed.isEmpty()) {
                continue;
            }
            if (normalized.equals(allowed)
                    || (allowed.startsWith("*.") && normalized.endsWith(allowed.substring(1)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host)
                || "[::1]".equals(host);
    }

    private static String[] normalizeToolAllowlist(List<String> rawTools) {
        if (rawTools == null || rawTools.isEmpty()) {
            return null;
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String rawTool : rawTools) {
            String tool = rawTool == null ? "" : rawTool.trim();
            if (tool.isEmpty()) {
                continue;
            }
            if (tool.length() > MAX_TOOL_NAME_LENGTH) {
                throw badRequest("tool names must be at most " + MAX_TOOL_NAME_LENGTH + " characters");
            }
            if (!unique.add(tool)) {
                throw badRequest("toolAllowlist contains duplicate tool '" + tool + "'");
            }
        }
        return unique.isEmpty() ? null : unique.toArray(String[]::new);
    }

    private static String extractToken(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            return null;
        }
        try {
            JsonNode root = JSON.readTree(plaintext);
            String token = root.path("token").asText(null);
            return token == null || token.isBlank() ? null : token;
        } catch (Exception notJson) {
            // The stored payload is opaque to this class; a non-token shape simply means the probe
            // runs unauthenticated (and reports credential_required if the server demands auth).
            logger.warn("Instance MCP credential payload is not a JSON token document: {}",
                    notJson.getClass().getSimpleName());
            return null;
        }
    }

    private static String auditDetail(InstanceMcpServer row) {
        List<String> parts = new ArrayList<>();
        parts.add("name=" + row.getName());
        parts.add("transport=" + row.getTransport());
        String host = hostOf(row.getEndpoint());
        if (host != null) {
            parts.add("host=" + host);
        }
        parts.add("enabled=" + row.isEnabled());
        parts.add("credentialScope=" + row.getCredentialScope());
        parts.add("credentialBound=" + (row.getCredentialId() != null));
        parts.add("toolAllowlist=" + (row.getToolAllowlist() == null
                ? "*" : Integer.toString(row.getToolAllowlist().length)));
        parts.add("package=" + (row.getPackageId() == null ? "-" : row.getPackageId()));
        parts.add("command=" + (row.getCommand() == null ? "-" : "set"));
        return String.join(" ", parts);
    }

    private static String hostOf(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return null;
        }
        try {
            return URI.create(endpoint.trim()).getHost();
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static InstanceMcpServerView toView(InstanceMcpServer row) {
        String[] allowlist = row.getToolAllowlist();
        List<String> tools = allowlist == null ? null : Arrays.asList(allowlist.clone());
        return new InstanceMcpServerView(
                row.getId() == null ? null : row.getId().toString(),
                row.getName(),
                row.getTransport(),
                row.getEndpoint(),
                row.getCommand(),
                row.getArgs() == null ? null : Arrays.asList(row.getArgs().clone()),
                row.getCwd(),
                row.isEnabled(),
                tools,
                row.getCredentialId() == null ? null : row.getCredentialId().toString(),
                row.getCredentialScope(),
                row.getPackageId(),
                row.getPackageVersion(),
                row.getPackageDigest(),
                row.getCatalogId(),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }

    private static CpApiException badRequest(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }

    private static CpApiException notFound(String key) {
        return new CpApiException(HttpStatus.NOT_FOUND, "MCP_SERVER_NOT_FOUND",
                "No instance MCP server with this name or id: " + (key == null ? "" : key));
    }

    private static final String RESOURCE_TYPE = "mcp_instance_server";

}
