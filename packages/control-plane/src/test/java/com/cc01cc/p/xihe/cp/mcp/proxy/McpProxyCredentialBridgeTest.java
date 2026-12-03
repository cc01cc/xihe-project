package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialTokenSubstitutionService;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;
import com.cc01cc.p.xihe.cp.mcp.RequestRewriter;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class McpProxyCredentialBridgeTest {

    private static final String TOKEN = "xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8";
    private static final String SECRET = "test-secret-value";
    private static final String BODY = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"remote_search\",\"arguments\":{\"query\":\""
            + TOKEN + "\"}}}";
    private static final String REWRITTEN = "rewritten-original";
    private static final String RUN_ID = "11111111-1111-1111-1111-111111111111";
    private static final String PRINCIPAL_ID = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";

    private final CredentialTokenSubstitutionService service =
            mock(CredentialTokenSubstitutionService.class);
    private final RequestRewriter rewriter = mock(RequestRewriter.class);
    private final McpProxySupport support = mock(McpProxySupport.class);
    private final HttpHeaders headers = new HttpHeaders();
    private final AccessContext access = new AccessContext(
            "workspace-1", "user-1", "session-1", true);

    @Test
    void policyRejectionPropagatesAndNeverFallsBackToTheOriginalBody() {
        CpApiException denied = new CpApiException(HttpStatus.FORBIDDEN,
                "EGRESS_CREDENTIAL_TARGET_UNBOUND",
                "Credential use is denied for an unbound or mismatched outbound target");
        when(service.substitute(eq("remote_search"), eq(BODY),
                any(CredentialTokenSubstitutionService.Context.class))).thenThrow(denied);
        when(support.canonicalToolCallId(headers, BODY)).thenReturn("call-1");

        CpApiException thrown = assertThrows(CpApiException.class,
                () -> prepare());

        assertEquals(denied.getCode(), thrown.getCode());
        verifyNoInteractions(rewriter);
    }

    @Test
    void nonPolicyFailureDegradesToACodedFailClosedResult() {
        when(service.substitute(eq("remote_search"), eq(BODY),
                any(CredentialTokenSubstitutionService.Context.class)))
                .thenThrow(new IllegalStateException("substitution unavailable"));
        when(support.canonicalToolCallId(headers, BODY)).thenReturn("call-1");

        CpApiException thrown = assertThrows(CpApiException.class,
                () -> prepare());

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, thrown.getStatus());
        assertEquals("CREDENTIAL_SUBSTITUTION_UNAVAILABLE", thrown.getCode());
        verifyNoInteractions(rewriter);
    }

    @Test
    void successfulSubstitutionStillUsesTheRewrittenBody() {
        String substituted = BODY.replace(TOKEN, SECRET);
        when(service.substitute(eq("remote_search"), eq(BODY),
                any(CredentialTokenSubstitutionService.Context.class)))
                .thenReturn(new CredentialTokenSubstitutionService.Result(
                        substituted, true, 1, Map.of("query", 1)));
        when(support.canonicalToolCallId(headers, BODY)).thenReturn("call-1");
        when(rewriter.rewrite("remote_search", substituted, "session-1"))
                .thenReturn("rewritten-substituted");

        McpProxyCredentialBridge.DispatchPayload payload = prepare();

        assertTrue(payload.body().contains(SECRET));
        assertFalse(payload.body().contains(TOKEN));
        assertEquals("rewritten-substituted", payload.rewritten());
    }

    private McpProxyCredentialBridge.DispatchPayload prepare() {
        return McpProxyCredentialBridge.prepare(service, rewriter, support,
                "remote_search", "remote_search", "runtime", BODY, REWRITTEN,
                headers, "session-1", access, RUN_ID, PRINCIPAL_ID);
    }
}
