package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.RunLeaseOperations;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The exact run-scoped surface of a Lease and the targets it may declare.
 *
 * <p>This is a positive list, not a prefix grant: a Lease is never authorized
 * merely because the path starts with {@code /internal/v1}. Anything outside a
 * rule is denied by the security chain.</p>
 */
@Component
public class RunLeaseEndpointPolicy {

    private record Rule(PathPattern pattern, long operation) {}

    private static final List<Rule> RULES = patternRules();
    private static final Pattern RUN_IN_PATH = Pattern.compile(
            "^/internal/v1/(?:chat|harness)/runs/([0-9a-fA-F-]{36})(?:/.*)?$");
    private static final Pattern SESSION_IN_PATH = Pattern.compile(
            "^/internal/v1/context/([0-9a-fA-F-]{36})(?:/.*)?$");

    private static List<Rule> patternRules() {
        PathPatternParser parser = PathPatternParser.defaultInstance;
        return List.of(
                new Rule(parser.parse("/internal/v1/agent/checkpoints/**"),
                        RunLeaseOperations.AGENT_CHECKPOINT),
                new Rule(parser.parse("/internal/v1/agent/tool-audit/**"),
                        RunLeaseOperations.TOOL_AUDIT),
                new Rule(parser.parse("/internal/v1/context/**"),
                        RunLeaseOperations.CONTEXT),
                new Rule(parser.parse("/internal/v1/chat/runs/**"),
                        RunLeaseOperations.CHAT_RUN),
                new Rule(parser.parse("/internal/v1/attachments/**"),
                        RunLeaseOperations.ATTACHMENT),
                new Rule(parser.parse("/internal/v1/harness/runs/**"),
                        RunLeaseOperations.HARNESS),
                new Rule(parser.parse("/internal/v1/llm/**"),
                        RunLeaseOperations.LLM),
                new Rule(parser.parse("/internal/v1/queries/**"),
                        RunLeaseOperations.POLICY_QUERY),
                new Rule(parser.parse("/internal/v1/provider-leases/**"),
                        RunLeaseOperations.PROVIDER_LEASE),
                new Rule(parser.parse("/internal/v1/agents/**"),
                        RunLeaseOperations.AGENT_SPAWN),
                new Rule(parser.parse("/api/v1/mcp"), RunLeaseOperations.MCP),
                new Rule(parser.parse("/api/v1/mcp/**"), RunLeaseOperations.MCP));
    }

    public long requiredOperation(String path) {
        if (path == null) {
            return 0;
        }
        PathContainer container = PathContainer.parsePath(path);
        return RULES.stream()
                .filter(rule -> rule.pattern().matches(container))
                .mapToLong(Rule::operation)
                .findFirst()
                .orElse(0);
    }

    /** Run id explicitly named by the path, when the route carries one. */
    public String declaredRunId(String path) {
        return firstGroup(RUN_IN_PATH, path);
    }

    /** Session id explicitly named by the path, when the route carries one. */
    public String declaredSessionId(String path) {
        return firstGroup(SESSION_IN_PATH, path);
    }

    private static String firstGroup(Pattern pattern, String path) {
        if (path == null) {
            return null;
        }
        Matcher matcher = pattern.matcher(path);
        return matcher.matches() ? matcher.group(1) : null;
    }
}
