package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

@Component
public class CredentialOperatorTokenFilter extends OncePerRequestFilter {
    public static final String PATH_PREFIX = "/internal/v1/credentials/rotation/";
    private final String expectedToken;
    public CredentialOperatorTokenFilter(@Value("${cp.operator-token:}") String expectedToken) {
        this.expectedToken = expectedToken;
    }
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (expectedToken != null && !expectedToken.isBlank()
                && request.getRequestURI().startsWith(PATH_PREFIX)) {
            String authHeader = request.getHeader("Authorization");
            String token = authHeader != null && authHeader.startsWith("Bearer ")
                    ? authHeader.substring(7) : null;
            if (token != null && constantTimeEquals(token, expectedToken)) {
                SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken("credential-operator", null,
                                List.of(new SimpleGrantedAuthority(
                                        CapabilityAuthorities.CAP_CREDENTIAL_OPERATOR))));
            }
        }
        filterChain.doFilter(request, response);
    }
    private static boolean constantTimeEquals(String presented, String expected) {
        return MessageDigest.isEqual(
                presented.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }
}
