package com.cc01cc.p.xihe.cp;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(
        com.cc01cc.p.xihe.cp.support.TestEgressConfiguration.class)
@org.springframework.test.context.TestPropertySource(
        properties = "XIHE_WORKSPACE_DOCKER_BACKEND=disabled")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class AbstractIntegrationTest {
    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        TestDatabaseProvider.DatabaseRef database = TestDatabaseProvider.migratedDatabase("it");
        registry.add("spring.datasource.url", database::jdbcUrl);
        registry.add("spring.datasource.username", database::username);
        registry.add("spring.datasource.password", database::password);
        registry.add("spring.datasource.driver-class-name", TestDatabaseProvider::driverClassName);
    }
    private static final Set<String> LOGGED_CLASSES = ConcurrentHashMap.newKeySet();
    @LocalServerPort
    protected int port;
    @org.springframework.beans.factory.annotation.Autowired
    protected SessionParticipantService sessionParticipantService;
    protected void bindPrimaryParticipant(String sessionId, String agentPrincipalId) {
        sessionParticipantService.ensureDefaultToParticipant(
                java.util.UUID.fromString(sessionId), agentPrincipalId);
    }
    @org.springframework.beans.factory.annotation.Autowired
    void initChatBindingCredentialService(
            com.cc01cc.p.xihe.cp.credentials.CredentialService credentialService) {
        com.cc01cc.p.xihe.cp.chat.ChatBindingTestSupport.setCredentialService(credentialService);
    }
    protected String baseUrl;
    protected TestRestClient restClient;
    @BeforeEach
    void initRestClient(TestInfo testInfo) {
        String testClass = testInfo.getTestClass().map(Class::getName).orElse("?");
        if (LOGGED_CLASSES.add(testClass)) {
            System.out.println("[test-db] class=" + testClass
                    + " database=" + TestDatabaseProvider.lastDatabaseName());
        }
        baseUrl = "http://localhost:" + port;
        restClient = new TestRestClient();
        restClient.setFailOnServerErrorsOnly();
    }
    protected String url(String path) {
        return baseUrl + path;
    }
}
