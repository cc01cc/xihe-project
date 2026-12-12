package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialEnvelope;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.proxy.ProxyExitKind;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService;
import com.cc01cc.p.xihe.cp.proxy.ProxyProtocol;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryService;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryEntry;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryRepository;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import com.cc01cc.p.xihe.cp.proxy.SystemProxyResolver;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import org.springframework.beans.factory.annotation.Autowired;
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

@Service
public class NodeDownloadProxyResolver {
    public static final String SOURCE_INSTANCE = "instance";
    public static final String SOURCE_ENVIRONMENT = "environment";
    public static final String NODE_PROXY_CONFIG_INVALID = "NODE_PROXY_CONFIG_INVALID";
    public static final String NODE_PROXY_TEST_FAILED = "NODE_PROXY_TEST_FAILED";
    public static final String NODE_PROXY_TEST_UNSUPPORTED = "NODE_PROXY_TEST_UNSUPPORTED";
    public enum Kind {
        SYSTEM,
        DIRECT,
        REGISTRY
    }
    public record Decision(String source, Kind kind, String selection,
                           String proxyKey, String protocol, String host, int port,
                           String username, String password,
                           java.util.List<String> noProxy) {
        public boolean direct() {
            return kind == Kind.DIRECT;
        }
        public boolean system() {
            return kind == Kind.SYSTEM;
        }
        public boolean registry() {
            return kind == Kind.REGISTRY;
        }
        public String endpoint() {
            return host == null ? null : host + ":" + port;
        }
    }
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
    private final SystemProxyResolver systemProxies;
    @Autowired
    public NodeDownloadProxyResolver(
            ProxyPolicyService policies,
            ProxyRegistryRepository registry,
            ProxyRegistryService registryService,
            CredentialRepository credentials,
            CredentialEnvelope envelope,
            ObjectMapper json,
            AuditLogger audit,
            SystemProxyResolver systemProxies) {
        this.policies = policies;
        this.registry = registry;
        this.registryService = registryService;
        this.credentials = credentials;
        this.envelope = envelope;
        this.json = json;
        this.audit = audit;
        this.systemProxies = systemProxies;
    }
    public SystemProxyResolver systemProxies() {
        return systemProxies;
    }
    @Transactional(readOnly = true)
    public Decision resolve() {
        var policy = policies.instancePolicies().stream()
                .filter(row -> ProxyExitKind.NODE_DOWNLOAD.wireName().equals(row.exitKind()))
                .findFirst()
                .orElse(null);
        if (policy == null) {
            return new Decision(SOURCE_ENVIRONMENT, Kind.SYSTEM, ProxySelection.SYSTEM,
                    null, null, null, 0, null, null, java.util.List.of());
        }
        ProxySelection selection;
        try {
            String raw = policy.defaultSelection();
            selection = raw == null || raw.isBlank()
                    ? ProxySelection.systemValue()
                    : ProxySelection.parse(raw);
        } catch (IllegalArgumentException invalid) {
            throw invalidConfig("instance node_download policy has an invalid default: "
                    + invalid.getMessage());
        }
        if (selection.system()) {
            return new Decision(SOURCE_INSTANCE, Kind.SYSTEM, selection.wireValue(),
                    null, null, null, 0, null, null, java.util.List.of());
        }
        if (selection.direct()) {
            if (!policy.allowDirect()) {
                throw invalidConfig("instance node_download policy disallows direct but has no proxy");
            }
            return new Decision(SOURCE_INSTANCE, Kind.DIRECT, selection.wireValue(),
                    null, null, null, 0, null, null, java.util.List.of());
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
        return new Decision(SOURCE_INSTANCE, Kind.REGISTRY, selection.wireValue(),
                entry.getProxyKey(), entry.getProtocol(), entry.getHost(), entry.getPort(),
                credential == null ? null : credential.username(),
                credential == null ? null : credential.password(),
                entry.getNoProxy());
    }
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
            configError = invalid.getCode() + ": " + invalid.getMessage();
            decision = new Decision(SOURCE_INSTANCE, Kind.DIRECT,
                    policy == null ? null : policy.defaultSelection(),
                    null, null, null, 0, null, null, java.util.List.of());
        }
        ProxyRegistryEntry entry = decision.proxyKey() == null ? null
                : registry.findByProxyKey(decision.proxyKey()).orElse(null);
        return new View(
                decision.source(), decision.selection(), decision.proxyKey(), decision.protocol(),
                decision.host(), decision.port() == 0 ? null : decision.port(),
                entry == null || entry.getCredentialId() == null ? null
                        : entry.getCredentialId().toString(),
                decision.noProxy(), null, systemProxies.environmentSummary(), decision.direct(),
                policy == null ? null : policy.defaultSelection(),
                policy == null ? java.util.List.of() : policy.approvedProxyKeys(),
                policy == null ? null : policy.allowDirect(),
                policy == null ? 0L : policy.revision(), configError);
    }
    public View saveDefault(String actorId, String defaultSelection,
                            java.util.List<String> approvedProxyKeys, Boolean allowDirect) {
        String selection = defaultSelection == null || defaultSelection.isBlank()
                ? ProxySelection.SYSTEM : defaultSelection.trim();
        policies.writeInstancePolicy(actorId, ProxyExitKind.NODE_DOWNLOAD,
                new ProxyPolicyService.InstancePolicyWrite(selection, approvedProxyKeys, allowDirect));
        audit.recordInstanceDurableChange(actorId, "node_download_proxy_write",
                "proxy_instance_policy", ProxyExitKind.NODE_DOWNLOAD.wireName(),
                "default=" + selection + " approved=" + approvedProxyKeys
                        + " allowDirect=" + allowDirect);
        return view();
    }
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
    public TestResult test(String actorId) {
        return test(actorId, null);
    }
    public TestResult test(String actorId, TestCandidate candidate) {
        Decision decision = candidate == null ? resolve() : candidateDecision(candidate);
        if (decision.system()) {
            SystemProxyResolver.Resolved resolved;
            try {
                resolved = systemProxies.resolve(URI.create("http://example.com/"));
            } catch (java.io.IOException failure) {
                throw new CpApiException(HttpStatus.BAD_GATEWAY, NODE_PROXY_CONFIG_INVALID,
                        "System proxy configuration is invalid: " + failure.getMessage(), failure);
            }
            if (!resolved.proxied()) {
                audit.record("instance-mcp", "node_download_proxy", "node_proxy_test",
                        "source=system result=direct");
                return new TestResult("system", null, null, "direct", null, 0L, null);
            }
            decision = new Decision("system", Kind.REGISTRY, "system", null, "http",
                    resolved.host(), resolved.port(), null, null, java.util.List.of());
        }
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
        return new Decision("candidate", Kind.REGISTRY, "candidate", null, protocol,
                candidate.host().trim(), port,
                credential == null ? null : credential.username(),
                credential == null ? null : credential.password(),
                candidate.noProxy() == null ? java.util.List.of() : candidate.noProxy());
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
    private record Credentials(String username, String password) {}
}
