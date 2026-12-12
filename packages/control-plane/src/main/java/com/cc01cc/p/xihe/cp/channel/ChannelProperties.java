package com.cc01cc.p.xihe.cp.channel;

public record ChannelProperties(long heartbeatTimeoutSeconds) {
    public ChannelProperties {
        if (heartbeatTimeoutSeconds <= 0) {
            heartbeatTimeoutSeconds = 90;
        }
    }
}
