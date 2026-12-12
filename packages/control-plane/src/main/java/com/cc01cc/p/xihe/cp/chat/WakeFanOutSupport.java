package com.cc01cc.p.xihe.cp.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Wait window and pool helpers. */
final class WakeFanOutSupport {
    private static final Logger logger = LoggerFactory.getLogger(WakeFanOutService.class);
    private final WakeFanOutService owner;

    WakeFanOutSupport(WakeFanOutService owner) {
        this.owner = owner;
    }
    static boolean isTerminalStatus(String status) {
        return status != null && (status.equals("succeeded") || status.equals("failed")
                || status.equals("partial") || status.equals("ambiguous") || status.equals("cancelled"));
    }
    long waitSeconds() {
        try {
            String configured = owner.configService == null ? null
                    : owner.configService.resolve("agent-config", "wakeDispatchWaitSeconds", null, null);
            return configured == null ? WakeFanOutService.DEFAULT_WAIT_SECONDS
                    : Math.max(1, Long.parseLong(configured.trim()));
        } catch (RuntimeException unreadable) {
            return WakeFanOutService.DEFAULT_WAIT_SECONDS;
        }
    }
    static java.util.concurrent.ExecutorService wakePool() {
        return WakeFanOutService.WAKE_POOL;
    }
}
