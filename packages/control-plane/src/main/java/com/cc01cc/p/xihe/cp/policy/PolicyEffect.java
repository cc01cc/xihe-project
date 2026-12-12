package com.cc01cc.p.xihe.cp.policy;

/**
 * Rule effect. See {@code spec/approval.md} for the approval model.
 * `locked` rules may only carry DENY or ASK (enforced at construction).
 */
public enum PolicyEffect {
    ALLOW,
    ASK,
    DENY
}
