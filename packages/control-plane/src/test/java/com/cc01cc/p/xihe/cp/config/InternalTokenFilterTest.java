package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.auth.RunTokenContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;

class InternalTokenFilterTest {

    private final AgentRunTokenService runTokens = mock(AgentRunTokenService.class);
    private final InternalTokenFilter filter = new InternalTokenFilter(
            "test-runtime-service-token", "test-agent-api-token", runTokens,
            new RuntimeInfraEndpointMatcher(), new AgentServiceEndpointMatcher(),
            new RunLeaseEndpointPolicy());

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void validToken_setsAuthentication() throws Exception {
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(request.getHeader("Authorization")).thenReturn("Bearer test-runtime-service-token");
        when(request.getMethod()).thenReturn("POST");
        when(request.getRequestURI()).thenReturn("/internal/v1/runtime/heartbeat");

        filter.doFilterInternal(request, response, chain);

        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        assertEquals("runtime-infra", auth.getPrincipal());
        assertTrue(auth.getAuthorities().stream()
            .anyMatch(a -> a.getAuthority().equals("cap:runtime_infra")));
        assertTrue(auth.getAuthorities().stream()
            .noneMatch(a -> a.getAuthority().equals("cap:internal_service")));
        assertTrue(auth.getAuthorities().stream()
            .noneMatch(a -> a.getAuthority().equals(AgentRunTokenAuthentication.ROLE_AGENT_RUN)));
        verify(chain).doFilter(request, response);
    }

    @Test
    void runtimeServiceTokenOutsideInfrastructureSurfaceIsForbidden() throws Exception {
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        var body = new StringWriter();
        when(request.getHeader("Authorization")).thenReturn("Bearer test-runtime-service-token");
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn("/api/v1/admin/users");
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(403);
        assertTrue(body.toString().contains("RUNTIME_SCOPE_DENIED"));
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    void agentServiceTokenReachesOnlyEffectiveConfig() throws Exception {
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(request.getHeader("Authorization")).thenReturn("Bearer test-agent-api-token");
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn(
                "/internal/v1/config/effective/model-config");

        filter.doFilterInternal(request, response, chain);

        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        assertEquals("agent-service", auth.getPrincipal());
        assertTrue(auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("cap:agent_service")));
        assertTrue(auth.getAuthorities().stream()
                .noneMatch(a -> a.getAuthority().equals("cap:runtime_infra")));
        assertTrue(auth.getAuthorities().stream()
                .noneMatch(a -> a.getAuthority().equals("cap:internal_service")));
        verify(chain).doFilter(request, response);
    }

    @Test
    void agentServiceTokenReachesInternalAuditDetail() throws Exception {
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(request.getHeader("Authorization")).thenReturn("Bearer test-agent-api-token");
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn(
                "/internal/v1/audit/entries/chat_run/00000000-0000-0000-0000-000000000001");

        filter.doFilterInternal(request, response, chain);

        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        assertEquals("agent-service", auth.getPrincipal());
        assertTrue(auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("cap:agent_service")));
        verify(chain).doFilter(request, response);
    }

    @Test
    void agentServiceTokenOutsideItsWhitelistIsForbidden() throws Exception {
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        var body = new StringWriter();
        when(request.getHeader("Authorization")).thenReturn("Bearer test-agent-api-token");
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn("/internal/v1/credentials/rotation/status");
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(403);
        assertTrue(body.toString().contains("AGENT_SERVICE_SCOPE_DENIED"));
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    void staticAgentTokenNoLongerAuthenticatesTheInternalSurface() throws Exception {
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        var body = new StringWriter();
        when(request.getHeader("Authorization")).thenReturn("Bearer test-agent-api-token");
        when(request.getMethod()).thenReturn("POST");
        when(request.getRequestURI()).thenReturn("/internal/v1/runtime/heartbeat");
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(403);
        assertTrue(body.toString().contains("AGENT_SERVICE_SCOPE_DENIED"));
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    void invalidToken_doesNotSetAuthentication() throws Exception {
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(request.getHeader("Authorization")).thenReturn("Bearer wrong-token");

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void missingToken_doesNotSetAuthentication() throws Exception {
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(request.getHeader("Authorization")).thenReturn(null);

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void alwaysInvokesFilterChain() throws Exception {
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(request.getHeader("Authorization")).thenReturn(null);

        filter.doFilterInternal(request, response, chain);

        verify(chain).doFilter(request, response);
    }

    // ---- per-run credential channel -------------------------------------------------------------

    @Test
    void validRunTokenAuthenticatesAsThatRun() throws Exception {
        String token = "xhlease.v1.payload.signature";
        RunTokenContext context = new RunTokenContext(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), null);
        when(runTokens.verifyFor(eq(token), anyLong(), any(), any(), any())).thenReturn(
                new AgentRunTokenService.Verification(AgentRunTokenService.Status.VALID, context));
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(request.getHeader("x-xh-run-lease")).thenReturn(token);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn(
                "/internal/v1/chat/runs/" + context.runId() + "/approval/waiting");

        filter.doFilterInternal(request, response, chain);

        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        assertEquals("agent-run:" + context.runId(), auth.getPrincipal());
        assertTrue(auth.getAuthorities().stream()
            .anyMatch(a -> a.getAuthority().equals(AgentRunTokenAuthentication.ROLE_AGENT_RUN)));
        // The run capability survives, but the filter/SecurityConfig only accept it
        // on the explicit run-scoped surface.
        assertTrue(auth.getAuthorities().stream()
            .anyMatch(a -> a.getAuthority().equals("cap:internal_service")));
        assertTrue(auth.getAuthorities().stream()
            .noneMatch(a -> a.getAuthority().equals("ROLE_INTERNAL_SERVICE")));
        assertEquals(context, AgentRunTokenAuthentication.contextOf(auth).orElseThrow());
        verify(chain).doFilter(request, response);
    }

    @Test
    void revokedRunTokenIsAnswered401AndNeverReachesTheChain() throws Exception {
        String token = "xhlease.v1.payload.signature";
        when(runTokens.verifyFor(eq(token), anyLong(), any(), any(), any())).thenReturn(AgentRunTokenService.Verification
                .rejected(AgentRunTokenService.Status.REVOKED));
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        StringWriter body = new StringWriter();
        when(request.getHeader("x-xh-run-lease")).thenReturn(token);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn(
                "/internal/v1/chat/runs/" + UUID.randomUUID() + "/approval/waiting");
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(401);
        assertTrue(body.toString().contains("RUN_LEASE_REVOKED"));
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    void runLeaseOnUnmatchedPathIsAnswered403WithoutVerification() throws Exception {
        String token = "xhlease.v1.payload.signature";
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        StringWriter body = new StringWriter();
        when(request.getHeader("x-xh-run-lease")).thenReturn(token);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn("/internal/v1/audit/entries");
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(403);
        assertTrue(body.toString().contains("RUN_LEASE_SCOPE_DENIED"));
        verify(runTokens, never()).verifyFor(any(), anyLong(), any(), any(), any());
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    void runLeaseQueryRunMismatchIsAnswered403() throws Exception {
        String token = "xhlease.v1.payload.signature";
        String declaredRun = UUID.randomUUID().toString();
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        StringWriter body = new StringWriter();
        when(request.getHeader("x-xh-run-lease")).thenReturn(token);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn(
                "/internal/v1/attachments/a/content");
        when(request.getParameter("runId")).thenReturn(declaredRun);
        when(runTokens.verifyFor(eq(token), anyLong(), eq(declaredRun), any(), any()))
                .thenReturn(AgentRunTokenService.Verification.rejected(
                        AgentRunTokenService.Status.RUN_MISMATCH));
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(403);
        assertTrue(body.toString().contains("RUN_LEASE_SCOPE_DENIED"));
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    void runLeaseQueryContradictingAMatchingHeaderIsAnswered403() throws Exception {
        String token = "xhlease.v1.payload.signature";
        RunTokenContext context = new RunTokenContext(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), null);
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        StringWriter body = new StringWriter();
        when(request.getHeader("x-xh-run-lease")).thenReturn(token);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn(
                "/internal/v1/chat/runs/" + context.runId() + "/approval/waiting");
        when(request.getParameter("runId")).thenReturn(UUID.randomUUID().toString());
        when(runTokens.verifyFor(eq(token), anyLong(), any(), any(), any())).thenReturn(
                new AgentRunTokenService.Verification(AgentRunTokenService.Status.VALID, context));
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(403);
        assertTrue(body.toString().contains("RUN_LEASE_SCOPE_DENIED"));
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    void runLeaseScopeMismatchIsAnswered403() throws Exception {
        String token = "xhlease.v1.payload.signature";
        when(runTokens.verifyFor(eq(token), anyLong(), any(), any(), any())).thenReturn(
                AgentRunTokenService.Verification.rejected(
                        AgentRunTokenService.Status.RUN_MISMATCH));
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        StringWriter body = new StringWriter();
        when(request.getHeader("x-xh-run-lease")).thenReturn(token);
        when(request.getMethod()).thenReturn("POST");
        when(request.getRequestURI()).thenReturn("/internal/v1/chat/runs/other/approval/waiting");
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(403);
        assertTrue(body.toString().contains("RUN_LEASE_SCOPE_DENIED"));
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    void authorizationLeaseWithoutTheLeaseHeaderIsRejected() throws Exception {
        String token = "xhlease.v1.payload.signature";
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        StringWriter body = new StringWriter();
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn(
                "/internal/v1/chat/runs/" + UUID.randomUUID() + "/approval/waiting");
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(401);
        assertTrue(body.toString().contains("RUN_LEASE_MISSING"));
        verify(runTokens, never()).verifyFor(any(), anyLong(), any(), any(), any());
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    void conflictingLeaseHeadersAreAnswered401WithoutVerification() throws Exception {
        String token = "xhlease.v1.payload.signature";
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        StringWriter body = new StringWriter();
        when(request.getHeader("x-xh-run-lease")).thenReturn(token);
        when(request.getHeader("Authorization")).thenReturn("Bearer xhlease.v1.other.signature");
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn(
                "/internal/v1/chat/runs/" + UUID.randomUUID() + "/approval/waiting");
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(401);
        assertTrue(body.toString().contains("RUN_LEASE_INVALID"));
        verify(runTokens, never()).verifyFor(any(), anyLong(), any(), any(), any());
        verify(chain, never()).doFilter(request, response);
    }

    @Test
    void userJwtIsLeftToTheJwtFilter() throws Exception {
        // Shape alone must not route a JWT into run-token rejection: it has dots.
        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyIn0." + "c".repeat(43);
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(request.getHeader("Authorization")).thenReturn("Bearer " + jwt);

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(chain).doFilter(request, response);
    }
}
