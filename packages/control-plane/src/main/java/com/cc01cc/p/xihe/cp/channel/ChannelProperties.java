package com.cc01cc.p.xihe.cp.channel;

/** Channel tuning properties. */
public record ChannelProperties(long heartbeatTimeoutSeconds) {

    public ChannelProperties {
        if (heartbeatTimeoutSeconds <= 0) {
            heartbeatTimeoutSeconds = 90;
        }
    }
}
