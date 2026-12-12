package com.cc01cc.p.xihe.cp;

import com.cc01cc.p.xihe.cp.integration.TestDatabaseProvider;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.support.ReusableContextSupport;
import com.cc01cc.p.xihe.cp.support.ReusableTestContextConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({ReusableTestContextConfiguration.class,
        com.cc01cc.p.xihe.cp.support.TestEgressConfiguration.class})
@TestPropertySource(properties = "XIHE_WORKSPACE_DOCKER_BACKEND=disabled")
public abstract class AbstractReusableIntegrationTest {
    private static final Set<String> LOGGED_CLASSES = ConcurrentHashMap.newKeySet();
    private static volatile com.cc01cc.p.xihe.cp.support.ReusableTestDatabaseRouting reusableRouting;
    @LocalServerPort
    protected int port;
    @Autowired
    protected SessionParticipantService sessionParticipantService;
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
    void initReusableRouting(
            com.cc01cc.p.xihe.cp.support.ReusableTestDatabaseRouting routing) {
        reusableRouting = routing;
    }
    @Autowired
    void reRegisterRootBranchBinder(
            com.cc01cc.p.xihe.cp.chat.service.BranchPathService branchPathService) {
        com.cc01cc.p.xihe.cp.chat.entity.RootBranchBinder.register(branchPathService::ensureRootBranchId);
    }
    protected String baseUrl;
    protected TestRestClient restClient;
    @BeforeEach
    void bindClassDatabaseAndRestClient(TestInfo testInfo) {
        String testClass = testInfo.getTestClass().map(Class::getName).orElse("?");
        ReusableContextSupport.bind(testClass);
        if (reusableRouting != null) {
            reusableRouting.prepareSeedSnapshot();
        }
        if (LOGGED_CLASSES.add(testClass)) {
            System.out.println("[test-db] reuse class=" + testClass
                    + " key=" + testClass + " (routing target created lazily)");
            System.out.println("[test-db] reuse database=" + TestDatabaseProvider.lastDatabaseName());
        }
        baseUrl = "http://localhost:" + port;
        restClient = new TestRestClient();
        restClient.setLenientStatusHandling(true);
    }
    protected String url(String path) {
        return baseUrl + path;
    }
    @AfterAll
    static void releaseReuseKey(TestInfo testInfo) {
        String testClass = testInfo.getTestClass().map(Class::getName).orElse(null);
        try {
            com.cc01cc.p.xihe.cp.support.ReusableTestDatabaseRouting routing = reusableRouting;
            if (routing != null) {
                routing.closeTarget(testClass);
            }
        } finally {
            ReusableContextSupport.unbind();
        }
    }
}
