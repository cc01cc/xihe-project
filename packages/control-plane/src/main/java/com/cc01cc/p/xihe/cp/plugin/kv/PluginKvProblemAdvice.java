package com.cc01cc.p.xihe.cp.plugin.kv;

import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PluginKvProblemAdvice {
    private static final Logger logger = LoggerFactory.getLogger(PluginKvProblemAdvice.class);
    @ExceptionHandler(PluginKvRateLimitedException.class)
    public ResponseEntity<Map<String, Object>> rateLimited(PluginKvRateLimitedException exception) {
        logger.warn("[PLUGIN] event=plugin_kv_rate_limited retryAfter={}s detail={}",
                exception.retryAfterSeconds(), exception.getMessage());
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Retry-After", Long.toString(exception.retryAfterSeconds()));
        headers.put("Cache-Control", "no-store");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("retryAfterSeconds", exception.retryAfterSeconds());
        return ProblemDetailsHandler.problemResponse(HttpStatus.TOO_MANY_REQUESTS, "PLUGIN_RATE_LIMITED",
                exception.getMessage(), headers, extra);
    }
}
