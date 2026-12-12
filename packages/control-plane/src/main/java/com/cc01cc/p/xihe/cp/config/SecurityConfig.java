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
                          // The scrape is only anonymous when it is ALSO unreachable
                          // from anywhere but loopback. Both conditions are required: an exporter that
                          // is on, and a separate management listener. With the shipped topology (no
                          // separate listener) the actuator surface is the business port, which binds
                          // every NIC, so "exporter on" alone must NOT open the endpoint.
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

    /**
     * The scrape may only be anonymous when the management listener is bound to loopback, which
     * makes the OS -- not this chain -- the access boundary. Anything else (blank address, a
     * routable address) keeps the endpoint closed: a metrics surface reachable from the LAN is
     * the exact exposure this rule forbids, and it would also bypass the per-user audit trail.
     */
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
                    response.getWriter().write("{\"type\":\"https://xihe.dev/problems/authorization-required\",\"title\":\"Authorization required\",\"status\":401,\"code\":\"AUTHORIZATION_REQUIRED\",\"detail\":\"Authorization required\",\"requestId\":\"" + requestId + "\"}");
                })
                .accessDeniedHandler((request, response, accessDeniedException) -> {
                    response.setContentType("application/problem+json");
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    String requestId = java.util.UUID.randomUUID().toString();
                    response.setHeader("X-Request-Id", requestId);
                    response.getWriter().write("{\"type\":\"https://xihe.dev/problems/forbidden\",\"title\":\"Forbidden\",\"status\":403,\"code\":\"FORBIDDEN\",\"detail\":\"Access denied\",\"requestId\":\"" + requestId + "\"}");
                })
            )
            .authorizeHttpRequests(auth -> auth
                .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                .requestMatchers("/api/v1/auth/**").permitAll()
                .requestMatchers("/api/v1/oauth/callback").permitAll()
                // Credential key rotation is an operator action, never a Runtime callback:
                // an administrator JWT or the independent XIHE_OPERATOR_TOKEN only.
                .requestMatchers("/internal/v1/credentials/rotation/**")
                    .access((authentication, context) -> new AuthorizationDecision(
                            isInstanceAdmin(authentication.get())
                                    || CapabilityAuthorities.hasCapability(authentication.get(),
                                            CapabilityAuthorities.CAP_CREDENTIAL_OPERATOR)))
                // Webhook ingress authenticates with the endpoint HMAC secret; there
                // is no user JWT on this machine-to-machine surface.
                .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/**").permitAll()
                .requestMatchers("/api/v1/health").permitAll()
                .requestMatchers("/actuator/health").permitAll()
                // The metrics scrape surface is NOT anonymous. Only health is
                // open, and every other actuator endpoint is refused on the business port — so
                // /actuator/prometheus can never be read anonymously from the main port even if a
                // profile/host turns the exporter on. Registration order matters: this rule must stay
                // AFTER the /actuator/health permit, or the /** pattern would swallow it and take the
                // readiness probes (launcher, e2e-host, dev-host-watch, wait-for-cp, service-supervisor)
                // down with it. The scrape is expected on a separate, loopback-bound management
                // listener (management.server.address=127.0.0.1 + XIHE_METRICS_PORT), never here.
                .requestMatchers("/actuator/prometheus").access((authentication, context) ->
                        new AuthorizationDecision(metricsScrapeExposed))
                .requestMatchers("/actuator/**").denyAll()
                // springdoc debug surfaces are OFF by default
                // (application.properties: springdoc.*.enabled=false). These permits only
                // matter when a profile or XIHE_SPRINGDOC_ENABLED explicitly turns them on;
                // with springdoc disabled the handlers do not exist, so the paths answer 404
                // and the permit is unreachable rather than a standing anonymous hole.
                // `/v3/api-docs/**` does NOT cover the "/v3/api-docs.yaml" suffix
                // (Ant/PathPattern `/**` needs a following segment), so the yaml variant needs
                // its own permit here.
                .requestMatchers("/v3/api-docs/**", "/v3/api-docs.yaml").permitAll()
                .requestMatchers("/swagger-ui/**").permitAll()
                .requestMatchers("/swagger-ui.html").permitAll()
                .requestMatchers("/health").permitAll()
                .requestMatchers("/error").permitAll()
                // The XH Channel WS endpoint: auth is enforced by the
                // ChannelHandshakeInterceptor on the Upgrade request; Spring
                // Security must not pre-empt it, otherwise the Runtime cannot
                // exchange its service token via headers.
                .requestMatchers("/internal/v1/channel").permitAll()
                // The URL layer does not speak role names. Every public
                // route only requires an authenticated principal; the two sensitive endpoints that
                // had no method-level guard are gated by the instance-administration capability.
                .requestMatchers(HttpMethod.POST, "/api/v1/logs")
                    .hasAuthority(CapabilityAuthorities.CAP_INSTANCE_ADMIN)
                .requestMatchers(HttpMethod.PUT, "/api/v1/instance/owner")
                    .hasAuthority(CapabilityAuthorities.CAP_INSTANCE_ADMIN)
                // /api/v1/mcp is shared by user JWTs and run-scoped agent credentials. The
                // Runtime infrastructure service token is denied earlier by the scope matcher.
                .requestMatchers("/api/v1/mcp", "/api/v1/mcp/**").authenticated()
                // A human-user surface: the service identity keeps its own channels
                // (/internal/** and /api/v1/mcp) and must not gain the user API just because it
                // is "authenticated" — an `authenticated()` check is not a licence for a service
                // identity.
                // The first-run credential disclosure runs before any usable
                // credential exists, so it cannot require a Bearer principal. Only these first-run
                // paths are opened, and their real gate is local-only (FirstRunLocalAccess: loopback
                // peer + Host + Origin, prod fail-closed; FirstRunAccountService: one-account
                // count). Registering them for every method is deliberate — the controller serves
                // POST only, so a GET must reach the dispatcher and answer 405 rather than the
                // chain's 401.
                .requestMatchers("/api/v1/bootstrap/first-run-account",
                        "/api/v1/bootstrap/first-run-account/rewrite",
                        "/api/v1/bootstrap/first-run-account/status",
                        "/api/v1/bootstrap/first-run-account/acknowledge").permitAll()
                .requestMatchers("/api/v1/**").access((authentication, context) -> userPrincipalOnly(authentication.get()))
                // The plugin KV data plane accepts exactly one credential —
                // a binding-scoped token minted by PluginKvTokenService. It is deliberately registered
                // *before* the /internal/v1/** service rule: the global service token must be 403 on
                // this surface, which only holds if this matcher wins first. The records data plane
                // shares the same credential and authority, so it belongs on the same rule rather
                // than a second one that could drift.
                .requestMatchers(PluginKvTokenFilter.KV_PATH_PATTERN,
                        PluginKvTokenFilter.RECORDS_PATH_PATTERN)
                    .access((authentication, context) -> pluginKvDataPlane(authentication.get()))
                // The Runtime service credential is only a transport identity for the exact
                // infrastructure callback surface. The synthetic capability is never grantable
                // to users or runs.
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
                // Startup config has no run yet. The internal
                // audit detail is also a service diagnostic with no run scope; both stay
                // exact read-only endpoints on the Agent service credential.
                .requestMatchers(HttpMethod.GET, AgentServiceEndpointMatcher.CONFIG_EFFECTIVE,
                        AgentServiceEndpointMatcher.INTERNAL_AUDIT_DETAIL)
                    .hasAuthority(CapabilityAuthorities.CAP_AGENT_SERVICE)
                // A run Lease reaches only the run-scoped business surface.
                // There is deliberately no "/internal/v1/**" grant: infrastructure paths are
                // enumerated above with cap:runtime_infra, and anything else under /internal/v1
                // is denied even if a run credential carries cap:internal_service.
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
            // Registered last so the binding claims it publishes are the ones the KV controller
            // reads. The other two filters only ever *add* authentication for credentials they can
            // verify (neither can verify a binding token: it is signed with a different key), so they
            // cannot clobber what this one sets.
            .addFilterBefore(pluginKvTokenFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    /**
     * {@code /api/v1/**} means "an authenticated human principal". The
     * service identity is authenticated too, so it is excluded explicitly instead of by naming a
     * role; a user token never carries the service capability.
     */
    private static AuthorizationDecision userPrincipalOnly(Authentication auth) {
        // Note: AnonymousAuthenticationToken#isAuthenticated() is true, so anonymous must be
        // excluded explicitly — otherwise an unauthenticated call would reach the controller and
        // the chain would answer 500 instead of 401.
        boolean anonymous = auth instanceof AnonymousAuthenticationToken;
        // A run Lease carries cap:internal_service for its transport, but it is not the
        // instance-wide service identity: it stands for one run's acting user/session, and
        // /api/v1/mcp is its session-scoped surface. Excluding it here made every legitimate
        // Lease call on that surface a hard 401 before the controller could even authorize it.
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

    /**
     * The plugin KV data plane's URL rule; the contract is the OpenAPI source
     * {@code spec/protocol/http/src/paths/plugin.yaml}.
     *
     * <p>Two different answers on purpose:
     * <ul>
     *   <li><b>feature off</b> — allow the request through. A flagged-off plugin feature
     *       must look like a build without it, and the KV controller is not registered in that case,
     *       so the request falls through to the dispatcher and the error dispatch answers 404. Had
     *       this rule denied instead, the same call would answer 401/403, i.e. the disabled feature
     *       would still be observed as "exists but forbidden" — the opposite of the flag's contract.</li>
     *   <li><b>feature on</b> — require {@link PluginKvTokenFilter#AUTHORITY}, which only
     *       {@link PluginKvTokenFilter} grants after verifying signature and {@code exp}. An
     *       anonymous caller is denied and therefore gets the chain's 401; a caller holding the
     *       internal service token or a user token is authenticated but lacks the authority, and gets
     *       403 — exactly the split the data-plane contract asks for.</li>
     * </ul>
     */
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
        // Expose the login throttle contract so browser clients can read it.
        configuration.setExposedHeaders(List.of("Retry-After", "X-Request-Id"));
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    /**
     * The packaged launcher is the only source of trusted browser origins. An empty value keeps
     * CORS closed (same-origin requests do not need a grant); a wildcard is rejected instead of
     * being normalized because it would erase the per-instance boundary this configuration owns.
     * Values are exact HTTP origins: scheme, host and optional explicit port, with no path,
     * query, fragment or user-info.
     */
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




