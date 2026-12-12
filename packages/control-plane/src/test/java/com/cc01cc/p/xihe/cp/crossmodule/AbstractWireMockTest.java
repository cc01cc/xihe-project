package com.cc01cc.p.xihe.cp.crossmodule;

import tools.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.DefaultResponseErrorHandler;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import java.util.Map;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("h2")
@org.springframework.test.context.TestPropertySource(
        properties = "XIHE_WORKSPACE_DOCKER_BACKEND=disabled")
public abstract class AbstractWireMockTest {
    protected static final WireMockServer wireMock = new WireMockServer(wireMockConfig().dynamicPort());
    static {
        wireMock.start();
    }
    @LocalServerPort
    private int cpPort;
    @Autowired
    protected com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService;
    protected void bindPrimaryParticipant(String sessionId, String agentPrincipalId) {
        sessionParticipantService.ensureDefaultToParticipant(
                java.util.UUID.fromString(sessionId), agentPrincipalId);
    }
    @Autowired
    void initChatBindingCredentialService(
            com.cc01cc.p.xihe.cp.credentials.CredentialService credentialService) {
        com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport.setCredentialService(credentialService);
    }
    @Autowired
    protected ObjectMapper objectMapper;
    protected TestRestClient restClient;
    protected String baseUrl;
    @AfterAll
    static void cleanupWireMock() {
        wireMock.resetAll();
    }
    @BeforeEach
    void setUp() {
        baseUrl = "http://localhost:" + cpPort;
        restClient = new TestRestClient();
        restClient.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(HttpStatusCode statusCode) {
                return statusCode.is5xxServerError();
            }
        });
    }
    protected String url(String path) {
        return baseUrl + path;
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
