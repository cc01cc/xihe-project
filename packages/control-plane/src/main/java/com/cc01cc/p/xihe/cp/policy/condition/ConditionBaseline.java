package com.cc01cc.p.xihe.cp.policy.condition;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public final class ConditionBaseline {
    public static final String CODE_KEY_UNREGISTERED = "condition-key-unregistered";
    public static final String CODE_FIELD_MISSING = "condition-field-missing";
    private ConditionBaseline() {
    }
    public record Failure(String key, String code) {
    }
    public record Result(boolean satisfied, List<Failure> failures) {
        public Result {
            failures = failures == null ? List.of() : List.copyOf(failures);
        }
        public static Result allSatisfied() {
            return new Result(true, List.of());
        }
    }
    public static Result check(Collection<Condition> conditions, ConditionContext context) {
        if (conditions == null || conditions.isEmpty()) {
            return Result.allSatisfied();
        }
        ConditionContext fields = context == null ? ConditionContext.EMPTY : context;
        List<Failure> unregistered = new ArrayList<>();
        for (Condition condition : conditions) {
            String key = condition == null ? null : condition.key();
            if (!ConditionKeys.isRegistered(key)) {
                unregistered.add(new Failure(key, CODE_KEY_UNREGISTERED));
            }
        }
        if (!unregistered.isEmpty()) {
            return new Result(false, unregistered);
        }
        List<Failure> missing = new ArrayList<>();
        for (Condition condition : conditions) {
            String key = condition.key();
            if (!fields.has(key)) {
                missing.add(new Failure(key, CODE_FIELD_MISSING));
            }
        }
        return missing.isEmpty() ? Result.allSatisfied() : new Result(false, missing);
    }
}
