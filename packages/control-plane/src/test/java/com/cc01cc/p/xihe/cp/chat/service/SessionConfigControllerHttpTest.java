package com.cc01cc.p.xihe.cp.chat.service;


import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.SessionConfigWriteGuard;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * task-1877: the reset face is a DELETE on the same session-config route, with the same digest
 * precondition and the same write guard as PATCH. These tests pin the wire contract (status +
 * Problem code), not the service internals.
 */
class SessionConfigControllerHttpTest {

    private static final String USER = "user-1";
    private static final String WS = "ws-1";
    private static final String SESSION = UUID.randomUUID().toString();
    private static final String KEY = "agent-config.runMaxTurns";

    private final SessionService sessions = mock(SessionService.class);
    private final SessionConfigWriteService writes = mock(SessionConfigWriteService.class);
    private final SessionConfigWriteGuard guard = mock(SessionConfigWriteGuard.class);
    private final ObjectMapper json = new ObjectMapper();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new SessionConfigController(
            sessions, writes, guard, json)).build();

    @BeforeEach
    void tenant() {
        TenantContext.setUserId(USER);
        TenantContext.setWorkspaceId(WS);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void missingIfMatchIsA400BeforeTheGuardOrAnyWrite() throws Exception {
        mvc.perform(delete("/api/v1/sessions/{sessionId}/config/{key}", SESSION, KEY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void staleDigestIsAConflictWithTheSameCodeAsPatch() throws Exception {
        when(writes.reset(eq(SESSION), eq(KEY), eq(USER), anyString()))
                .thenThrow(new CpApiException(HttpStatus.CONFLICT, "SESSION_CONFIG_CONFLICT",
                        "changed concurrently"));
        mvc.perform(delete("/api/v1/sessions/{sessionId}/config/{key}", SESSION, KEY)
                        .header("If-Match", "\"stale\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SESSION_CONFIG_CONFLICT"));
    }

    @Test
    void authorizedResetReturnsTheNewlyRenderedSnapshot() throws Exception {
        ObjectNode inherited = json.createObjectNode().put("digest", "inherited-digest");
        when(writes.reset(eq(SESSION), eq(KEY), eq(USER), eq("current")))
                .thenReturn(inherited);
        mvc.perform(delete("/api/v1/sessions/{sessionId}/config/{key}", SESSION, KEY)
                        .header("If-Match", "\"current\""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.digest").value("inherited-digest"));
        verify(guard).require(USER, WS, SESSION);
    }

    @Test
    void aRefusedWriteIsSurfacedAsItsOwnProblem() throws Exception {
        doThrow(new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "no atom"))
                .when(guard).require(any(), any(), any());
        mvc.perform(delete("/api/v1/sessions/{sessionId}/config/{key}", SESSION, KEY)
                        .header("If-Match", "current"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
}
