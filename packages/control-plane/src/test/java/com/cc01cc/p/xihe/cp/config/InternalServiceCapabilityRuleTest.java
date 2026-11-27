package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * task-1255 W1: {@code /internal/v1/**} judges the capability, not the role name.
 *
 * <p>Both producers ({@link InternalTokenFilter} and the per-run credential) grant
 * {@code cap:internal_service} alongside the legacy role, so moving the URL rule to
 * {@code hasAuthority(CAP_INTERNAL_SERVICE)} has to be invisible to callers. These two readings are
 * the counter-proof the card asks for; the run-token half stays covered by
 * {@code McpProxyRunContextTest} and {@code AgentRunTokenServiceTest}.</p>
 */
class InternalServiceCapabilityRuleTest extends AbstractIntegrationTest {

    private static final String INTERNAL_TOKEN = "dev-token-not-secure";

    private ResponseEntity<Map> heartbeat(String bearer) {
        HttpHeaders headers = new HttpHeaders();
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.exchange(url("/internal/v1/runtime/heartbeat"), HttpMethod.POST,
                new HttpEntity<>(Map.of("deviceId", "w1-cap-rule", "status", "READY"), headers),
                Map.class);
    }

    @Test
    void serviceTokenStillReachesTheInternalSurface() {
        assertEquals(HttpStatus.OK.value(), heartbeat(INTERNAL_TOKEN).getStatusCode().value(),
                "cap:internal_service (granted with ROLE_INTERNAL_SERVICE by InternalTokenFilter)"
                        + " still passes the /internal/v1/** rule after task-1255 W1");
    }

    @Test
    void noCredentialIsRejectedOnTheInternalSurface() {
        assertEquals(HttpStatus.UNAUTHORIZED.value(), heartbeat(null).getStatusCode().value(),
                "the /internal/v1/** rule is not permitAll: an anonymous call must never reach the handler");
    }
}