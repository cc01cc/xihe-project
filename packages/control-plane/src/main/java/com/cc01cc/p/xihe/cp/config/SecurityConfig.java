package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.plugin.kv.PluginKvTokenFilter;
import com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {
    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final InternalTokenFilter internalTokenFilter;
    private final CredentialOperatorTokenFilter credentialOperatorTokenFilter;
    private final PluginKvTokenFilter pluginKvTokenFilter;
    private final boolean pluginEnabled;
    private final boolean metricsScrapeExposed;
    private final List<String> corsAllowedOrigins;
    public SecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter,
                          InternalTokenFilter internalTokenFilter,
                          CredentialOperatorTokenFilter credentialOperatorTokenFilter,
                          PluginKvTokenFilter pluginKvTokenFilter,
                          @Value("${cp.plugin.enabled:false}") boolean pluginEnabled,
                          @Value("${management.prometheus.metrics.export.enabled:false}") boolean metricsEnabled,
                          @Value("${management.server.port:}") String managementPort,
                          @Value("${management.server.address:}") String managementAddress,
                          @Value("${XIHE_CP_CORS_ALLOWED_ORIGINS:${cp.cors.allowed-origins:}}")
                          String corsAllowedOrigins) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.internalTokenFilter = internalTokenFilter;
        this.credentialOperatorTokenFilter = credentialOperatorTokenFilter;
        this.pluginKvTokenFilter = pluginKvTokenFilter;
        this.pluginEnabled = pluginEnabled;
        this.metricsScrapeExposed = metricsEnabled
                && !managementPort.isBlank()
                && isLoopback(managementAddress);
        this.corsAllowedOrigins = parseCorsAllowedOrigins(corsAllowedOrigins);
    }
    private static boolean isLoopback(String address) {
        return "127.0.0.1".equals(address)
                || "localhost".equalsIgnoreCase(address)
                || "::1".equals(address);
    }
    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(exceptions -> exceptions
                .authenticationEntryPoint((request, response, authException) -> {
                    response.setContentType("application/problem+json");
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    String requestId = java.util.UUID.randomUUID().toString();
                    response.setHeader("X-Request-Id", requestId);
                    response.getWriter().write(
                            "{\"type\":\"https://xihe.dev/problems/authorization-required\",\"title\":\"Authorization required\",\"status\":401,"
                                    + "\"code\":\"AUTHORIZATION_REQUIRED\",\"detail\":\"Authorization required\","
                                    + "\"requestId\":\"" + requestId + "\"}");
                })
                .accessDeniedHandler((request, response, accessDeniedException) -> {
                    response.setContentType("application/problem+json");
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    String requestId = java.util.UUID.randomUUID().toString();
                    response.setHeader("X-Request-Id", requestId);
                    response.getWriter().write("{\"type\":\"https://xihe.dev/problems/forbidden\",\"title\":\"Forbidden\","
                            + "\"status\":403,\"code\":\"FORBIDDEN\",\"detail\":\"Access denied\","
                            + "\"requestId\":\"" + requestId + "\"}");
                })
            )
            .authorizeHttpRequests(auth -> auth
                .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                .requestMatchers("/api/v1/auth/**").permitAll()
                .requestMatchers("/api/v1/oauth/callback").permitAll()
                .requestMatchers("/internal/v1/credentials/rotation/**")
                    .access((authentication, context) -> new AuthorizationDecision(
                            isInstanceAdmin(authentication.get())
                                    || CapabilityAuthorities.hasCapability(authentication.get(),
                                            CapabilityAuthorities.CAP_CREDENTIAL_OPERATOR)))
                .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/**").permitAll()
                .requestMatchers("/api/v1/health").permitAll()
                .requestMatchers("/actuator/health").permitAll()
                .requestMatchers("/actuator/prometheus").access((authentication, context) ->
                        new AuthorizationDecision(metricsScrapeExposed))
                .requestMatchers("/actuator/**").denyAll()
                .requestMatchers("/v3/api-docs/**", "/v3/api-docs.yaml").permitAll()
                .requestMatchers("/swagger-ui/**").permitAll()
                .requestMatchers("/swagger-ui.html").permitAll()
                .requestMatchers("/health").permitAll()
                .requestMatchers("/error").permitAll()
                .requestMatchers("/internal/v1/channel").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/logs")
                    .hasAuthority(CapabilityAuthorities.CAP_INSTANCE_ADMIN)
                .requestMatchers(HttpMethod.PUT, "/api/v1/instance/owner")
                    .hasAuthority(CapabilityAuthorities.CAP_INSTANCE_ADMIN)
                .requestMatchers("/api/v1/mcp", "/api/v1/mcp/**").authenticated()
                .requestMatchers("/api/v1/bootstrap/first-run-account",
                        "/api/v1/bootstrap/first-run-account/rewrite",
                        "/api/v1/bootstrap/first-run-account/status",
                        "/api/v1/bootstrap/first-run-account/acknowledge").permitAll()
                .requestMatchers("/api/v1/**").access((authentication, context) -> userPrincipalOnly(authentication.get()))
                .requestMatchers(PluginKvTokenFilter.KV_PATH_PATTERN,
                        PluginKvTokenFilter.RECORDS_PATH_PATTERN)
                    .access((authentication, context) -> pluginKvDataPlane(authentication.get()))
                .requestMatchers(HttpMethod.GET, RuntimeInfraEndpointMatcher.EXECUTION_SPEC)
                    .hasAuthority(CapabilityAuthorities.CAP_RUNTIME_INFRA)
                .requestMatchers(HttpMethod.GET, RuntimeInfraEndpointMatcher.STDIO_SERVERS)
                    .hasAuthority(CapabilityAuthorities.CAP_RUNTIME_INFRA)
                .requestMatchers(HttpMethod.POST, RuntimeInfraEndpointMatcher.OAUTH_TOKEN)
                    .hasAuthority(CapabilityAuthorities.CAP_RUNTIME_INFRA)
                .requestMatchers(HttpMethod.POST, RuntimeInfraEndpointMatcher.HEARTBEAT)
                    .hasAuthority(CapabilityAuthorities.CAP_RUNTIME_INFRA)
                .requestMatchers(HttpMethod.POST, RuntimeInfraEndpointMatcher.LATE_TERMINATION)
                    .hasAuthority(CapabilityAuthorities.CAP_RUNTIME_INFRA)
                .requestMatchers(HttpMethod.POST, RuntimeInfraEndpointMatcher.WORKSPACE_EVENTS)
                    .hasAuthority(CapabilityAuthorities.CAP_RUNTIME_INFRA)
                .requestMatchers(RuntimeInfraEndpointMatcher.E2E_GUIDANCE_BARRIER)
                    .hasAuthority(CapabilityAuthorities.CAP_RUNTIME_INFRA)
                .requestMatchers(HttpMethod.GET, AgentServiceEndpointMatcher.CONFIG_EFFECTIVE,
                        AgentServiceEndpointMatcher.INTERNAL_AUDIT_DETAIL)
                    .hasAuthority(CapabilityAuthorities.CAP_AGENT_SERVICE)
                .requestMatchers(
                        "/internal/v1/agent/checkpoints/**",
                        "/internal/v1/agent/tool-audit/**",
                        "/internal/v1/context/**",
                        "/internal/v1/chat/runs/**",
                        "/internal/v1/attachments/**",
                        "/internal/v1/harness/runs/**",
                        "/internal/v1/llm/**",
                        "/internal/v1/queries/**",
                        "/internal/v1/provider-leases/**",
                        "/internal/v1/agents/**")
                        .hasAuthority(CapabilityAuthorities.CAP_INTERNAL_SERVICE)
                .requestMatchers("/internal/v1/**").denyAll()
                .anyRequest().authenticated()
            )
            .addFilterBefore(internalTokenFilter, UsernamePasswordAuthenticationFilter.class)
            .addFilterBefore(credentialOperatorTokenFilter, UsernamePasswordAuthenticationFilter.class)
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
            .addFilterBefore(pluginKvTokenFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
    private static AuthorizationDecision userPrincipalOnly(Authentication auth) {
        boolean anonymous = auth instanceof AnonymousAuthenticationToken;
        boolean runLease = com.cc01cc.p.xihe.cp.agent.AgentRunCaller.isAgentRun(auth);
        boolean serviceIdentity = !runLease && CapabilityAuthorities.hasCapability(
                auth, CapabilityAuthorities.CAP_INTERNAL_SERVICE)
                || CapabilityAuthorities.hasCapability(
                        auth, CapabilityAuthorities.CAP_CREDENTIAL_OPERATOR)
                || CapabilityAuthorities.hasCapability(
                        auth, CapabilityAuthorities.CAP_AGENT_SERVICE)
                || CapabilityAuthorities.hasCapability(
                        auth, CapabilityAuthorities.CAP_RUNTIME_INFRA);
        return new AuthorizationDecision(
                auth != null && auth.isAuthenticated() && !anonymous && !serviceIdentity);
    }
    private static boolean isInstanceAdmin(Authentication auth) {
        return CapabilityAuthorities.hasCapability(
                auth, CapabilityAuthorities.CAP_INSTANCE_ADMIN);
    }
    private AuthorizationDecision pluginKvDataPlane(Authentication auth) {
        if (!pluginEnabled) {
            return new AuthorizationDecision(true);
        }
        boolean anonymous = auth instanceof AnonymousAuthenticationToken;
        boolean bindingToken = auth != null && auth.isAuthenticated() && !anonymous
                && auth.getAuthorities().stream()
                        .anyMatch(authority -> PluginKvTokenFilter.AUTHORITY.equals(authority.getAuthority()));
        return new AuthorizationDecision(bindingToken);
    }
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(corsAllowedOrigins);
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setExposedHeaders(List.of("Retry-After", "X-Request-Id"));
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
    static List<String> parseCorsAllowedOrigins(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> origins = new LinkedHashSet<>();
        for (String token : raw.split(",")) {
            String candidate = token.trim();
            if (candidate.isEmpty()) {
                continue;
            }
            if ("*".equals(candidate)) {
                throw new IllegalArgumentException("CORS wildcard origin is forbidden");
            }
            URI uri;
            try {
                uri = URI.create(candidate);
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException("Invalid CORS origin: " + candidate, error);
            }
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    || uri.getRawUserInfo() != null
                    || (uri.getRawPath() != null && !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null) {
                throw new IllegalArgumentException("CORS origin must be an exact http(s) origin: " + candidate);
            }
            String normalized = scheme.toLowerCase(Locale.ROOT) + "://"
                    + host.toLowerCase(Locale.ROOT)
                    + (uri.getPort() >= 0 ? ":" + uri.getPort() : "");
            origins.add(normalized);
        }
        return List.copyOf(new ArrayList<>(origins));
    }
}
