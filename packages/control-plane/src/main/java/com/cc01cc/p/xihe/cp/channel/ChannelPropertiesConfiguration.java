package com.cc01cc.p.xihe.cp.channel;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChannelPropertiesConfiguration {
    @Bean
    public ChannelProperties channelProperties(
            @Value("${xihe.channel.heartbeat-timeout-seconds:90}") long heartbeatTimeoutSeconds) {
        return new ChannelProperties(heartbeatTimeoutSeconds);
    }
}
