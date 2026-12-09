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

class InternalTokenFilterTest {

    private final AgentRunTokenService runTokens = mock(AgentRunTokenService.class);
    private final InternalTokenFilter filter = new InternalTokenFilter("test-token", runTokens);

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void validToken_setsAuthentication() throws Exception {
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(request.getHeader("Authorization")).thenReturn("Bearer test-token");

        filter.doFilterInternal(request, response, chain);

        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        assertEquals("internal-service", auth.getPrincipal());
        assertTrue(auth.getAuthorities().stream()
            .anyMatch(a -> a.getAuthority().equals("cap:internal_service")));
        assertTrue(auth.getAuthorities().stream()
            .noneMatch(a -> a.getAuthority().equals("ROLE_INTERNAL_SERVICE")));
        assertTrue(auth.getAuthorities().stream()
            .noneMatch(a -> a.getAuthority().equals(AgentRunTokenAuthentication.ROLE_AGENT_RUN)));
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

    // ---- task-1231: per-run credential channel --------------------------------------------------

    @Test
    void validRunTokenAuthenticatesAsThatRun() throws Exception {
        String token = "a".repeat(43);
        RunTokenContext context = new RunTokenContext(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), null);
        when(runTokens.verify(token)).thenReturn(
                new AgentRunTokenService.Verification(AgentRunTokenService.Status.VALID, context));
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);

        filter.doFilterInternal(request, response, chain);

        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        assertEquals("agent-run:" + context.runId(), auth.getPrincipal());
        assertTrue(auth.getAuthorities().stream()
            .anyMatch(a -> a.getAuthority().equals(AgentRunTokenAuthentication.ROLE_AGENT_RUN)));
        // The transport authority must survive: /internal/v1/** is unchanged.
        assertTrue(auth.getAuthorities().stream()
            .anyMatch(a -> a.getAuthority().equals("cap:internal_service")));
        assertTrue(auth.getAuthorities().stream()
            .noneMatch(a -> a.getAuthority().equals("ROLE_INTERNAL_SERVICE")));
        assertEquals(context, AgentRunTokenAuthentication.contextOf(auth).orElseThrow());
        verify(chain).doFilter(request, response);
    }

    @Test
    void revokedRunTokenIsAnswered401AndNeverReachesTheChain() throws Exception {
        String token = "b".repeat(43);
        when(runTokens.verify(token)).thenReturn(AgentRunTokenService.Verification
                .rejected(AgentRunTokenService.Status.REVOKED));
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        StringWriter body = new StringWriter();
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        filter.doFilterInternal(request, response, chain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(response).setStatus(401);
        assertTrue(body.toString().contains("RUN_TOKEN_REVOKED"));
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
