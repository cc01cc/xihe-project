package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * task-1803: agent-config is a mixed domain. Runtime keys participate in the merged
 * effective view, while per-layer template lists and undeclared rows do not.
 */
class AgentConfigEffectiveTest extends AbstractIntegrationTest {

    @Autowired
    private ConfigService configService;

    @Autowired
    private ConfigJpaRepository configRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Test
    void effectiveMergesRuntimeKeysAndExcludesNonEffectiveKeys() {
        ResponseEntity<Map> registration = restClient.postForEntity(
                url("/api/v1/auth/register"),
                Map.of("email", "agent-config-effective-" + System.nanoTime() + "@test.com",
                        "password", TestDataFactory.PASSWORD, "name", "AgentConfigEffective"),
                Map.class);
        assertEquals(HttpStatus.CREATED, registration.getStatusCode());
        String accessToken = (String) registration.getBody().get("accessToken");
        String userId = jwtTokenProvider.getUserIdFromToken(accessToken);
        UUID user = UUID.fromString(userId);
        UUID workspace = workspaceFixture
                .createOwnedWorkspace("Agent config effective", userId)
                .getId();

        configService.putLayer("instance", "agent-config",
                Map.of("runMaxTurns", "25", "presets", "[]", "templates", "[]"),
                "admin", null, null);
        configService.putLayer("user", "agent-config",
                Map.of("runMaxTurns", "10", "templates", "[]"),
                "user", user, null);
        configService.putLayer("workspace", "agent-config",
                Map.of("runMaxTurns", "5", "presets", "[]"),
                "user", null, workspace);
        ConfigEntity unknown = new ConfigEntity();
        unknown.setLayer("workspace");
        unknown.setWorkspaceId(workspace);
        unknown.setDomain("agent-config");
        unknown.setConfigKey("notDeclared");
        unknown.setConfigValue("ignored");
        unknown.setUpdatedBy("tester");
        configRepository.save(unknown);

        ConfigService.EffectiveConfig instance =
                configService.effective("agent-config", null, null);
        ConfigService.EffectiveConfig userEffective =
                configService.effective("agent-config", user, null);
        ConfigService.EffectiveConfig workspaceEffective =
                configService.effective("agent-config", user, workspace);

        assertEquals("25", instance.entries().get("runMaxTurns"));
        assertEquals("10", userEffective.entries().get("runMaxTurns"));
        assertEquals("5", workspaceEffective.entries().get("runMaxTurns"));
        assertEquals("workspace", workspaceEffective.source());
        for (ConfigService.EffectiveConfig effective :
                List.of(instance, userEffective, workspaceEffective)) {
            assertFalse(effective.entries().containsKey("presets"));
            assertFalse(effective.entries().containsKey("templates"));
            assertFalse(effective.entries().containsKey("notDeclared"));
        }
    }
}
