package com.cc01cc.p.xihe.cp.plugin.kv;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.List;

@Component
public class PluginKvTokenFilter extends OncePerRequestFilter {
    public static final String AUTHORITY = "PLUGIN_KV_BINDING";
    public static final String KV_PATH_PATTERN = "/internal/v1/plugin-bindings/*/kv/**";
    public static final String RECORDS_PATH_PATTERN = "/internal/v1/plugin-bindings/*/records/**";
    public static final String CLAIMS_ATTRIBUTE = "cp.plugin.kv.claims";
    private static final String PATH_PREFIX = "/internal/v1/plugin-bindings/";
    private static final String KV_SEGMENT = "/kv/";
    private static final String RECORDS_SEGMENT = "/records/";
    private static final String BEARER = "Bearer ";
    private static final Logger logger = LoggerFactory.getLogger(PluginKvTokenFilter.class);
    private final PluginKvTokenService tokenService;
    public PluginKvTokenFilter(PluginKvTokenService tokenService) {
        this.tokenService = tokenService;
    }
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.startsWith(PATH_PREFIX)
                || !(path.contains(KV_SEGMENT) || path.contains(RECORDS_SEGMENT))) {
            filterChain.doFilter(request, response);
            return;
        }
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER)) {
            filterChain.doFilter(request, response);
            return;
        }
        PluginKvClaims claims;
        try {
            claims = tokenService.verify(header.substring(BEARER.length()).trim());
        } catch (CpApiException e) {
            logger.debug("plugin kv binding token rejected for {}: {}", path, e.getMessage());
            filterChain.doFilter(request, response);
            return;
        }
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                claims.bindingId(), null, List.of(new SimpleGrantedAuthority(AUTHORITY)));
        authentication.setDetails(claims);
        SecurityContextHolder.getContext().setAuthentication(authentication);
        request.setAttribute(CLAIMS_ATTRIBUTE, claims);
        filterChain.doFilter(request, response);
    }
}
