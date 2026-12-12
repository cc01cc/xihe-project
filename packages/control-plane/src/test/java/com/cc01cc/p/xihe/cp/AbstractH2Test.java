package com.cc01cc.p.xihe.cp;

import com.cc01cc.p.xihe.cp.support.TestRestClient;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

// This lane is NOT a merge-safety net — it is kept only for the
// 56 classes whose fixtures live entirely inside JPA-created tables. The org_units family (V162–V167)
// has no entity, so create-drop cannot build it: RequesterAuthority's org-unit lookup throws, every
// atom resolves to the empty set, and instance-scope gates answer 403 while 404s appear where a
// caller is really visible. Eight such classes were moved to AbstractIntegrationTest; new tests that
// touch action atoms (instance or workspace scope) or org units belong on the PostgreSQL lane.
// Scope of the defect, precisely: only action atoms fall back to the empty set — capability atoms
// (AuthzContext, backed by access_grant_preset_bindings / access_grant_preset_atoms) and workspace roles
// (workspace_members) are JPA tables and keep their normal meaning on H2.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("h2")
// See AbstractWireMockTest — `.env.dev` sets the frozen default as a system property,
// while the H2 lane needs the docker workspace backend available for its workspace fixtures.
// 现值 = disabled（docker 后端冻结）；上一句是可选路径的口径。
@org.springframework.test.context.TestPropertySource(
        properties = "XIHE_WORKSPACE_DOCKER_BACKEND=disabled")
// The AFTER_CLASS @DirtiesContext stays here: the H2 lane uses one fixed in-memory database name
// (`application-h2.properties`), so any class that closes the shared context runs
// `ddl-auto=create-drop` and drops the tables for every other class. Measured on the full shard:
// removing the annotation produced 50 `Table "users" not found (this database is empty)` errors, and
// a per-context database name only moved the failure to fixed-id fixtures colliding on unique
// constraints in the shared schema. Prerequisites before anyone tries again: (1) audit the whole
// lane for fixed-id fixtures and make them random; (2) make the H2 database name per-context;
// (3) only then drop this annotation. The payoff is a few seconds per class, not worth a lane
// that fails only in some orders. Do not remove the annotation without those three steps.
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
