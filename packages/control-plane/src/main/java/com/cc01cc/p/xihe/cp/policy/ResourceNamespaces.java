package com.cc01cc.p.xihe.cp.policy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class ResourceNamespaces {
    public enum Matcher { EXACT, PREFIX, TREE }
    public enum Grantability {
        GRANTABLE,
        EVALUATION_ONLY,
        CONTEXT_RESERVED,
        UNKNOWN
    }
    public record Namespace(String name, Matcher matcher, Grantability grantability) {}
    public static final String FS = "fs";
    public static final String PHYS = "phys";
    public static final String CREDENTIAL = "credential";
    public static final String SKILL = "skill";
    public static final String MCP = "mcp";
    public static final String WORKSPACE_CONTEXT = "workspace";
    public static final String SESSION_CONTEXT = "session";
    public static final String ORG_TREE = "org";
    public static final String AGENT_UNIT = "agent-unit";
    public static final String AGENT = "agent";
    public static final String WILDCARD = "*";
    public static final String REQUEST_RESOURCE = "$request";
    public static final String FS_PREFIX = FS + ":";
    public static final String PHYS_PREFIX = PHYS + ":";
    public static final String CREDENTIAL_PREFIX = CREDENTIAL + ":";
    public static final String CREDENTIAL_WILDCARD = CREDENTIAL_PREFIX + WILDCARD;
    public static final String SKILL_PREFIX = SKILL + ":";
    public static final String MCP_PREFIX = MCP + ":";
    public static final String MCP_WILDCARD = MCP_PREFIX + WILDCARD;
    public static final String AGENT_UNIT_PREFIX = AGENT_UNIT + ":";
    public static final String AGENT_PREFIX = AGENT + ":";
    public static final Set<String> BUILTIN_MCP_SERVER_IDS = Set.of("__system__", "__cp__");
    private static final Pattern MCP_CANONICAL =
            Pattern.compile("^[a-z0-9._-]+(~[0-9a-f]{8})?$");
    private static final Pattern UUID_TEXT =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    private static final int MCP_SLUG_MAX = 48;
    private static final Map<String, Namespace> REGISTRY = registry();
    private ResourceNamespaces() {}
    private static Map<String, Namespace> registry() {
        Map<String, Namespace> namespaces = new LinkedHashMap<>();
        register(namespaces, FS, Matcher.PREFIX, Grantability.GRANTABLE);
        register(namespaces, PHYS, Matcher.PREFIX, Grantability.EVALUATION_ONLY);
        register(namespaces, CREDENTIAL, Matcher.EXACT, Grantability.GRANTABLE);
        register(namespaces, SKILL, Matcher.PREFIX, Grantability.GRANTABLE);
        register(namespaces, MCP, Matcher.EXACT, Grantability.GRANTABLE);
        register(namespaces, AGENT_UNIT, Matcher.TREE, Grantability.EVALUATION_ONLY);
        register(namespaces, AGENT, Matcher.EXACT, Grantability.EVALUATION_ONLY);
        return Collections.unmodifiableMap(namespaces);
    }
    private static void register(Map<String, Namespace> into, String name, Matcher matcher,
                                 Grantability grantability) {
        into.put(name, new Namespace(name, matcher, grantability));
    }
    public static Set<Namespace> registered() {
        return Set.copyOf(REGISTRY.values());
    }
    public static Optional<Namespace> find(String namespace) {
        return Optional.ofNullable(namespace == null ? null : REGISTRY.get(namespace));
    }
    public static String namespaceOf(String resource) {
        if (resource == null) {
            return null;
        }
        String value = resource.trim();
        if (!PathKey.isSchemeValue(value)) {
            return null;
        }
        return value.substring(0, value.indexOf(':'));
    }
    public static String valueOf(String resource) {
        if (resource == null || !PathKey.isSchemeValue(resource.trim())) {
            return null;
        }
        return resource.trim().substring(resource.trim().indexOf(':') + 1);
    }
    public static Grantability grantabilityOf(String resource) {
        if (resource == null || resource.isBlank()) {
            return Grantability.UNKNOWN;
        }
        String value = resource.trim();
        if (WILDCARD.equals(value)) {
            return Grantability.GRANTABLE;
        }
        String namespace = namespaceOf(value);
        if (namespace == null) {
            return Grantability.GRANTABLE;
        }
        Optional<Namespace> registered = find(namespace);
        if (registered.isPresent()) {
            return registered.get().grantability();
        }
        if (WORKSPACE_CONTEXT.equals(namespace) || SESSION_CONTEXT.equals(namespace)) {
            return Grantability.CONTEXT_RESERVED;
        }
        return Grantability.UNKNOWN;
    }
    public static boolean isUnknownNamespace(String resource) {
        return grantabilityOf(resource) == Grantability.UNKNOWN;
    }
    public static Matcher matcherOf(String resource) {
        return find(namespaceOf(resource)).map(Namespace::matcher).orElse(null);
    }
    public static String canonicalResourceFor(String actionClass) {
        if (ToolFaceRegistry.isApproveActionClass(actionClass)) {
            return REQUEST_RESOURCE;
        }
        return ToolFaceRegistry.isCredentialActionClass(actionClass)
                ? CREDENTIAL_WILDCARD
                : WILDCARD;
    }
    public static boolean isRequestResource(String resource) {
        return REQUEST_RESOURCE.equals(resource);
    }
    public static boolean isBuiltinMcpServerId(String serverId) {
        return serverId != null && BUILTIN_MCP_SERVER_IDS.contains(serverId.trim());
    }
    public static boolean isMcpResource(String resource) {
        return MCP.equals(namespaceOf(resource));
    }
    public static String agentUnitResource(String ltreePath) {
        if (ltreePath == null || ltreePath.isBlank()) {
            return null;
        }
        return AGENT_UNIT_PREFIX + ltreePath.trim().replace('.', '/');
    }
    public static String agentResource(java.util.UUID principalId) {
        return principalId == null ? null : AGENT_PREFIX + principalId;
    }
    public static boolean mcpChannelRequiresExplicitGrant(String ceiling, String candidate) {
        return isMcpResource(candidate) && !isMcpResource(ceiling);
    }
    public static String canonicalMcpServerId(String rawServerId) {
        if (rawServerId == null) {
            return null;
        }
        String lower = rawServerId.trim().toLowerCase(java.util.Locale.ROOT);
        if (lower.isEmpty()) {
            return null;
        }
        if (UUID_TEXT.matcher(lower).matches()) {
            return lower;
        }
        if (MCP_CANONICAL.matcher(lower).matches()) {
            return lower;
        }
        String slug = lower.replaceAll("[^a-z0-9._-]+", "-")
                .replaceAll("-{2,}", "-")
                .replaceAll("^-+", "")
                .replaceAll("-+$", "");
        if (slug.isEmpty()) {
            slug = "server";
        }
        if (slug.length() > MCP_SLUG_MAX) {
            slug = slug.substring(0, MCP_SLUG_MAX).replaceAll("-+$", "");
        }
        return slug + "~" + shortHash(lower);
    }
    public static String mcpServerResource(String rawServerId) {
        if (isBuiltinMcpServerId(rawServerId)) {
            return null;
        }
        String canonical = canonicalMcpServerId(rawServerId);
        return canonical == null ? null : MCP_PREFIX + canonical;
    }
    public static boolean isPathResource(String resource) {
        String namespace = namespaceOf(resource);
        return namespace == null || FS.equals(namespace) || PHYS.equals(namespace);
    }
    private static String shortHash(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JVM", impossible);
        }
    }
    public static boolean matches(Matcher matcher, String pattern, String value) {
        if (matcher == null || pattern == null || value == null) {
            return false;
        }
        if (WILDCARD.equals(pattern)) {
            return !isMcpResource(value);
        }
        String patternNamespace = namespaceOf(pattern);
        String valueNamespace = namespaceOf(value);
        if (patternNamespace == null || valueNamespace == null) {
            return pattern.equals(value);
        }
        if (!patternNamespace.equals(valueNamespace)) {
            return false;
        }
        String patternValue = valueOf(pattern);
        String candidate = valueOf(value);
        if (patternValue == null || candidate == null) {
            return false;
        }
        if (WILDCARD.equals(patternValue)) {
            return true;
        }
        boolean equal = patternValue.equals(candidate);
        if (matcher == Matcher.EXACT) {
            return equal;
        }
        return equal || candidate.startsWith(patternValue + "/");
    }
    public static String normalize(String resource) {
        if (resource == null) {
            return null;
        }
        String value = resource.trim();
        if (WILDCARD.equals(value)) {
            return WILDCARD;
        }
        String namespace = namespaceOf(value);
        if (namespace == null) {
            return PathKey.lexicalPattern(value);
        }
        String normalizedValue = PathKey.lexicalPattern(valueOf(value));
        return normalizedValue == null
                ? null
                : namespace.toLowerCase(java.util.Locale.ROOT) + ":" + normalizedValue;
    }
    public static String registeredNames() {
        return REGISTRY.keySet().stream().collect(Collectors.joining("/"));
    }
}
