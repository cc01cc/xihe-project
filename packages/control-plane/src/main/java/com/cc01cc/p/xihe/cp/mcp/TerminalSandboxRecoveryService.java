package com.cc01cc.p.xihe.cp.mcp;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * task-1726: a CP restart leaves any in-flight pending terminal projection
 * untraceable to a live Runtime call. A context without the Flyway table
 * (notably H2 unit tests) skips this sweep; a PostgreSQL schema that lost its
 * table also refuses rather than pretending recovery happened.
 */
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
            // A startup sweep must never stop the Control Plane from serving.
            org.slf4j.LoggerFactory.getLogger(TerminalSandboxRecoveryService.class).error(
                    "[LIFECYCLE] service=cp event=terminal_pending_recovery_failed "
                            + "failureType={}", failure.getClass().getName(), failure);
        }
    }
}
