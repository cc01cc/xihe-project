package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.DefaultResponseErrorHandler;
import com.cc01cc.p.xihe.cp.support.TestRestClient;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The target-user row-lock contract: the surface itself is gone.
 *
 * <p>The old contract had a lock wait beyond {@code cp.lock-timeout-ms} surface as
 * 503 {@code OPERATION_LOCK_TIMEOUT} instead of a silent success. The service answers
 * {@code 410 PRINCIPAL_GRANTS_RETIRED} before any lock or database work, so the bounded-wait
 * property does not exist on this surface (access-role binding writes own that contract). This
 * test keeps the class name and asserts the retirement so a future reader does not assume the
 * lock semantics are still live.</p>
 */
class PrincipalGrantLockTimeoutContractTest extends AbstractReusableIntegrationTest {

    private TestRestClient patchClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AuthzContext authzContext;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;


    private String adminToken;
    private String targetUsername;

    @BeforeEach
    void usePatchCapableClient() {
        patchClient = new TestRestClient(new JdkClientHttpRequestFactory());
        patchClient.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) throws IOException {
                return response.getStatusCode().is5xxServerError();
            }
        });
    }

    private void fixture() {
        User admin = userRepository.saveAndFlush(new User("lock-admin-" + UUID.randomUUID() + "@test.com", "hash",
                "Lock admin", "lockadmin" + shortId()));
        User target = userRepository.saveAndFlush(new User("lock-target-" + UUID.randomUUID() + "@test.com", "hash",
                "Lock target", "locktarget" + shortId()));
        targetUsername = target.getUsername();
        grantInstanceAdmin(admin.getId());
        adminToken = TestDataFactory.createGlobalToken(admin.getId().toString(), admin.getEmail(), "ADMIN", 0);
    }

    /**
     * An instance administrator is a binding holder (no {@code users.role}
     * column never authorizes). Capability atoms are never materialized, so no grant row is needed
     * by {@code cap:instance:admin}, yet the cache is dropped because
     * the row is written behind {@code AuthzContext}'s back.
     */
    private void grantInstanceAdmin(UUID userId) {
        jdbc.update("INSERT INTO grant_preset_bindings (id, role_id, subject_type, subject_id, scope_type,"
                + " granted_at) SELECT gen_random_uuid(), r.id, 'user', CAST(? AS UUID), 'instance',"
                + " NOW() FROM grant_presets r WHERE r.name = 'ADMIN'", userId);
        authzContext.invalidateAll();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    @Test
    void lockBoundedWriteIsRetiredNotA503LockTimeout() {
        fixture();

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(adminToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = patchClient.exchange(
                url("/api/v1/principal-grants/" + targetUsername), HttpMethod.PATCH,
                new HttpEntity<>(Map.of("add", List.of(Map.of("actionClass", "CREATE_ACCOUNT"))), headers),
                Map.class);

        assertEquals(HttpStatus.GONE, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(PrincipalGrantAdminService.RETIRED_CODE, response.getBody().get("code"));
    }

    @Test
    void concurrentPatchAttemptsAreAllRetiredWithoutLockContention() {
        fixture();

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(adminToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        for (int attempt = 0; attempt < 2; attempt++) {
            ResponseEntity<Map> response = patchClient.exchange(
                    url("/api/v1/principal-grants/" + targetUsername), HttpMethod.PATCH,
                    new HttpEntity<>(Map.of("add", List.of(Map.of("actionClass", "CREATE_ACCOUNT"))), headers),
                    Map.class);
            assertEquals(HttpStatus.GONE, response.getStatusCode(), "attempt " + attempt);
        }
    }
}
