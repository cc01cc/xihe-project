package com.cc01cc.p.xihe.cp.checkpoint;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** task-1946: the retry-after protocol must be observable on the wire, not only in the service. */
class AgentGraphCheckpointControllerTest {

    private AgentGraphCheckpointService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(AgentGraphCheckpointService.class);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new AgentGraphCheckpointController(service))
                .setControllerAdvice(new ProblemDetailsHandler(5000))
                .build();
    }

    @Test
    void aWriteBeforeItsCheckpointPublishesRetryAfterAndTheStableCode() throws Exception {
        UUID threadId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        String body = """
                {
                  "sessionId": "%s",
                  "userId": "%s",
                  "workspaceId": "%s",
                  "checkpointNs": "",
                  "checkpointId": "cp-retry",
                  "taskId": "task-retry",
                  "taskPath": "",
                  "writes": []
                }
                """.formatted(sessionId, userId, workspaceId);
        doThrow(new CpApiException(
                HttpStatus.NOT_FOUND,
                "CHECKPOINT_NOT_VISIBLE_RETRY",
                "Checkpoint row is not visible yet; replay the checkpoint PUT, then retry the write")
                .withExtra(Map.of(
                        "branch", AgentGraphCheckpointService.CheckpointBranch.CHECKPOINT_ROW_MISSING.name(),
                        "retryable", true,
                        "retryAfterMs", 250L)))
                .when(service).putWrites(any(), any());

        mockMvc.perform(post("/internal/v1/agent/checkpoints/{threadId}/writes", threadId)
                        .contentType("application/json")
                        .content(body))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(header().string("X-Request-Id", org.hamcrest.Matchers.notNullValue()))
                .andExpect(jsonPath("$.code").value("CHECKPOINT_NOT_VISIBLE_RETRY"))
                .andExpect(jsonPath("$.branch").value("CHECKPOINT_ROW_MISSING"))
                .andExpect(jsonPath("$.retryable").value(true))
                .andExpect(jsonPath("$.retryAfterMs").value(250));
    }
}
