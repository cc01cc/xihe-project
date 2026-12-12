package com.cc01cc.p.xihe.cp.channel;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@ConditionalOnProperty(name = "xihe.channel.enabled", havingValue = "true")
@EnableWebSocket
public class ChannelWebSocketConfig implements WebSocketConfigurer {
    private final RuntimeChannelHandler runtimeChannelHandler;
    private final ChannelHandshakeInterceptor handshakeInterceptor;
    public ChannelWebSocketConfig(RuntimeChannelHandler runtimeChannelHandler,
                                  ChannelHandshakeInterceptor handshakeInterceptor) {
        this.runtimeChannelHandler = runtimeChannelHandler;
        this.handshakeInterceptor = handshakeInterceptor;
    }
    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(runtimeChannelHandler, "/internal/v1/channel")
                .addInterceptors(handshakeInterceptor);
    }
}
