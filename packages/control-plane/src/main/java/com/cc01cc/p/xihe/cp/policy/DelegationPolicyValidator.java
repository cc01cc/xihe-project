package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

public final class DelegationPolicyValidator {
    public static final String KEY_MAX_COUNT = "maxCount";
    public static final String KEY_MAX_DEPTH = "maxDepth";
    public static final int HARD_MAX_COUNT = 1000;
    public static final int HARD_MAX_DEPTH = 10;
    private static final Set<String> ALLOWED_KEYS = Set.of(KEY_MAX_COUNT, KEY_MAX_DEPTH);
    private DelegationPolicyValidator() {}
    public record DelegationLimits(int maxCount, int maxDepth) {}
    public static JsonNode validate(JsonNode policy) {
        parse(policy, HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        return policy == null || policy.isNull() ? null : policy.deepCopy();
    }
    public static DelegationLimits limits(JsonNode policy, int defaultMaxCount, int defaultMaxDepth) {
        parse(policy, HttpStatus.CONFLICT, "DELEGATION_POLICY_INVALID");
        int maxCount = readInt(policy, KEY_MAX_COUNT, defaultMaxCount);
        int maxDepth = readInt(policy, KEY_MAX_DEPTH, defaultMaxDepth);
        return new DelegationLimits(Math.min(maxCount, HARD_MAX_COUNT), Math.min(maxDepth, HARD_MAX_DEPTH));
    }
    private static void parse(JsonNode policy, HttpStatus status, String code) {
        if (policy == null || policy.isNull()) {
            return;
        }
        if (!policy.isObject()) {
            throw invalid(status, code, "delegationPolicy must be an object with maxCount/maxDepth, or null");
        }
        List<String> unknown = new ArrayList<>();
        Iterator<String> names = policy.propertyNames().iterator();
        while (names.hasNext()) {
            String name = names.next();
            if (!ALLOWED_KEYS.contains(name)) {
                unknown.add(name);
            }
        }
        if (!unknown.isEmpty()) {
            throw invalid(status, code, "delegationPolicy accepts only maxCount and maxDepth; unknown key(s): "
                    + String.join(", ", unknown));
        }
        requireCountInteger(policy, status, code);
        requireDepthInteger(policy, status, code);
    }
    private static void requireCountInteger(JsonNode policy, HttpStatus status, String code) {
        JsonNode value = policy.get(KEY_MAX_COUNT);
        if (value == null || value.isNull()) {
            return;
        }
        if (!value.isIntegralNumber()) {
            throw invalid(status, code, "delegationPolicy.maxCount must be an integer >= 0");
        }
        if (value.asInt() < 0) {
            throw invalid(status, code, "delegationPolicy.maxCount must be >= 0 "
                    + "(0 disables delegation; a negative budget is meaningless)");
        }
        if (value.asInt() > HARD_MAX_COUNT) {
            throw invalid(status, code, "delegationPolicy.maxCount must not exceed the hard ceiling "
                    + HARD_MAX_COUNT);
        }
    }
    private static void requireDepthInteger(JsonNode policy, HttpStatus status, String code) {
        JsonNode value = policy.get(KEY_MAX_DEPTH);
        if (value == null || value.isNull()) {
            return;
        }
        if (!value.isIntegralNumber()) {
            throw invalid(status, code, "delegationPolicy.maxDepth must be an integer >= 1");
        }
        if (value.asInt() < 1) {
            throw invalid(status, code, "delegationPolicy.maxDepth must be >= 1");
        }
        if (value.asInt() > HARD_MAX_DEPTH) {
            throw invalid(status, code, "delegationPolicy.maxDepth must not exceed the hard ceiling "
                    + HARD_MAX_DEPTH);
        }
    }
    private static int readInt(JsonNode policy, String key, int fallback) {
        JsonNode value = policy == null ? null : policy.get(key);
        return value == null || value.isNull() ? fallback : value.asInt();
    }
    private static CpApiException invalid(HttpStatus status, String code, String detail) {
        return new CpApiException(status, code, detail);
    }
}
