package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Instance-level runtime env policy and the single CP resolver for a Job's effective env.
 *
 * <p>The request's env map is never an authorization source. It can only override a
 * non-secret key already declared by the workspace. The resolved map and its explicit
 * allowlist are separate values handed to Runtime.</p>
 */
@Component
public class WorkspaceEnvPolicy {

    public static final String CODE_KEY_NOT_ALLOWED = "RUNTIME_ENV_KEY_NOT_ALLOWED";
    public static final String CODE_KEY_NOT_DECLARED = "RUNTIME_ENV_KEY_NOT_DECLARED";
    public static final String CODE_DUPLICATE_KEY = "RUNTIME_ENV_DUPLICATE_KEY";
    public static final String CODE_VALUE_INVALID = "RUNTIME_ENV_VALUE_INVALID";
    public static final String CODE_LIMIT_EXCEEDED = "RUNTIME_ENV_LIMIT_EXCEEDED";
    public static final String CODE_SECRET_REFS_UNSUPPORTED = "RUNTIME_ENV_SECRET_REFS_UNSUPPORTED";

    private static final Pattern KEY_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,127}$");
    private static final Set<String> SYSTEM_RESERVED = Set.of(
            "PATH", "PATHEXT", "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR", "COMSPEC",
            "TEMP", "TMP", "HOME", "TMPDIR", "USERPROFILE", "APPDATA", "LOCALAPPDATA",
            "PROGRAMDATA", "PROGRAMFILES", "PROGRAMFILES(X86)", "OS",
            "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE");

    private final Set<String> allowedKeys;
    private final Map<String, String> defaultValues;
    private final int maxVars;
    private final int maxValueLength;

    /** Test/default construction: a small non-secret allowlist and no instance defaults. */
    public WorkspaceEnvPolicy() {
        this("NODE_ENV,PYTHONUNBUFFERED,PYTHONIOENCODING,TZ", "", "32", "4096");
    }

    @Autowired
    public WorkspaceEnvPolicy(
            @Value("${cp.workspace.runtime-env.allowed-keys:NODE_ENV,PYTHONUNBUFFERED,PYTHONIOENCODING,TZ}")
            String allowedKeys,
            @Value("${cp.workspace.runtime-env.defaults:}") String defaults,
            @Value("${cp.workspace.runtime-env.max-vars:32}") String maxVars,
            @Value("${cp.workspace.runtime-env.max-value-length:4096}") String maxValueLength) {
        this.allowedKeys = parseKeys(allowedKeys);
        this.defaultValues = parseDefaults(defaults, this.allowedKeys);
        this.maxVars = parseBound(maxVars, "cp.workspace.runtime-env.max-vars");
        this.maxValueLength = parseBound(maxValueLength, "cp.workspace.runtime-env.max-value-length");
    }

    public WorkspaceEnvDeclaration normalizeDeclaration(WorkspaceEnvDeclaration declaration) {
        WorkspaceEnvDeclaration raw = declaration == null ? WorkspaceEnvDeclaration.empty() : declaration;
        if (!raw.secretRefs().isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_SECRET_REFS_UNSUPPORTED,
                    "secretRefs require credential-use resolution and are not enabled in this release");
        }
        if (raw.vars().size() > maxVars) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_LIMIT_EXCEEDED,
                    "runtimeEnv.vars exceeds the instance limit of " + maxVars);
        }
        Map<String, String> normalized = new TreeMap<>();
        for (Map.Entry<String, String> entry : raw.vars().entrySet()) {
            String key = requireKey(entry.getKey());
            if (normalized.containsKey(key)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_DUPLICATE_KEY,
                        "runtimeEnv.vars contains keys that differ only by case: " + key);
            }
            requireWorkspaceWritableKey(key);
            requireValue(key, entry.getValue());
            normalized.put(key, entry.getValue());
        }
        return new WorkspaceEnvDeclaration(normalized, List.of());
    }

    /**
     * Resolves one Job env. Unauthorized or undeclared request keys fail before a Job
     * row or Runtime call is created.
     */
    public ResolvedEnvelope resolveForJob(Workspace workspace, Map<String, String> requestEnv) {
        WorkspaceEnvDeclaration declaration = normalizeStored(
                WorkspaceEnvDeclaration.fromSandboxSpec(workspace == null ? null : workspace.getSandboxSpec()));
        Map<String, String> effective = new TreeMap<>();
        Map<String, String> sources = new LinkedHashMap<>();
        defaultValues.forEach((key, value) -> {
            effective.put(key, value);
            sources.put(key, "instance-default");
        });
        declaration.vars().forEach((key, value) -> {
            effective.put(key, value);
            sources.put(key, "workspace");
        });
        if (requestEnv != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (Map.Entry<String, String> entry : requestEnv.entrySet()) {
                String key = requireKey(entry.getKey());
                if (!seen.add(key)) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_DUPLICATE_KEY,
                            "env contains keys that differ only by case: " + key);
                }
                if (!declaration.vars().containsKey(key)) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_KEY_NOT_DECLARED,
                            "Job env key is not declared by the workspace: " + key);
                }
                requireValue(key, entry.getValue());
                effective.put(key, entry.getValue());
                sources.put(key, "request");
            }
        }
        List<AuditEntry> audit = effective.entrySet().stream()
                .map(entry -> new AuditEntry(entry.getKey(), sources.get(entry.getKey()),
                        fingerprint(entry.getValue()), entry.getValue().length()))
                .toList();
        return new ResolvedEnvelope(Map.copyOf(effective), List.copyOf(effective.keySet()), audit);
    }

    /** Read-only metadata projection; secret values are never returned. */
    public Map<String, Object> view(Workspace workspace, boolean includeValues, boolean canReadValues) {
        WorkspaceEnvDeclaration declaration =
                WorkspaceEnvDeclaration.fromSandboxSpec(workspace == null ? null : workspace.getSandboxSpec());
        List<Map<String, Object>> vars = declaration.vars().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("key", entry.getKey());
                    item.put("source", "workspace");
                    item.put("valuePresent", entry.getValue() != null);
                    item.put("value", includeValues && canReadValues ? entry.getValue() : null);
                    return item;
                }).toList();
        List<Map<String, Object>> secretRefs = declaration.secretRefs().stream()
                .map(ref -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("key", ref.key());
                    item.put("credentialId", ref.credentialId());
                    item.put("field", ref.field());
                    item.put("source", "workspace");
                    item.put("status", "missing");
                    item.put("resolvable", false);
                    return item;
                }).toList();
        Map<String, Map<String, Object>> effective = new TreeMap<>();
        defaultValues.forEach((key, value) -> effective.put(key, effectiveEntry(key, "instance-default", false, true)));
        declaration.vars().forEach((key, value) -> effective.put(key,
                effectiveEntry(key, "workspace", false, allowedKeys.contains(key) && !isReserved(key))));
        declaration.secretRefs().forEach(ref -> effective.put(requireKey(ref.key()),
                effectiveEntry(ref.key(), "workspace", true, false)));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("vars", vars);
        result.put("secretRefs", secretRefs);
        result.put("effective", new ArrayList<>(effective.values()));
        result.put("policy", policyView());
        return result;
    }

    public Map<String, Object> policyView() {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("allowedKeys", allowedKeys.stream().sorted().toList());
        policy.put("reservedKeys", reservedKeys().stream().sorted().toList());
        policy.put("defaultKeys", defaultValues.keySet().stream().sorted().toList());
        policy.put("maxVars", maxVars);
        policy.put("maxValueLength", maxValueLength);
        return policy;
    }

    public static String fingerprint(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(String.valueOf(value).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private WorkspaceEnvDeclaration normalizeStored(WorkspaceEnvDeclaration declaration) {
        if (!declaration.secretRefs().isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_SECRET_REFS_UNSUPPORTED,
                    "workspace runtimeEnv.secretRefs cannot be resolved by this release");
        }
        Map<String, String> normalized = new TreeMap<>();
        for (Map.Entry<String, String> entry : declaration.vars().entrySet()) {
            String key = requireKey(entry.getKey());
            requireWorkspaceWritableKey(key);
            requireValue(key, entry.getValue());
            normalized.put(key, entry.getValue());
        }
        return new WorkspaceEnvDeclaration(normalized, List.of());
    }

    private void requireWorkspaceWritableKey(String key) {
        if (!allowedKeys.contains(key) || isReserved(key)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_KEY_NOT_ALLOWED,
                    "runtime env key is not allowed by the instance policy: " + key);
        }
    }

    private void requireValue(String key, String value) {
        if (value == null || value.indexOf('\0') >= 0) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_VALUE_INVALID,
                    "runtime env value is invalid for key: " + key);
        }
        if (value.length() > maxValueLength) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_LIMIT_EXCEEDED,
                    "runtime env value exceeds the instance limit for key: " + key);
        }
    }

    private static String requireKey(String key) {
        String trimmed = key == null ? "" : key.trim();
        if (!KEY_PATTERN.matcher(trimmed).matches()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_VALUE_INVALID,
                    "runtime env key is invalid");
        }
        return trimmed.toUpperCase(Locale.ROOT);
    }

    private static boolean isReserved(String key) {
        return key.startsWith("XIHE_") || SYSTEM_RESERVED.contains(key);
    }

    private static Set<String> reservedKeys() {
        Set<String> reserved = new LinkedHashSet<>(SYSTEM_RESERVED);
        reserved.add("XIHE_*");
        return reserved;
    }

    private static Set<String> parseKeys(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> keys = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String key = part.trim();
            if (key.isEmpty()) {
                continue;
            }
            String normalized = requireKey(key);
            if (!isReserved(normalized)) {
                keys.add(normalized);
            }
        }
        return Set.copyOf(keys);
    }

    private static Map<String, String> parseDefaults(String raw, Set<String> allowed) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        Map<String, String> defaults = new TreeMap<>();
        for (String part : raw.split(";")) {
            int split = part.indexOf('=');
            if (split <= 0) {
                throw new IllegalStateException(
                        "cp.workspace.runtime-env.defaults must use KEY=value;KEY=value");
            }
            String key = requireKey(part.substring(0, split));
            if (!allowed.contains(key) || isReserved(key)) {
                throw new IllegalStateException(
                        "runtime env default key is outside the instance allowlist: " + key);
            }
            String value = part.substring(split + 1);
            if (value.indexOf('\0') >= 0) {
                throw new IllegalStateException("runtime env default contains NUL: " + key);
            }
            defaults.put(key, value);
        }
        return Map.copyOf(defaults);
    }

    private static int parseBound(String raw, String property) {
        try {
            int value = Integer.parseInt(raw == null ? "" : raw.trim());
            if (value < 0) {
                throw new NumberFormatException("negative");
            }
            return value;
        } catch (NumberFormatException error) {
            throw new IllegalStateException(property + " must be a non-negative integer", error);
        }
    }

    private static Map<String, Object> effectiveEntry(
            String key, String source, boolean secret, boolean resolvable) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("key", key);
        item.put("source", source);
        item.put("secret", secret);
        item.put("resolvable", resolvable);
        return item;
    }

    public record AuditEntry(String key, String source, String fingerprint, int length) {
    }

    public record ResolvedEnvelope(
            Map<String, String> env,
            List<String> envAllowlist,
            List<AuditEntry> audit) {
    }
}
