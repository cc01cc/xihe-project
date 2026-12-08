package com.cc01cc.p.xihe.cp.crossmodule;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * task-1736: /api/v1/models is CP-owned. It must never call the Agent's
 * internal model endpoints, even when the caller has no visible connection.
 */
class AgentModelsIntegrationTest extends AbstractWireMockPgTest {

    private String token;

    @BeforeEach
    void setUp() {
        super.setUp();
        token = registerAndLogin();
    }

    @Test
    void modelListIsCpOwnedAndDoesNotCallAgent() {
        ResponseEntity<Map> response = restClient.exchange(
                url("/api/v1/models"),
                HttpMethod.GET,
                entityWithAuth(null, token),
                Map.class);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        wireMock.verify(0, getRequestedFor(urlEqualTo("/internal/v1/agent/models")));
    }

    @Test
    void modelListWithoutAuthReturns401() {
        // AbstractWireMockPgTest's shared client treats only 5xx as errors, so a thrown exception
        // cannot prove the refusal. Assert the raw response instead.
        ResponseEntity<String> response = restClient.exchange(
                url("/api/v1/models"), HttpMethod.GET, null, String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
    }
}
