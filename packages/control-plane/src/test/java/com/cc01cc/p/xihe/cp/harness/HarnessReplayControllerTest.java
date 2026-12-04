package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** True HTTP binding for the harness replay controller. */
class HarnessReplayControllerTest {

    private static final String OWNER = UUID.randomUUID().toString();
    private static final UUID WORKSPACE = UUID.randomUUID();

    private HarnessReplayService replay;
    private RequesterAuthority authority;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        TenantContext.clear();
        TenantContext.setUserId(OWNER);
        TenantContext.setWorkspaceId(WORKSPACE.toString());
        replay = mock(HarnessReplayService.class);
        authority = mock(RequesterAuthority.class);
        mvc = MockMvcBuilders
                .standaloneSetup(new HarnessReplayController(replay, authority))
                .setControllerAdvice(new ProblemDetailsHandler(5_000))
                .build();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void returnsProjectionSummaryForCurrentTenantWorkspace() throws Exception {
        when(replay.replay(any(), any(), any())).thenReturn(
                new HarnessReplayService.ReplayResult(
                        "root", "dsh.session", 4, "hash", 1, 2, 3, 1, 1, 1, 2));

        mvc.perform(post("/api/v1/harness/sessions/root/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceSessionId").value("root"))
                .andExpect(jsonPath("$.projectionHash").value("hash"))
                .andExpect(jsonPath("$.frameCount").value(2));

        verify(replay).replay(WORKSPACE, "root", OWNER);
        verify(authority).requireActionAtom(ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT);
    }

    @Test
    void missingWorkspaceContextIsBadRequest() throws Exception {
        TenantContext.setWorkspaceId(null);

        mvc.perform(post("/api/v1/harness/sessions/root/replay"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("WORKSPACE_CONTEXT_REQUIRED"));
    }

    @Test
    void invalidWorkspaceContextIsBadRequest() throws Exception {
        TenantContext.setWorkspaceId("not-a-uuid");

        mvc.perform(post("/api/v1/harness/sessions/root/replay"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_WORKSPACE_ID"));
    }

    @Test
    void missingPrincipalIsUnauthorized() throws Exception {
        TenantContext.setUserId(null);

        mvc.perform(post("/api/v1/harness/sessions/root/replay"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHORIZATION_REQUIRED"));
    }

    @Test
    void missingWriteAtomIsForbidden() throws Exception {
        doThrow(new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                "action atom is not held"))
                .when(authority).requireActionAtom(any());

        mvc.perform(post("/api/v1/harness/sessions/root/replay"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void rawMissingIsConflict() throws Exception {
        when(replay.replay(any(), any(), any())).thenThrow(
                new HarnessReplayException("HARNESS_RAW_MISSING", "no raw snapshot"));

        mvc.perform(post("/api/v1/harness/sessions/root/replay"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HARNESS_RAW_MISSING"));
    }

    @Test
    void replayMismatchIsConflict() throws Exception {
        when(replay.replay(any(), any(), any())).thenThrow(
                new HarnessReplayException("HARNESS_REPLAY_MISMATCH", "frame 1 hash"));

        mvc.perform(post("/api/v1/harness/sessions/root/replay"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HARNESS_REPLAY_MISMATCH"));
    }
}
