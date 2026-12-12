package com.cc01cc.p.xihe.cp.plugin.kv;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

public class PluginKvRateLimitedException extends CpApiException {
    private final long retryAfterSeconds;
    PluginKvRateLimitedException(long retryAfterSeconds, String detail) {
        super(HttpStatus.TOO_MANY_REQUESTS, "PLUGIN_RATE_LIMITED", detail);
        this.retryAfterSeconds = retryAfterSeconds;
    }
    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
