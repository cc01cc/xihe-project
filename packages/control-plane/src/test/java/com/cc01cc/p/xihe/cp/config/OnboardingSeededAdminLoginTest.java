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
