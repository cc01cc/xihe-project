package com.cc01cc.p.xihe.cp.llm;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Outbound authentication header family declared by an api-input-types entry's
 * {@code authScheme} field (task-1201).
 *
 * <p>Mirrors the Agent's three-way header construction at {@code llm/api_sender.py:577-585}: the
 * anthropic family adds {@code x-api-key} plus the static {@code anthropic-version}, the responses
 * family uses the bare {@code api-key} header, everything else uses {@code Authorization: Bearer}.
 * The scheme is a plain string in the registry so the immutable-scalar contract of
 * {@code ApiInputTypeService} is preserved without editing that service.</p>
 *
 * <p>The key is carried only in the returned header map (in memory); callers must never log it.</p>
 */
public enum LlmAuthScheme {

    BEARER,
    API_KEY,
    ANTHROPIC;

    /** Registry token for this scheme. */
    public String token() {
        return switch (this) {
            case BEARER -> "bearer";
            case API_KEY -> "api-key";
            case ANTHROPIC -> "anthropic";
        };
    }

    /**
     * Fail-closed parse of the registry token. An absent/unknown token is a contract break, never a
     * silent default: an unknown scheme would otherwise dispatch the request unauthenticated.
     */
    public static LlmAuthScheme parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("API Type is missing authScheme");
        }
        return switch (value.trim()) {
            case "bearer" -> BEARER;
            case "api-key" -> API_KEY;
            case "anthropic" -> ANTHROPIC;
            default -> throw new IllegalArgumentException("Unknown authScheme: " + value);
        };
    }

    /**
     * Outbound auth headers for the given key. A null/blank key yields no secret header (the provider
     * rejects it), but the static companion header of the scheme is still emitted, matching the Agent.
     */
    public Map<String, String> headers(String apiKey) {
        Map<String, String> headers = new LinkedHashMap<>();
        boolean hasKey = apiKey != null && !apiKey.isEmpty();
        switch (this) {
            case ANTHROPIC -> {
                headers.put("anthropic-version", "2023-06-01");
                if (hasKey) {
                    headers.put("x-api-key", apiKey);
                }
            }
            case API_KEY -> {
                if (hasKey) {
                    headers.put("api-key", apiKey);
                }
            }
            case BEARER -> {
                if (hasKey) {
                    headers.put("Authorization", "Bearer " + apiKey);
                }
            }
        }
        return headers;
    }
}
