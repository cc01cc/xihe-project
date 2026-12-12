package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private static final Logger logger = LoggerFactory.getLogger(JwtAuthenticationFilter.class);
    private final AccessTokenAuthenticator tokenAuthenticator;
    private final AuthzContext authzContext;
    public JwtAuthenticationFilter(AccessTokenAuthenticator tokenAuthenticator,
                                   AuthzContext authzContext) {
        this.tokenAuthenticator = tokenAuthenticator;
        this.authzContext = authzContext;
    }
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String authHeader = request.getHeader("Authorization");
        String token = null;
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            token = authHeader.substring(7);
        }
        Optional<AccessTokenAuthenticator.AuthenticatedUser> authenticated =
                tokenAuthenticator.authenticate(token);
        if (authenticated.isPresent()) {
            AccessTokenAuthenticator.AuthenticatedUser user = authenticated.get();
            List<GrantedAuthority> authorities = new ArrayList<>(capabilityAuthorities(user.userId()));
            UsernamePasswordAuthenticationToken authentication =
                    new UsernamePasswordAuthenticationToken(user.userId(), null, authorities);
            SecurityContextHolder.getContext().setAuthentication(authentication);
        }
        filterChain.doFilter(request, response);
    }
    private List<GrantedAuthority> capabilityAuthorities(String userId) {
        UUID subjectId;
        try {
            subjectId = UUID.fromString(userId);
        } catch (IllegalArgumentException | NullPointerException e) {
            return List.of();
        }
        try {
            List<GrantedAuthority> authorities = new ArrayList<>();
            authzContext.authoritiesFor(subjectId)
                    .forEach(capability -> authorities.add(new SimpleGrantedAuthority(capability)));
            return authorities;
        } catch (RuntimeException e) {
            logger.warn("[AUTH] capability resolution failed, granting none: {}", e.getMessage());
            return List.of();
        }
    }
}
