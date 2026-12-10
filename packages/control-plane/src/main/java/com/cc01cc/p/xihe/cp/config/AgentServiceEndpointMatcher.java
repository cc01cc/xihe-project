package com.cc01cc.p.xihe.cp.config;

import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.List;
import java.util.Locale;

/**
 * The complete connection-scoped surface of the Agent service credential.
 *
 * <p>Startup configuration sync runs before any ChatRun exists, so it cannot
 * carry a run Lease. This matcher keeps that exception narrow: one read-only
 * config endpoint, with method and path both checked. Everything else remains
 * run-scoped or Runtime-only.</p>
 */
@Component
public class AgentServiceEndpointMatcher {

    public static final String CONFIG_EFFECTIVE =
            "/internal/v1/config/effective/*";

    private record Rule(HttpMethod method, PathPattern pattern) {}

    private static final List<Rule> RULES = List.of(
            new Rule(HttpMethod.GET,
                    PathPatternParser.defaultInstance.parse(CONFIG_EFFECTIVE)));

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
        return RULES.stream().anyMatch(rule ->
                rule.method().equals(requested) && rule.pattern().matches(container));
    }
}
