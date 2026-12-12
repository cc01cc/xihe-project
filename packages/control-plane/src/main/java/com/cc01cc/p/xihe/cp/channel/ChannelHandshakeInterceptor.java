package com.cc01cc.p.xihe.cp.channel;

import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

@Component
public class ChannelHandshakeInterceptor implements HandshakeInterceptor {
    private final String expectedToken;
    public ChannelHandshakeInterceptor(
            @org.springframework.beans.factory.annotation.Value(
                    "${cp.runtime-service-token:}") String expectedToken) {
        this.expectedToken = expectedToken;
    }
    @Override
    public boolean beforeHandshake(@NonNull ServerHttpRequest request,
                                   @NonNull ServerHttpResponse response,
                                   @NonNull WebSocketHandler wsHandler,
                                   @NonNull Map<String, Object> attributes) {
        String auth = request.getHeaders().getFirst("Authorization");
        String token = auth != null && auth.startsWith("Bearer ")
                ? auth.substring("Bearer ".length()).trim()
                : null;
        if (token == null || token.isBlank() || expectedToken.isBlank()
                || !MessageDigest.isEqual(
                        token.getBytes(StandardCharsets.UTF_8),
                        expectedToken.getBytes(StandardCharsets.UTF_8))) {
            return false;
        }
        attributes.put("channel.auth", "service-token");
        return true;
    }
    @Override
    public void afterHandshake(@NonNull ServerHttpRequest request,
                               @NonNull ServerHttpResponse response,
                               @NonNull WebSocketHandler wsHandler,
                               Exception exception) {
    }
}
