package com.cc01cc.p.xihe.cp.mcp;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

@Service
public class TerminalSandboxRecoveryService {
    private final TerminalSandboxRegistry registry;
    public TerminalSandboxRecoveryService(TerminalSandboxRegistry registry) {
        this.registry = registry;
    }
    @EventListener(ApplicationReadyEvent.class)
    public void recoverPending() {
        try {
            registry.recoverPendingOnStartup();
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(TerminalSandboxRecoveryService.class).error(
                    "[LIFECYCLE] service=cp event=terminal_pending_recovery_failed "
                            + "failureType={}", failure.getClass().getName(), failure);
        }
    }
}
