package com.cc01cc.p.xihe.cp.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.credentials.CredentialService;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryRepository;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * task-1990 real coverage: an HTTP proxy that demands Basic authentication, a 407 → 200
 * transition with the persisted key_pair credential, a saveEntryAndDefault that rolls back the
 * registry row when the policy write fails, and an audit that never contains the secret value.
 */
class NodeDownloadProxyAuthTest extends AbstractIntegrationTest {

    private static final String ACTOR = "00000000-0000-0000-0000-000000000001";

    @Autowired NodeDownloadProxyResolver resolver;
    @Autowired ProxyRegistryRepository registry;
    @Autowired CredentialService credentialService;
    @Autowired CredentialRepository credentialRepository;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean AuditLogger auditLogger;

    private HttpServer proxy;
    private final Map<String, Integer> hits = new ConcurrentHashMap<>();
    private final List<UUID> seeded = new java.util.ArrayList<>();
    private final List<String> seededKeys = new java.util.ArrayList<>();
    private String expectedAuthorization;

    @BeforeEach
    void startAuthenticatingProxy() throws IOException {
        hits.clear();
        jdbc.update("INSERT INTO users (id, email, password_hash, username, status)"
                        + " VALUES (?, ?, 'x', 'proxy-auth-test', 'ACTIVE')"
                        + " ON CONFLICT (id) DO NOTHING",
                UUID.fromString(ACTOR), "proxy-auth-test@example.test");
        expectedAuthorization = "Basic " + Base64.getEncoder().encodeToString(
                "proxy-user:proxy-secret".getBytes(StandardCharsets.UTF_8));
        proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            String authorization = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
            hits.merge("requests", 1, Integer::sum);
            if (expectedAuthorization.equals(authorization)) {
                hits.merge("authenticated", 1, Integer::sum);
                reply(exchange, 200);
            } else {
                exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"xihe\"");
                reply(exchange, 407);
            }
        });
        proxy.start();
    }

    @AfterEach
    void stopProxy() {
        org.mockito.Mockito.reset(auditLogger);
        if (proxy != null) {
            proxy.stop(0);
            proxy = null;
        }
        seededKeys.forEach(key -> registry.findByProxyKey(key)
                .ifPresent(row -> registry.delete(row)));
        seededKeys.clear();
        seeded.forEach(id -> credentialRepository.findById(id)
                .ifPresent(row -> credentialRepository.deleteById(row.getId())));
        seeded.clear();
        jdbc.update("DELETE FROM proxy_instance_policy WHERE exit_kind = 'node_download'");
        jdbc.update("INSERT INTO proxy_instance_policy (exit_kind, default_selection,"
                + " approved_proxy_keys, allow_direct) VALUES"
                + " ('node_download', 'direct', '{}', TRUE)");
    }

    @Test
    void theResolvedKeyPairCredentialAuthenticatesAgainstARealBasicProxy() throws Exception {
        UUID credentialId = seedKeyPairCredential();
        String key = "basic-" + UUID.randomUUID();
        seededKeys.add(key);
        NodeDownloadProxyResolver.View saved = resolver.saveEntryAndDefault(ACTOR,
                key, key, "http", "127.0.0.1", proxy.getAddress().getPort(),
                credentialId.toString(), List.of());

        assertEquals(key, saved.proxyKey());
        NodeDownloadProxyResolver.Decision decision = resolver.resolve();
        assertEquals("proxy-user", decision.username());
        assertEquals("proxy-secret", decision.password());

        // Anonymous request first: the proxy answers 407 and the JDK authenticator retries with
        // the persisted key_pair credential. Only the retried request may reach the origin.
        var client = NodeHttpSupport.newHttpClient(decision);
        var response = client.send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://example.invalid/"))
                .timeout(java.time.Duration.ofSeconds(10)).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertEquals(200, response.statusCode());
        assertTrue(hits.getOrDefault("authenticated", 0) >= 1,
                "the proxy must have accepted the credential-bearing retry");
    }

    @Test
    void aMissingCredentialStillReachesTheProxyButIsRejectedAsAnonymous() throws Exception {
        String key = "anon-" + UUID.randomUUID();
        seededKeys.add(key);
        resolver.saveEntryAndDefault(ACTOR, key, key, "http", "127.0.0.1",
                proxy.getAddress().getPort(), null, List.of());

        var response = NodeHttpSupport.newHttpClient(resolver.resolve()).send(
                java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://example.invalid/"))
                        .timeout(java.time.Duration.ofSeconds(10)).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.discarding());

        assertEquals(407, response.statusCode());
        assertEquals(0, hits.getOrDefault("authenticated", 0));
    }

    @Test
    void savingTheEntryAndThePolicyIsOneTransaction() {
        String key = "rollback-" + UUID.randomUUID();
        String credentialId = seedKeyPairCredential().toString();
        // The policy write runs after the registry insert. Injecting a failure into its audit row
        // proves the registry row rolled back instead of surviving as a half-written entry.
        org.mockito.Mockito.doThrow(new IllegalStateException("injected policy audit failure"))
                .when(auditLogger)
                .recordDurableChange(org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.eq("proxy_instance_policy_write"),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());

        assertThrows(IllegalStateException.class, () -> resolver.saveEntryAndDefault(ACTOR,
                key, key, "http", "127.0.0.1", proxy.getAddress().getPort(), credentialId,
                List.of()));

        assertTrue(registry.findByProxyKey(key).isEmpty(),
                "the registry row must roll back with the failed policy write");
        assertEquals("direct", instanceDefault());
    }

    @Test
    void theAuditDetailNeverCarriesTheCredentialValue() {
        UUID credentialId = seedKeyPairCredential();
        String key = "audit-" + UUID.randomUUID();
        seededKeys.add(key);
        resolver.saveEntryAndDefault(ACTOR, key, key, "http", "127.0.0.1",
                proxy.getAddress().getPort(), credentialId.toString(), List.of());
        resolver.test(ACTOR);

        List<String> details = jdbc.queryForList(
                "SELECT details FROM audit_logs WHERE action IN"
                        + " ('node_download_proxy_write','proxy_instance_policy_write')",
                String.class);
        assertTrue(details.stream().noneMatch(detail -> detail != null
                        && (detail.contains("proxy-secret") || detail.contains("proxy-user"))),
                "audit details must keep credential values out");
    }

    private UUID seedKeyPairCredential() {
        Credential created = credentialService.create(new CredentialService.CreateRequest(
                Credential.OWNER_INSTANCE, null, "proxy-basic-" + UUID.randomUUID(),
                Credential.KIND_KEY_PAIR, Credential.TIER_LEASE,
                CredentialService.SecretPayload.ofKeyPair("proxy-user", "proxy-secret")),
                ACTOR);
        seeded.add(created.getId());
        return created.getId();
    }

    private String instanceDefault() {
        return jdbc.queryForObject("SELECT default_selection FROM proxy_instance_policy"
                + " WHERE exit_kind = 'node_download'", String.class);
    }

    private static void reply(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }
}
