package com.cc01cc.p.xihe.cp.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * One-shot startup sweep: guidance left pending on already-terminal
 * runs (a CP crash between run settlement and the same-transaction expire)
 * converges to terminal_expired. Runs after the Follow-up recovery listener.
 *
 * <p>The listener itself is non-transactional and fail-open. The
 * transaction belongs to {@link ChatRunGuidanceService#recoverPendingOnTerminalRuns()};
 * a failed sweep only warns, because startup must never be blocked by recovery.
 */
@Component
public class ChatRunGuidanceRecovery {

    private static final Logger logger = LoggerFactory.getLogger(ChatRunGuidanceRecovery.class);

    private final ChatRunGuidanceService service;

    public ChatRunGuidanceRecovery(ChatRunGuidanceService service) {
        this.service = service;
    }

    @Order(Ordered.LOWEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void recoverGuidanceOnStartup(ApplicationReadyEvent event) {
        try {
            int expired = service.recoverPendingOnTerminalRuns();
            logger.info("[LIFECYCLE] service=cp event=guidance_recovery_completed affected={} "
                    + "readyEvent=ApplicationReadyEvent", expired);
        } catch (Exception failure) {
            logger.warn("[LIFECYCLE] service=cp event=guidance_recovery_failed error={}",
                    failure.toString());
        }
    }
}
