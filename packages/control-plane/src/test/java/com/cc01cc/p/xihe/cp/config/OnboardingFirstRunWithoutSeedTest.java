package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestPropertySource(properties = {
        "XIHE_WORKSPACE_DOCKER_BACKEND=disabled",
        "cp.bootstrap.seed-admin=false"
})
class OnboardingFirstRunWithoutSeedTest extends AbstractH2Test {
    @Autowired
    private UserRepository users;
    @Test
    void anEmptyDatabaseWithTheSwitchOffHasNoAccountAndReportsUninitialized() {
        assertEquals(0L, users.count(),
                "a fresh installation must start with zero accounts when the switch is off");
        assertTrue(users.findByEmail("admin@xihe.local").isEmpty(),
                "the convenience admin must not be seeded while cp.bootstrap.seed-admin=false");
        String body = restClient.getForObject(url("/api/v1/auth/bootstrap-status"), String.class);
        assertTrue(body != null && body.contains("\"initialized\":false"),
                "bootstrap-status must report initialized=false so the UI enters /onboarding; got: " + body);
    }
}
