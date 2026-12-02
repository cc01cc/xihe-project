package com.cc01cc.p.xihe.cp.egress;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Streaming response returned by {@link OutboundHttpExecutor}. Closing the body
 * closes the underlying URL connection.
 */
public record OutboundHttpResponse(
        int statusCode,
        Map<String, List<String>> headers,
        InputStream body) implements AutoCloseable {

    public OutboundHttpResponse {
        Map<String, List<String>> sanitized = new LinkedHashMap<>();
        if (headers != null) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    sanitized.put(entry.getKey(), List.copyOf(entry.getValue()));
                }
            }
        }
        headers = Map.copyOf(sanitized);
        if (body == null) {
            throw new IllegalArgumentException("response body is required");
        }
    }

    public String firstHeader(String name) {
        if (name == null) {
            return null;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)
                    && entry.getValue() != null && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    @Override
    public void close() throws IOException {
        body.close();
    }
}
