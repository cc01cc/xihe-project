package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.policy.ResourceKey;
import org.springframework.http.HttpStatus;

public class ResourceExhaustedException extends CpApiException {
    private final int retryAfterSeconds;
    private final ResourceKey key;
    public ResourceExhaustedException(ResourceKey key, int retryAfterSeconds, String detail) {
        super(HttpStatus.TOO_MANY_REQUESTS, "RESOURCE_EXHAUSTED", detail);
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        this.key = key;
    }
    public int getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
    public String getResourceKind() {
        return key == null ? null : key.kind().name();
    }
    public String getScope() {
        return key == null ? null : key.scope();
    }
}
