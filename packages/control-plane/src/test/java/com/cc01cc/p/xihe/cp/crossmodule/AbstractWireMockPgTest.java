package com.cc01cc.p.xihe.cp.crossmodule;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import tools.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.DefaultResponseErrorHandler;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import java.util.Map;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

public abstract class AbstractWireMockPgTest extends AbstractIntegrationTest {
    protected static final WireMockServer wireMock = new WireMockServer(wireMockConfig().dynamicPort());
    static {
        wireMock.start();
    }
    @Autowired
    protected ObjectMapper objectMapper;
    @AfterAll
    static void cleanupWireMock() {
        wireMock.resetAll();
    }
    @BeforeEach
    void setUp() {
        baseUrl = "http://localhost:" + port;
        restClient = new TestRestClient();
        restClient.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(HttpStatusCode statusCode) {
                return statusCode.is5xxServerError();
            }
        });
    }
    protected HttpEntity<?> entityWithAuth(Object body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        return new HttpEntity<>(body, headers);
    }
    protected String registerAndLogin() {
        String email = "test-" + System.currentTimeMillis() + "@test.com";
        String password = TestDataFactory.PASSWORD;
        ResponseEntity<Map> reg = restClient.postForEntity(
                url("/api/v1/auth/register"),
                Map.of("email", email, "password", password, "name", "Test"),
                Map.class);
        Map regBody = reg.getBody();
        if (regBody != null && regBody.containsKey("accessToken")) {
            return (String) regBody.get("accessToken");
        }
        ResponseEntity<Map> login = restClient.postForEntity(
                url("/api/v1/auth/login"),
                Map.of("identifier", email, "password", password),
                Map.class);
        Map loginBody = login.getBody();
        return loginBody != null ? (String) loginBody.get("accessToken") : null;
    }
}
