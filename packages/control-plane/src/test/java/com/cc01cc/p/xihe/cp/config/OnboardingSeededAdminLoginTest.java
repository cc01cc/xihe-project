package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reading 2: empty database, switch on ⇒ the seeded administrator exists and can log in.
 *
 * <p>This is also the remedy path in practice: when an operator forgot the switch and the
 * database already booted empty, restarting once with XIHE_SEED_ADMIN=true is the repair. The case
 * runs that in Spring form — same DataSeeder code, same CommandLineRunner, real HTTP login — with
 * the switch value supplied by @TestPropertySource, since process-level env / .env cannot be
 * injected inside the JVM.</p>
 *
 * <p>幂等性由 DataSeeder 自身保证（findByEmail 存在就复用），所以「重启一次」不会造出第二个
 * admin；本类不重复钉那条，它属于既有行为。</p>
 */
@TestPropertySource(properties = {
        "XIHE_WORKSPACE_DOCKER_BACKEND=disabled",
        "cp.bootstrap.seed-admin=true"
})
class OnboardingSeededAdminLoginTest extends AbstractH2Test {

    @Autowired
    private UserRepository users;

    @Test
    void theSwitchSeedsAnAdminThatCanLogIn() {
        assertEquals(1L, users.count(),
                "cp.bootstrap.seed-admin=true on an empty database must create exactly one account");
        assertTrue(users.findByEmail("admin@xihe.local").isPresent(),
                "the seeded account must be admin@xihe.local");

        String bootstrap = restClient.getForObject(url("/api/v1/auth/bootstrap-status"), String.class);
        assertTrue(bootstrap != null && bootstrap.contains("\"initialized\":true"),
                "a seeded instance reports initialized=true (the onboarding path is spent); got: "
                        + bootstrap);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, String> credentials = new LinkedHashMap<>();
        // LoginRequest.identifier takes either shape: an email (contains @) or a username.
        credentials.put("identifier", "admin@xihe.local");
        credentials.put("password", DataSeeder.seededAdminPassword());
        ResponseEntity<String> login = restClient.postForEntity(
                url("/api/v1/auth/login"), new HttpEntity<>(credentials, headers), String.class);

        assertEquals(200, login.getStatusCode().value(),
                "the recovery-path account must actually be usable; body: " + login.getBody());
        assertNotNull(login.getBody());
        assertTrue(login.getBody().contains("\"accessToken\""),
                "login must hand out tokens; body: " + login.getBody());
    }
}
