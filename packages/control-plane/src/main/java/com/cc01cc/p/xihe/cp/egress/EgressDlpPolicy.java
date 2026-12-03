package com.cc01cc.p.xihe.cp.egress;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * DLP policy for credential-bearing outbound tool calls.
 *
 * <p>The policy is a side-channel decision, not a second URL allowlist:
 * {@link OutboundUrlPolicy} remains the structural network gate. Observe and
 * warn never block. Enforce blocks only when a credential is used against an
 * unbound host or a host bound to a different credential.</p>
 */
@Component
public class EgressDlpPolicy {

    public enum Mode { OBSERVE, WARN, ENFORCE }

    public enum Scope { PROVIDER, CONNECTION, TOOL, TARGET }

    public enum Outcome { OBSERVED, WARNED, ENFORCED }

    public record Binding(String scope, String key, Mode mode) {}

    /**
     * Read-only binding facts. Implementations must return only host names
     * already persisted on provider connections; they must never resolve DNS
     * or widen the network allowlist.
     */
    public interface BindingResolver {
        Optional<BindingFacts> find(String credentialId);

        BindingResolver EMPTY = credentialId -> Optional.empty();
    }

    public record BindingFacts(String credentialId, String boundHost) {
        public BindingFacts {
            if (credentialId == null || credentialId.isBlank()) {
                throw new IllegalArgumentException("credentialId is required");
            }
        }
    }

    public record Decision(
            Outcome outcome,
            Mode mode,
            Scope scope,
            String reason,
            String targetHost,
            boolean credentialTargetBound) {

        public boolean blocked() {
            return outcome == Outcome.ENFORCED;
        }
    }

    private final Mode defaultMode;
    private final List<Binding> bindings;

    @Autowired
    public EgressDlpPolicy(
            @Value("${cp.egress.dlp.mode:observe}") String mode,
            @Value("${cp.egress.dlp.bindings:}") String bindings) {
        this(parseMode(mode), parseBindings(bindings));
    }

    public EgressDlpPolicy(Mode defaultMode, List<Binding> bindings) {
        this.defaultMode = defaultMode == null ? Mode.OBSERVE : defaultMode;
        this.bindings = List.copyOf(bindings == null ? List.of() : bindings);
    }

    public static EgressDlpPolicy observeByDefault() {
        return new EgressDlpPolicy(Mode.OBSERVE, List.of());
    }

    public Decision evaluate(String host, BindingFacts facts, String credentialId, String toolName) {
        String targetHost = normalizeHost(host);
        String boundHost = facts == null ? null : facts.boundHost();
        boolean targetBound = targetHost.isBlank()
                || (boundHost != null && normalizeHost(boundHost).equals(targetHost));
        boolean credentialMatches = facts != null
                && credentialId != null
                && credentialId.equals(facts.credentialId());

        String reason;
        if (targetHost.isBlank()) {
            reason = "target_host_unresolved";
        } else if (facts == null) {
            reason = "credential_binding_unavailable";
        } else if (boundHost == null || normalizeHost(boundHost).isBlank()) {
            reason = "credential_target_unbound";
        } else if (!targetBound) {
            reason = "credential_target_mismatch";
        } else if (!credentialMatches) {
            reason = "credential_binding_mismatch";
        } else {
            reason = "credential_target_bound";
        }

        Mode mode = resolveMode(toolName, targetHost);
        boolean violation = !targetHost.isBlank()
                && (facts == null || !targetBound || !credentialMatches);
        Outcome outcome = !violation
                ? Outcome.OBSERVED
                : mode == Mode.ENFORCE
                        ? Outcome.ENFORCED
                        : mode == Mode.WARN
                                ? Outcome.WARNED
                                : Outcome.OBSERVED;
        return new Decision(outcome, mode, resolveScope(toolName, targetHost),
                reason, targetHost, targetBound && credentialMatches);
    }

    private Mode resolveMode(String toolName, String targetHost) {
        for (Binding binding : bindings) {
            if (matches(binding, toolName, targetHost)) {
                return binding.mode();
            }
        }
        return defaultMode;
    }

    private Scope resolveScope(String toolName, String targetHost) {
        for (Binding binding : bindings) {
            if (matches(binding, toolName, targetHost)) {
                return Scope.valueOf(binding.scope().toUpperCase(Locale.ROOT));
            }
        }
        return targetHost == null || targetHost.isBlank() ? Scope.TOOL : Scope.TARGET;
    }

    private static boolean matches(Binding binding, String toolName, String targetHost) {
        if (binding == null || binding.key() == null || binding.key().isBlank()) {
            return false;
        }
        String key = binding.key().trim().toLowerCase(Locale.ROOT);
        String tool = toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
        String host = targetHost == null ? "" : targetHost.toLowerCase(Locale.ROOT);
        return switch (binding.scope()) {
            case "tool" -> key.equals(tool);
            case "target" -> key.equals(host);
            default -> true;
        };
    }

    private static Mode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return Mode.OBSERVE;
        }
        try {
            return Mode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(
                    "cp.egress.dlp.mode must be observe, warn or enforce", invalid);
        }
    }

    private static List<Binding> parseBindings(String raw) {
        List<Binding> parsed = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return parsed;
        }
        for (String entry : raw.split(";")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int first = trimmed.indexOf(':');
            int second = first < 0 ? -1 : trimmed.indexOf(':', first + 1);
            if (first < 1 || second < 0 || second == trimmed.length() - 1) {
                throw new IllegalArgumentException(
                        "cp.egress.dlp.bindings entries must be scope:key:mode");
            }
            String scope = trimmed.substring(0, first).trim().toLowerCase(Locale.ROOT);
            String key = trimmed.substring(first + 1, second).trim();
            String mode = trimmed.substring(second + 1).trim();
            if (!List.of("provider", "connection", "tool", "target").contains(scope)) {
                throw new IllegalArgumentException(
                        "cp.egress.dlp.bindings scope must be provider, connection, tool or target");
            }
            parsed.add(new Binding(scope, key, parseMode(mode)));
        }
        return parsed;
    }

    static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String value = host.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        return value;
    }

    public static String hostFromUrl(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(url.trim());
            return normalizeHost(uri.getHost());
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }
}
