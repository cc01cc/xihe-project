package com.cc01cc.p.xihe.cp.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.auth.AgentServiceAuthentication;
import com.cc01cc.p.xihe.cp.auth.RuntimeInfraAuthentication;
import com.cc01cc.p.xihe.cp.auth.RunLeaseCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Component
public class InternalTokenFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(InternalTokenFilter.class);
    private static final String RUN_LEASE_HEADER = "x-xh-run-lease";

    private final String expectedToken;
    private final String expectedAgentToken;
    private final AgentRunTokenService runTokens;
    private final RuntimeInfraEndpointMatcher endpointMatcher;
    private final AgentServiceEndpointMatcher agentEndpointMatcher;
    private final RunLeaseEndpointPolicy runLeasePolicy;

    public InternalTokenFilter(
            @Value("${cp.runtime-service-token:}") String expectedToken,
            @Value("${cp.agent-api-token:}") String expectedAgentToken,
            AgentRunTokenService runTokens,
            RuntimeInfraEndpointMatcher endpointMatcher,
            AgentServiceEndpointMatcher agentEndpointMatcher,
            RunLeaseEndpointPolicy runLeasePolicy) {
        this.expectedToken = expectedToken;
        this.expectedAgentToken = expectedAgentToken;
        this.runTokens = runTokens;
        this.endpointMatcher = endpointMatcher;
        this.agentEndpointMatcher = agentEndpointMatcher;
        this.runLeasePolicy = runLeasePolicy;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String leaseToken = trimToNull(request.getHeader(RUN_LEASE_HEADER));
        String bearerToken = bearerToken(request);
        if (leaseToken != null) {
            if (bearerToken != null && !constantTimeEquals(leaseToken, bearerToken)) {
                log.warn("[RUN_LEASE] service=cp event=rejected status={} method={} uri={} "
                                + "reason=header_conflict",
                        AgentRunTokenService.Status.INVALID,
                        request.getMethod(), request.getRequestURI());
                writeRunLeaseProblem(response, AgentRunTokenService.Status.INVALID);
                return;
            }
            if (!authenticateRunLease(leaseToken, request, response)) {
                return;
            }
            filterChain.doFilter(request, response);
            return;
        }
        if (bearerToken != null && tokenMatchesRuntimeInfrastructure(bearerToken)) {
            if (!endpointMatcher.matches(request.getMethod(), request.getRequestURI())) {
                writeRuntimeScopeDenied(response);
                return;
            }
            SecurityContextHolder.getContext().setAuthentication(RuntimeInfraAuthentication.of());
            log.debug("Runtime infrastructure authenticated: {} {}",
                    request.getMethod(), request.getRequestURI());
        } else if (bearerToken != null && tokenMatchesAgentService(bearerToken)) {
            if (!agentEndpointMatcher.matches(request.getMethod(), request.getRequestURI())) {
                writeAgentScopeDenied(response);
                return;
            }
            SecurityContextHolder.getContext().setAuthentication(AgentServiceAuthentication.of());
            log.debug("Agent service authenticated: {} {}",
                    request.getMethod(), request.getRequestURI());
        } else if (bearerToken != null && RunLeaseCodec.looksLikeLease(bearerToken)) {
            // The Lease has one inbound channel. A Lease-shaped bearer here is the old
            // transport, and silently honoring it would recreate a dual-read credential path.
            log.warn("[RUN_LEASE] service=cp event=rejected status={} method={} uri={} "
                            + "reason=lease_in_authorization",
                    AgentRunTokenService.Status.MISSING,
                    request.getMethod(), request.getRequestURI());
            writeRunLeaseProblem(response, AgentRunTokenService.Status.MISSING);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private boolean authenticateRunLease(String token, HttpServletRequest request,
                                         HttpServletResponse response) throws IOException {
        long requiredOperations = runLeasePolicy.requiredOperation(request.getRequestURI());
        // A Lease is valid only on a positive-listed run surface. "No matching rule"
        // must never become "zero required operations", because that would let a run
        // credential reach arbitrary internal/user endpoints.
        if (requiredOperations == 0L) {
            log.warn("[RUN_LEASE] service=cp event=rejected status={} method={} uri={}",
                    AgentRunTokenService.Status.OPERATION_NOT_ALLOWED,
                    request.getMethod(), request.getRequestURI());
            writeRunLeaseProblem(response, AgentRunTokenService.Status.OPERATION_NOT_ALLOWED);
            return false;
        }
        String declaredRunId = firstNonBlank(
                runLeasePolicy.declaredRunId(request.getRequestURI()),
                request.getHeader("X-Chat-Run-Id"),
                request.getParameter("runId"));
        String declaredSessionId = firstNonBlank(
                runLeasePolicy.declaredSessionId(request.getRequestURI()),
                request.getHeader("X-Session-Id"),
                request.getParameter("sessionId"));
        String declaredWorkspaceId = firstNonBlank(
                request.getHeader("X-Workspace-Id"),
                request.getParameter("workspaceId"));
        AgentRunTokenService.Verification verification = runTokens.verifyFor(
                token, requiredOperations, declaredRunId, declaredSessionId, declaredWorkspaceId);
        if (!verification.valid()) {
            log.warn("[RUN_LEASE] service=cp event=rejected status={} method={} uri={}",
                    verification.status(), request.getMethod(), request.getRequestURI());
            writeRunLeaseProblem(response, verification.status());
            return false;
        }
        // Query parameters are a second declaration channel (attachments and
        // context snapshots carry runId in the query). Reject any contradiction
        // even when the path/header declaration already matched.
        if (!verification.context().coversRun(request.getParameter("runId"))
                || !verification.context().covers(
                        request.getParameter("workspaceId"),
                        request.getParameter("sessionId"))) {
            log.warn("[RUN_LEASE] service=cp event=rejected status={} method={} uri={}",
                    AgentRunTokenService.Status.RUN_MISMATCH,
                    request.getMethod(), request.getRequestURI());
            writeRunLeaseProblem(response, AgentRunTokenService.Status.RUN_MISMATCH);
            return false;
        }
        SecurityContextHolder.getContext().setAuthentication(
                AgentRunTokenAuthentication.of(verification.context()));
        log.debug("Run Lease authenticated: runId={} {} {}",
                verification.context().runId(), request.getMethod(), request.getRequestURI());
        return true;
    }

    private static String bearerToken(HttpServletRequest request) {
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return null;
        }
        return trimToNull(authHeader.substring(7));
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static void writeRunLeaseProblem(HttpServletResponse response,
                                             AgentRunTokenService.Status status)
            throws IOException {
        String code = switch (status) {
            case EXPIRED -> "RUN_LEASE_EXPIRED";
            case REVOKED, RUN_TERMINAL -> "RUN_LEASE_REVOKED";
            case MISSING -> "RUN_LEASE_MISSING";
            case AUDIENCE_MISMATCH, INVALID -> "RUN_LEASE_INVALID";
            case OPERATION_NOT_ALLOWED, RUN_MISMATCH, SESSION_MISMATCH, WORKSPACE_MISMATCH ->
                    "RUN_LEASE_SCOPE_DENIED";
            default -> "RUN_LEASE_INVALID";
        };
        boolean scopeDenied = code.equals("RUN_LEASE_SCOPE_DENIED");
        response.setStatus(scopeDenied
                ? HttpServletResponse.SC_FORBIDDEN : HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/problem+json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\""
            + (scopeDenied ? "Forbidden" : "Unauthorized") + "\","
            + "\"status\":" + (scopeDenied ? 403 : 401) + ",\"code\":\"" + code + "\"}");
    }

    private boolean tokenMatchesRuntimeInfrastructure(String token) {
        return !token.isBlank()
                && !expectedToken.isBlank()
                && constantTimeEquals(token, expectedToken);
    }

    private boolean tokenMatchesAgentService(String token) {
        return !token.isBlank()
                && !expectedAgentToken.isBlank()
                && constantTimeEquals(token, expectedAgentToken);
    }

    private static void writeRuntimeScopeDenied(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/problem+json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"Forbidden\","
                + "\"status\":403,\"code\":\"RUNTIME_SCOPE_DENIED\","
                + "\"detail\":\"Runtime infrastructure credential is not valid for this endpoint\"}");
    }

    private static void writeAgentScopeDenied(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/problem+json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"Forbidden\","
                + "\"status\":403,\"code\":\"AGENT_SERVICE_SCOPE_DENIED\","
                + "\"detail\":\"Agent service credential is not valid for this endpoint\"}");
    }

    private static boolean constantTimeEquals(String presented, String expected) {
        if (presented == null || expected == null) {
            return false;
        }
        return MessageDigest.isEqual(
            presented.getBytes(StandardCharsets.UTF_8),
            expected.getBytes(StandardCharsets.UTF_8));
    }
}

