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
import com.cc01cc.p.xihe.cp.auth.RuntimeInfraAuthentication;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Component
public class InternalTokenFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(InternalTokenFilter.class);

    private final String expectedToken;
    private final AgentRunTokenService runTokens;
    private final RuntimeInfraEndpointMatcher endpointMatcher;

    public InternalTokenFilter(
            @Value("${cp.runtime-service-token:}") String expectedToken,
            AgentRunTokenService runTokens,
            RuntimeInfraEndpointMatcher endpointMatcher) {
        this.expectedToken = expectedToken;
        this.runTokens = runTokens;
        this.endpointMatcher = endpointMatcher;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String authHeader = request.getHeader("Authorization");
        String token = authHeader != null && authHeader.startsWith("Bearer ")
            ? authHeader.substring(7)
            : null;
        if (token != null && tokenMatchesRuntimeInfrastructure(token)) {
            if (!endpointMatcher.matches(request.getMethod(), request.getRequestURI())) {
                writeRuntimeScopeDenied(response);
                return;
            }
            SecurityContextHolder.getContext().setAuthentication(RuntimeInfraAuthentication.of());
            log.debug("Runtime infrastructure authenticated: {} {}",
                    request.getMethod(), request.getRequestURI());
        } else if (token != null && looksLikeRunToken(token)) {
            // task-1231: the agent speaks with a per-run credential. It is not a JWT and not the
            // instance secret, so shape is enough to route it here; a failed verification is
            // answered (401) by this filter rather than being left to the generic entry point,
            // because "no credential" and "revoked credential" must be distinguishable in logs.
            AgentRunTokenService.Verification verification = runTokens.verify(token);
            if (verification.valid()) {
                SecurityContextHolder.getContext().setAuthentication(
                    AgentRunTokenAuthentication.of(verification.context()));
                log.debug("Run token authenticated: runId={} {} {}",
                    verification.context().runId(), request.getMethod(), request.getRequestURI());
            } else {
                log.warn("[RUN_TOKEN] service=cp event=rejected status={} method={} uri={}",
                    verification.status(), request.getMethod(), request.getRequestURI());
                writeRunTokenProblem(response, verification.status());
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    /** 43 chars of base64url: 32 random bytes, no padding, and never shaped like a JWT. */
    private static boolean looksLikeRunToken(String token) {
        if (token.length() != 43) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean base64Url = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!base64Url) {
                return false;
            }
        }
        return true;
    }

    private static void writeRunTokenProblem(HttpServletResponse response,
                                             AgentRunTokenService.Status status)
            throws IOException {
        String code = switch (status) {
            case EXPIRED -> "RUN_TOKEN_EXPIRED";
            case REVOKED, RUN_TERMINAL -> "RUN_TOKEN_REVOKED";
            case MISSING -> "RUN_TOKEN_MISSING";
            default -> "RUN_TOKEN_INVALID";
        };
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/problem+json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"Unauthorized\","
            + "\"status\":401,\"code\":\"" + code + "\"}");
    }

    private boolean tokenMatchesRuntimeInfrastructure(String token) {
        return !token.isBlank()
                && !expectedToken.isBlank()
                && constantTimeEquals(token, expectedToken);
    }

    private static void writeRuntimeScopeDenied(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/problem+json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"Forbidden\","
                + "\"status\":403,\"code\":\"RUNTIME_SCOPE_DENIED\","
                + "\"detail\":\"Runtime infrastructure credential is not valid for this endpoint\"}");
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

