package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.RunTokenContext;
import com.cc01cc.p.xihe.cp.chat.intersession.InterSessionMessageInternalController;
import com.cc01cc.p.xihe.cp.chat.intersession.InterSessionMessageService;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InterSessionMessageInternalControllerTest {

    private static final String RUN = "11111111-1111-4111-8111-111111111111";
    private static final String TARGET = "22222222-2222-4222-8222-222222222222";
    private static final String SOURCE = "33333333-3333-4333-8333-333333333333";
    private static final String ROOT = "44444444-4444-4444-8444-444444444444";

    private final InterSessionMessageService messages = mock(InterSessionMessageService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
                    new InterSessionMessageInternalController(messages))
            .setControllerAdvice(new ProblemDetailsHandler(5_000))
            .build();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void sendDerivesActorFromTheRunAndReturnsTheCreatedRow() throws Exception {
        when(messages.sendFromRun(RUN, TARGET, "progress")).thenReturn(row("progress"));

        mvc.perform(post("/internal/v1/chat/runs/{runId}/inter-session-messages", RUN)
                        .contentType("application/json")
                        .content("{\"targetSessionId\":\"" + TARGET + "\",\"body\":\"progress\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.toSessionId").value(TARGET))
                .andExpect(jsonPath("$.contextEligible").value(false));
        verify(messages).sendFromRun(RUN, TARGET, "progress");
    }

    @Test
    void listAndInjectStayRunScoped() throws Exception {
        when(messages.listForRun(RUN, 20)).thenReturn(List.of(row("pull me")));
        when(messages.markInjectedForRun(RUN, "55555555-5555-4555-8555-555555555555")).thenReturn(true);

        mvc.perform(get("/internal/v1/chat/runs/{runId}/inter-session-messages", RUN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].contextEligible").value(false));
        mvc.perform(post("/internal/v1/chat/runs/{runId}/inter-session-messages/{messageId}/inject",
                        RUN, "55555555-5555-4555-8555-555555555555"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.injected").value(true));
    }

    @Test
    void runScopedTokenCannotOperateAnotherRun() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(AgentRunTokenAuthentication.of(
                new RunTokenContext(UUID.randomUUID(), UUID.fromString(RUN), UUID.randomUUID(),
                        UUID.randomUUID(), null)));

        mvc.perform(get("/internal/v1/chat/runs/{runId}/inter-session-messages",
                        "66666666-6666-4666-8666-666666666666"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("RUN_CONTEXT_MISMATCH"));
        verifyNoInteractions(messages);
    }

    private static InterSessionMessageService.MessageRow row(String body) {
        return new InterSessionMessageService.MessageRow(UUID.randomUUID(),
                UUID.fromString("66666666-6666-4666-8666-666666666666"),
                UUID.fromString(ROOT), UUID.fromString(SOURCE), UUID.fromString(RUN),
                UUID.fromString(TARGET), body, false, Instant.now(), null, null);
    }
}
