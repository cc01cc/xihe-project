package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.workspace.WorkspaceTerminalLifecyclePort;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

@SpringBootTest(classes = TerminalProjectionContextTest.ProjectionApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("h2")
class TerminalProjectionContextTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = TerminalSandbox.class)
    @EnableJpaRepositories(basePackageClasses = TerminalSandboxRepository.class)
    @Import(TerminalSandboxRegistry.class)
    static class ProjectionApplication {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }
    @Autowired
    private TerminalSandboxRegistry registry;
    @Autowired
    private WorkspaceTerminalLifecyclePort projection;
    @Autowired
    private TerminalSandboxRepository repository;
    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Test
    void contextDiscoversProjectionRepositoryAndEntity() {
        assertSame(registry, projection);
        assertNotNull(repository);
        assertNotNull(entityManagerFactory.getMetamodel().entity(TerminalSandbox.class));
    }
}
