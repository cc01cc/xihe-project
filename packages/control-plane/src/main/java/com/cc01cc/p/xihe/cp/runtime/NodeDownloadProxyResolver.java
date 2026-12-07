package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialEnvelope;
import com.cc01cc.p.xihe.cp.entity.Credential;
import com.cc01cc.p.xihe.cp.proxy.ProxyExitKind;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService;
import com.cc01cc.p.xihe.cp.proxy.ProxyProtocol;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryService;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryEntry;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryRepository;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import com.cc01cc.p.xihe.cp.repository.CredentialRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

/**
 * task-1990 / D-2004 §5: the managed Node download's proxy decision.
 *
 * <p>Node download is an instance-scoped egress: it has no workspace or session. This resolver
 * therefore reads only the instance policy for {@link ProxyExitKind#NODE_DOWNLOAD} and never
 * queries workspace/session rows with a null id. A missing instance row means the product has no
 * boundary for this egress, so the legacy direct behaviour is preserved (source {@code direct}),
 * not a fabricated workspace scope.</p>
 *
 * <p>The registry remains the single proxy store. {@code cp.mcp.node.proxy} and the environment
 * are read-only legacy fallbacks for installations that predate the registry; the API reports
 * them as such and offers no second write surface.</p>
 */
@Service
public class NodeDownloadProxyResolver {

    public static final String SOURCE_INSTANCE = "instance";
    public static final String SOURCE_LEGACY_CONFIG = "legacy_config";
    public static final String SOURCE_ENVIRONMENT = "environment";
    public static final String SOURCE_DIRECT = "direct";

    public static final String NODE_PROXY_CONFIG_INVALID = "NODE_PROXY_CONFIG_INVALID";
    public static final String NODE_PROXY_TEST_FAILED = "NODE_PROXY_TEST_FAILED";
    public static final String NODE_PROXY_TEST_UNSUPPORTED = "NODE_PROXY_TEST_UNSUPPORTED";

    /** One resolved decision. {@code proxyKey} is null for direct/legacy sources. */
    public record Decision(String source, String selection, String proxyKey, String protocol,
                           String host, int port, String username, String password,
                           java.util.List<String> noProxy) {
        public boolean direct() {
            return protocol == null || host == null;
        }

        public String endpoint() {
            return host == null ? null : host + ":" + port;
        }
    }

    /** Read-only view for the settings API; never contains a credential value. */
    public record View(String source, String selection, String proxyKey, String protocol,
                       String host, Integer port, String credentialId, java.util.List<String> noProxy,
                       String legacyConfig, String environment, boolean direct,
                       String instanceDefaultSelection, java.util.List<String> approvedProxyKeys,
                       Boolean allowDirect, long revision, String configError) {}

    public record TestResult(String source, String proxyKey, String endpoint, String result,
                             Integer httpStatus, long elapsedMs, String errorCode) {}

    private final ProxyPolicyService policies;
    private final ProxyRegistryRepository registry;
    private final ProxyRegistryService registryService;
    private final CredentialRepository credentials;
    private final CredentialEnvelope envelope;
    private final ObjectMapper json;
    private final AuditLogger audit;
    private final String legacyConfig;
    private final String environment;

    @Autowired
    public NodeDownloadProxyResolver(
            ProxyPolicyService policies,
            ProxyRegistryRepository registry,
            ProxyRegistryService registryService,
            CredentialRepository credentials,
            CredentialEnvelope envelope,
            ObjectMapper json,
            AuditLogger audit,
            @Value("${cp.mcp.node.proxy:}") String legacyConfig) {
        this(policies, registry, registryService, credentials, envelope, json, audit, legacyConfig,
                firstNonBlank(System.getenv("HTTPS_PROXY"), System.getenv("https_proxy"),
                        System.getenv("HTTP_PROXY"), System.getenv("http_proxy")));
    }

    NodeDownloadProxyResolver(
            ProxyPolicyService policies,
            ProxyRegistryRepository registry,
            ProxyRegistryService registryService,
            CredentialRepository credentials,
            CredentialEnvelope envelope,
            ObjectMapper json,
            AuditLogger audit,
            String legacyConfig,
            String environment) {
        this.policies = policies;
        this.registry = registry;
        this.registryService = registryService;
        this.credentials = credentials;
        this.envelope = envelope;
        this.json = json;
        this.audit = audit;
        this.legacyConfig = blankToNull(legacyConfig);
        this.environment = blankToNull(environment);
    }

    /**
     * Resolves the decision used by an actual download. Missing policy row = direct, preserving
     * pre-registry installations. A registry selection that cannot be resolved fails closed: it is
     * a configured but broken boundary, never a silent direct fallback.
     */
    @Transactional(readOnly = true)
    public Decision resolve() {
        var policy = policies.instancePolicies().stream()
                .filter(row -> ProxyExitKind.NODE_DOWNLOAD.wireName().equals(row.exitKind()))
                .findFirst()
                .orElse(null);
        if (policy == null) {
            return legacyDecision();
        }
        ProxySelection selection;
        try {
            selection = ProxySelection.parse(policy.defaultSelection());
        } catch (IllegalArgumentException invalid) {
            throw invalidConfig("instance node_download policy has an invalid default: "
                    + invalid.getMessage());
        }
        if (selection.direct()) {
            if (!policy.allowDirect()) {
                throw invalidConfig("instance node_download policy disallows direct but has no proxy");
            }
            return new Decision(SOURCE_INSTANCE, selection.wireValue(), null, null, null, 0,
                    null, null, java.util.List.of());
        }
        ProxyRegistryEntry entry = registry.findByProxyKey(selection.proxyKey())
                .orElseThrow(() -> invalidConfig(
                        "instance node_download policy references a missing registry key: "
                                + selection.proxyKey()));
        if (!entry.getExitKind().equals(ProxyExitKind.NODE_DOWNLOAD.wireName())) {
            throw invalidConfig("registry key " + selection.proxyKey() + " belongs to "
                    + entry.getExitKind() + ", not node_download");
        }
        if (!entry.isEnabled()) {
            throw invalidConfig("registry key " + selection.proxyKey() + " is disabled");
        }
        Credentials credential = credential(entry.getCredentialId());
        return new Decision(SOURCE_INSTANCE, selection.wireValue(), entry.getProxyKey(),
                entry.getProtocol(), entry.getHost(), entry.getPort(),
                credential == null ? null : credential.username(),
                credential == null ? null : credential.password(),
                entry.getNoProxy());
    }

    /** Settings read: the effective decision plus the instance boundary and legacy sources. */
    @Transactional(readOnly = true)
    public View view() {
        var policy = policies.instancePolicies().stream()
                .filter(row -> ProxyExitKind.NODE_DOWNLOAD.wireName().equals(row.exitKind()))
                .findFirst()
                .orElse(null);
        Decision decision;
        String configError = null;
        try {
            decision = resolve();
        } catch (CpApiException invalid) {
            // The settings page must stay usable while a saved policy points at a broken entry:
            // show the configured boundary plus the error instead of a 409 empty page.
            configError = invalid.getCode() + ": " + invalid.getMessage();
            decision = new Decision(SOURCE_INSTANCE, policy == null ? null : policy.defaultSelection(),
                    null, null, null, 0, null, null, java.util.List.of());
        }
        ProxyRegistryEntry entry = decision.proxyKey() == null ? null
                : registry.findByProxyKey(decision.proxyKey()).orElse(null);
        return new View(
                decision.source(), decision.selection(), decision.proxyKey(), decision.protocol(),
                decision.host(), decision.port() == 0 ? null : decision.port(),
                entry == null || entry.getCredentialId() == null ? null
                        : entry.getCredentialId().toString(),
                decision.noProxy(), legacyConfig, environment, decision.direct(),
                policy == null ? null : policy.defaultSelection(),
                policy == null ? java.util.List.of() : policy.approvedProxyKeys(),
                policy == null ? null : policy.allowDirect(),
                policy == null ? 0L : policy.revision(), configError);
    }

    /**
     * Saves the instance default and boundary through the task-1989 service. No second store and
     * no legacy double-write; an empty/blank default means direct.
     */
    public View saveDefault(String actorId, String defaultSelection,
                            java.util.List<String> approvedProxyKeys, Boolean allowDirect) {
        String selection = defaultSelection == null || defaultSelection.isBlank()
                ? ProxySelection.DIRECT : defaultSelection.trim();
        policies.writeInstancePolicy(actorId, ProxyExitKind.NODE_DOWNLOAD,
                new ProxyPolicyService.InstancePolicyWrite(selection, approvedProxyKeys, allowDirect));
        audit.recordDurableChange(actorId, null, "node_download_proxy_write",
                "proxy_instance_policy", ProxyExitKind.NODE_DOWNLOAD.wireName(),
                "default=" + selection + " approved=" + approvedProxyKeys
                        + " allowDirect=" + allowDirect);
        return view();
    }

    /**
     * task-1990 product form: upsert the node_download registry entry, then write the instance
     * policy that selects it. One call keeps the entry and the selection consistent, and still
     * uses task-1989's registry as the only store.
     */
    @Transactional
    public View saveEntryAndDefault(String actorId, String proxyKey, String label,
                                    String protocol, String host, Integer port,
                                    String credentialId, java.util.List<String> noProxy) {
        if (proxyKey == null || proxyKey.isBlank()) {
            throw invalidConfig("proxyKey is required when saving a proxy entry");
        }
        ProxyProtocol parsedProtocol;
        try {
            parsedProtocol = ProxyProtocol.parse(protocol);
        } catch (IllegalArgumentException invalid) {
            throw invalidConfig(invalid.getMessage());
        }
        if (parsedProtocol != ProxyProtocol.HTTP) {
            throw invalidConfig("managed Node downloads currently support http proxies only");
        }
        ProxyRegistryService.UpsertRequest request = new ProxyRegistryService.UpsertRequest(
                proxyKey, label, parsedProtocol.wireName(), host, port, credentialId, noProxy,
                ProxyExitKind.NODE_DOWNLOAD, true);
        String key = ProxySelection.of(proxyKey).proxyKey();
        var existing = registry.findByProxyKey(key);
        if (existing.isEmpty()) {
            registryService.create(actorId, request);
        } else {
            registryService.update(actorId, existing.get().getProxyKey(), request);
        }
        return saveDefault(actorId, ProxySelection.of(key).wireValue(),
                java.util.List.of(key), Boolean.TRUE);
    }

    /**
     * Test-connection. CONNECT/HTTPS/SOCKS5 are not implemented by the JDK HttpClient used for
     * downloads, so they report {@link #NODE_PROXY_TEST_UNSUPPORTED} rather than a false success.
     * An HTTP proxy is exercised with an absolute-form GET through the proxy.
     */
    public TestResult test(String actorId) {
        return test(actorId, null);
    }

    /**
     * Test a candidate before saving it. The candidate bypasses the persisted policy for one
     * request only; a credential reference is still resolved through the credential manager and
     * its value never enters the response or audit detail.
     */
    public TestResult test(String actorId, TestCandidate candidate) {
        Decision decision = candidate == null ? resolve() : candidateDecision(candidate);
        if (decision.direct()) {
            TestResult result = new TestResult(decision.source(), null, null, "direct", null,
                    0L, null);
            audit.record("instance-mcp", "node_download_proxy", "node_proxy_test",
                    "source=direct result=direct");
            return result;
        }
        if (!"http".equalsIgnoreCase(decision.protocol())) {
            throw new CpApiException(HttpStatus.NOT_IMPLEMENTED, NODE_PROXY_TEST_UNSUPPORTED,
                    "Test connection currently supports http proxies only; the download path "
                            + "does not implement CONNECT/SOCKS5 yet.");
        }
        long started = System.nanoTime();
        int status = 0;
        try {
            HttpClient client = NodeHttpSupport.newHttpClient(decision);
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://example.com/"))
                    .timeout(Duration.ofSeconds(15))
                    .GET().build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            status = response.statusCode();
            long elapsed = (System.nanoTime() - started) / 1_000_000L;
            audit.record("instance-mcp", "node_download_proxy", "node_proxy_test",
                    "source=" + decision.source() + " proxyKey=" + decision.proxyKey()
                            + " endpoint=" + decision.endpoint() + " status=" + status
                            + " elapsedMs=" + elapsed);
            return new TestResult(decision.source(), decision.proxyKey(), decision.endpoint(),
                    "reachable", status, elapsed, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CpApiException(HttpStatus.BAD_GATEWAY, NODE_PROXY_TEST_FAILED,
                    "Proxy test was interrupted.", interrupted);
        } catch (Exception failure) {
            long elapsed = (System.nanoTime() - started) / 1_000_000L;
            audit.record("instance-mcp", "node_download_proxy", "node_proxy_test",
                    "source=" + decision.source() + " proxyKey=" + decision.proxyKey()
                            + " endpoint=" + decision.endpoint() + " result=failed"
                            + " elapsedMs=" + elapsed + " errorType="
                            + failure.getClass().getSimpleName());
            throw new CpApiException(HttpStatus.BAD_GATEWAY, NODE_PROXY_TEST_FAILED,
                    "Proxy test failed (" + failure.getClass().getSimpleName() + ").", failure);
        }
    }

    public record TestCandidate(String host, Integer port, String protocol,
                                String credentialId, java.util.List<String> noProxy) {}

    private Decision candidateDecision(TestCandidate candidate) {
        if (candidate.host() == null || candidate.host().isBlank()) {
            throw invalidConfig("test candidate host is required");
        }
        String protocol = candidate.protocol() == null || candidate.protocol().isBlank()
                ? "http" : candidate.protocol().trim().toLowerCase(java.util.Locale.ROOT);
        if (!"http".equals(protocol)) {
            throw new CpApiException(HttpStatus.NOT_IMPLEMENTED, NODE_PROXY_TEST_UNSUPPORTED,
                    "Test connection currently supports http proxies only.");
        }
        int port = candidate.port() == null ? 80 : candidate.port();
        Credentials credential = credential(candidate.credentialId() == null
                || candidate.credentialId().isBlank() ? null
                : UUID.fromString(candidate.credentialId()));
        return new Decision("candidate", "candidate", null, protocol, candidate.host().trim(),
                port, credential == null ? null : credential.username(),
                credential == null ? null : credential.password(),
                candidate.noProxy() == null ? java.util.List.of() : candidate.noProxy());
    }

    private Decision legacyDecision() {
        String raw = legacyConfig != null ? legacyConfig : environment;
        if (raw == null) {
            return new Decision(SOURCE_DIRECT, ProxySelection.DIRECT, null, null, null, 0,
                    null, null, java.util.List.of());
        }
        String source = legacyConfig != null ? SOURCE_LEGACY_CONFIG : SOURCE_ENVIRONMENT;
        try {
            NodeHttpSupport.ProxySettings parsed = NodeHttpSupport.parseProxy(raw);
            return new Decision(source, source + ":" + parsed.host() + ":" + parsed.port(),
                    null, parsed.scheme(), parsed.host(), parsed.port(), parsed.username(),
                    parsed.password(), java.util.List.of());
        } catch (IllegalArgumentException invalid) {
            throw invalidConfig("legacy Node proxy is not a valid URL: " + invalid.getMessage());
        }
    }

    private Credentials credential(UUID credentialId) {
        if (credentialId == null) {
            return null;
        }
        Credential row = credentials.findByIdAndDeletedAtIsNull(credentialId)
                .orElseThrow(() -> invalidConfig(
                        "proxy credential is missing: " + credentialId));
        if (!Credential.STATUS_ACTIVE.equals(row.getStatus())) {
            throw invalidConfig("proxy credential is not active: " + credentialId);
        }
        String plaintext = envelope.decrypt(row);
        try {
            var node = json.readTree(plaintext);
            // Proxy authentication uses the existing key_pair credential shape: accessKey is the
            // username and secretKey is the password. A token credential is a bearer-style secret
            // with no Basic-proxy interpretation, so it stays anonymous instead of guessing a
            // field mapping. No credential kind or second secret store is introduced.
            String username = node.path("accessKey").asText(null);
            String password = node.path("secretKey").asText(null);
            if (username == null || username.isBlank()) {
                return null;
            }
            return new Credentials(username, password == null ? "" : password);
        } catch (Exception invalid) {
            throw invalidConfig("proxy credential payload is invalid: " + credentialId);
        }
    }

    private static CpApiException invalidConfig(String detail) {
        return new CpApiException(HttpStatus.CONFLICT, NODE_PROXY_CONFIG_INVALID, detail);
    }

    private static String blankToNull(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private record Credentials(String username, String password) {}
}
