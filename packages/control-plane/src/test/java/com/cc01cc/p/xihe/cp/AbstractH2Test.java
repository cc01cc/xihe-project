package com.cc01cc.p.xihe.cp;

import com.cc01cc.p.xihe.cp.support.TestRestClient;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("h2")
@org.springframework.test.context.TestPropertySource(
        properties = "XIHE_WORKSPACE_DOCKER_BACKEND=disabled")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class AbstractH2Test {
    @LocalServerPort
    protected int port;
    @org.springframework.beans.factory.annotation.Autowired
    protected com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService;
    protected void bindPrimaryParticipant(String sessionId, String agentPrincipalId) {
        sessionParticipantService.ensureDefaultToParticipant(
                java.util.UUID.fromString(sessionId), agentPrincipalId);
    }
    @org.springframework.beans.factory.annotation.Autowired
    void initChatBindingCredentialService(
            com.cc01cc.p.xihe.cp.credentials.CredentialService credentialService) {
        com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport.setCredentialService(credentialService);
    }
    protected TestRestClient restClient;
    public String baseUrl;
    @BeforeEach
    void setUp() {
        this.baseUrl = "http://localhost:" + port;
        this.restClient = new TestRestClient();
        this.restClient.setFailOnServerErrorsOnly();
    }
    protected String url(String path) {
        return baseUrl + path;
    }
}
