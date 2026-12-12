package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

class AgentPrincipalPresetGuardTest {
    @Test
    void presetGuardCapCannotBeRewrittenThroughABinding() {
        AgentPrincipalTestSupport.Env env = AgentPrincipalTestSupport.workspaceManager();
        AgentPrincipal guard = AgentPrincipalTestSupport.presetGuard(UUID.randomUUID());
        when(env.availabilityGuard().requireActive(guard.getId())).thenReturn(guard);
        CpApiException refused = assertThrows(CpApiException.class, () -> env.service().setWorkspaceCap(
                UUID.randomUUID().toString(), UUID.randomUUID(), guard.getId(),
                new tools.jackson.databind.ObjectMapper().createArrayNode()));
        assertEquals("GUARD_CAP_IMMUTABLE", refused.getCode());
        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus(),
                "the refusal is a write-side gate, not a parse-side special case");
    }
    @Test
    void userPrincipalCapStaysWritable() {
        AgentPrincipalTestSupport.Env env = AgentPrincipalTestSupport.workspaceManager();
        AgentPrincipal userPrincipal = AgentPrincipalTestSupport.activeUserPrincipal(UUID.randomUUID());
        when(env.availabilityGuard().requireActive(userPrincipal.getId())).thenReturn(userPrincipal);
        RuntimeException laterFailure = assertThrows(RuntimeException.class, () -> env.service()
                .setWorkspaceCap(UUID.randomUUID().toString(), UUID.randomUUID(),
                        userPrincipal.getId(),
                        new tools.jackson.databind.ObjectMapper().createArrayNode()));
        if (laterFailure instanceof CpApiException api) {
            org.junit.jupiter.api.Assertions.assertNotEquals("GUARD_CAP_IMMUTABLE", api.getCode(),
                    "user principals never see the preset gate");
        }
    }
}
