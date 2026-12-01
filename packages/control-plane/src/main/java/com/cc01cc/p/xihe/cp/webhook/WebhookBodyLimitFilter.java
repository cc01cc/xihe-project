package com.cc01cc.p.xihe.cp.webhook;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;

/**
 * Refuses an over-limit {@code Content-Length} before Spring reads the body.
 *
 * <p>{@code @RequestBody} is resolved before the controller method runs, so a controller-side
 * check alone cannot prevent buffering a multi-megabyte payload. The controller still rechecks the
 * converted bytes for chunked requests, where Content-Length is absent.</p>
 */
@Component
public class WebhookBodyLimitFilter extends OncePerRequestFilter {

    private static final String PREFIX = "/api/v1/webhooks/";
    private final long maxBodyBytes;
    private final ObjectMapper objectMapper;

    public WebhookBodyLimitFilter(
            @org.springframework.beans.factory.annotation.Value(
                    "${cp.trigger.webhook-max-body-bytes:131072}") long maxBodyBytes,
            ObjectMapper objectMapper) {
        this.maxBodyBytes = maxBodyBytes;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !(path.equals(PREFIX.substring(0, PREFIX.length() - 1))
                || path.startsWith(PREFIX))
                || !"POST".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (request.getContentLengthLong() > maxBodyBytes) {
            ResponseEntity<Map<String, Object>> problem = ProblemDetailsHandler.problemResponse(
                    HttpStatus.PAYLOAD_TOO_LARGE, "WEBHOOK_BODY_TOO_LARGE",
                    "Webhook body exceeds 128 KiB");
            response.setStatus(problem.getStatusCode().value());
            response.setContentType("application/problem+json");
            objectMapper.writeValue(response.getOutputStream(), problem.getBody());
            return;
        }
        chain.doFilter(request, response);
    }
}
