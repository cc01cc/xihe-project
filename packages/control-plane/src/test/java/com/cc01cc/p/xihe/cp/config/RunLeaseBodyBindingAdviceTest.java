package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.RunTokenContext;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchRequest;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RunLeaseBodyBindingAdviceTest {

    private final RunLeaseBodyBindingAdvice advice = new RunLeaseBodyBindingAdvice();
    private final UUID runId = UUID.randomUUID();
    private final UUID sessionId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    private HttpInputMessage bodyFor(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        return new ServletServerHttpRequest(request);
    }

    private void authenticateRun() {
        SecurityContextHolder.getContext().setAuthentication(
                AgentRunTokenAuthentication.of(new RunTokenContext(
                        UUID.randomUUID(), runId, sessionId, workspaceId, null)));
    }

    @Test
    void foreignBodyRunIdIsRejectedBeforeTheController() {
        authenticateRun();
        LlmDispatchRequest body = new LlmDispatchRequest(
                UUID.randomUUID().toString(), "openai", 1, 0L, "", null);

        CpApiException rejected = assertThrows(CpApiException.class,
                () -> advice.afterBodyRead(body, bodyFor("/internal/v1/llm/dispatch"),
                        null, null, null));
        assertEquals(org.springframework.http.HttpStatus.FORBIDDEN, rejected.getStatus());
    }

    @Test
    void matchingBodyRunIdIsPassedThrough() {
        authenticateRun();
        LlmDispatchRequest body = new LlmDispatchRequest(
                runId.toString(), "openai", 1, 0L, "", null);

        assertSame(body, advice.afterBodyRead(body,
                bodyFor("/internal/v1/llm/dispatch"), null, null, null));
    }

    @Test
    void providerLeaseBodyUsesTheSameBinding() {
        authenticateRun();
        ProviderCredentialLeaseController.RedeemRequest body =
                new ProviderCredentialLeaseController.RedeemRequest(
                        "lease", UUID.randomUUID().toString(), "conn", "openai", "gpt", 1L);

        assertThrows(CpApiException.class,
                () -> advice.afterBodyRead(body,
                        bodyFor("/internal/v1/provider-leases/redeem"), null, null, null));
    }

    @Test
    void connectionScopedServiceTokenIsNotTouched() {
        LlmDispatchRequest body = new LlmDispatchRequest(
                "connection-scoped-run-text", "openai", 1, 0L, "", "provider-lease");

        assertSame(body, advice.afterBodyRead(body,
                bodyFor("/internal/v1/llm/dispatch"), null, null, null));
    }
}
