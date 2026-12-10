package com.cc01cc.p.xihe.cp.config;

import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.List;
import java.util.Locale;

/**
 * The complete Runtime infrastructure callback surface.
 *
 * <p>Path and method must both match. Any other CP endpoint is outside the
 * Runtime service credential's authority.</p>
 */
@Component
public class RuntimeInfraEndpointMatcher {

    public static final String EXECUTION_SPEC =
            "/internal/v1/runtime/workspaces/*/execution-spec";
    public static final String STDIO_SERVERS =
            "/internal/v1/workspaces/*/stdio-servers";
    public static final String OAUTH_TOKEN = "/internal/v1/oauth/token";
    public static final String HEARTBEAT = "/internal/v1/runtime/heartbeat";
    public static final String LATE_TERMINATION =
            "/internal/v1/mcp/invocations/*/late-termination";
    public static final String WORKSPACE_EVENTS =
            "/internal/v1/runtime/workspaces/*/events";
    public static final String CHANNEL = "/internal/v1/channel";
    /** E2E harness barrier: service-token only, and only when the e2e profile exists. */
    public static final String E2E_GUIDANCE_BARRIER = "/internal/v1/e2e/guidance-barrier/**";

    private record Rule(HttpMethod method, PathPattern pattern) {}

    private static final List<Rule> RULES = patternRules();

    private static List<Rule> patternRules() {
        PathPatternParser parser = PathPatternParser.defaultInstance;
        return List.of(
                new Rule(HttpMethod.GET, parser.parse(EXECUTION_SPEC)),
                new Rule(HttpMethod.GET, parser.parse(STDIO_SERVERS)),
                new Rule(HttpMethod.POST, parser.parse(OAUTH_TOKEN)),
                new Rule(HttpMethod.POST, parser.parse(HEARTBEAT)),
                new Rule(HttpMethod.POST, parser.parse(LATE_TERMINATION)),
                new Rule(HttpMethod.POST, parser.parse(WORKSPACE_EVENTS)),
                new Rule(HttpMethod.GET, parser.parse(CHANNEL)),
                new Rule(HttpMethod.GET, parser.parse(E2E_GUIDANCE_BARRIER)),
                new Rule(HttpMethod.POST, parser.parse(E2E_GUIDANCE_BARRIER)));
    }

    public boolean matches(String method, String path) {
        if (method == null || path == null) {
            return false;
        }
        HttpMethod requested;
        try {
            requested = HttpMethod.valueOf(method.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalidMethod) {
            return false;
        }
        PathContainer container = PathContainer.parsePath(path);
        return RULES.stream()
                .anyMatch(rule -> rule.method().equals(requested)
                        && rule.pattern().matches(container));
    }
}
