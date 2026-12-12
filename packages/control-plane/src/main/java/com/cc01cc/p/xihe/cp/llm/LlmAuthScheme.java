package com.cc01cc.p.xihe.cp.llm;

import java.util.LinkedHashMap;
import java.util.Map;

public enum LlmAuthScheme {
    BEARER,
    API_KEY,
    ANTHROPIC;
    public String token() {
        return switch (this) {
            case BEARER -> "bearer";
            case API_KEY -> "api-key";
            case ANTHROPIC -> "anthropic";
        };
    }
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
