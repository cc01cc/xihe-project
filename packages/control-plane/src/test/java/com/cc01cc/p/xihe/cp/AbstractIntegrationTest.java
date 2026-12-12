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

/**
 * PostgreSQL 集成测试基类。
 *
 * <p>数据源是
 * {@link TestDatabaseProvider} 的 <b>JVM 级单例容器 + 每类克隆 Flyway 迁移后的模板库</b>：
 * 每个类仍然拿到<b>一个全新的、完成 Flyway 迁移的、带种子的独立数据库</b>，因此
 * "空数据断言"与"迁移种子依赖"两类隔离假设**逐项成立**；容器启停与 Flyway 全量迁移
 * 从"每类一次"降到"每 JVM 一次"。
 *
 * <p>{@code @DirtiesContext(AFTER_CLASS)} **刻意保留**：context 复用会引入 Hikari 指向重建库、
 * {@code @Scheduled} 跨类运行与自声明 dirties 类等语义变化，不在本基类范围内。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(
        com.cc01cc.p.xihe.cp.support.TestEgressConfiguration.class)
// The PG integration lane exercises the docker workspace backend (jobs/materialize/
// imports). `.env.dev` carries the production default (disabled) and the dotenv loader writes it as
// a system property, which outranks application-test.properties; an inlined test property outranks
// both. The frozen-by-default contract itself is asserted by WorkspaceBackendPolicyTest.
// 现值 = disabled（docker 后端冻结）；上一句描述的是可选的 docker 后端路径。
@org.springframework.test.context.TestPropertySource(
        properties = "XIHE_WORKSPACE_DOCKER_BACKEND=disabled")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class AbstractIntegrationTest {

    /**
     * 每类一个克隆库：{@code CREATE DATABASE xihe_t_it_NNN TEMPLATE xihe_cp_tpl}。
     * 上下文创建时调用一次（{@code @DirtiesContext(AFTER_CLASS)} ⇒ 每类恰好一次）。
     */
    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        TestDatabaseProvider.DatabaseRef database = TestDatabaseProvider.migratedDatabase("it");
        registry.add("spring.datasource.url", database::jdbcUrl);
        registry.add("spring.datasource.username", database::username);
        registry.add("spring.datasource.password", database::password);
        registry.add("spring.datasource.driver-class-name", TestDatabaseProvider::driverClassName);
    }

    /** 每个类只打印一次"类 → 库名"映射：失败后可直接进垃圾桶容器查该类的现场。 */
    private static final Set<String> LOGGED_CLASSES = ConcurrentHashMap.newKeySet();

    @LocalServerPort
    protected int port;

    @org.springframework.beans.factory.annotation.Autowired
    protected SessionParticipantService sessionParticipantService;

    /**
     * Seed the PRIMARY participant for a fixture that bypasses
     * {@code POST /api/v1/sessions}. The product resolves every chat/authorization path through
     * this row; {@code sessions.agent_principal_id} does not exist, so a Session built straight from
     * the repository with only a snapshot is not a valid agent Session.
     */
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
