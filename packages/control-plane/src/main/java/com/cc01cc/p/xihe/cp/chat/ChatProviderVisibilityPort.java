package com.cc01cc.p.xihe.cp.chat;

import java.time.Instant;

/** Minimal provider-connection view owned by chat's monitoring surface. */
public interface ChatProviderVisibilityPort {

    View requireVisible(String connectionId);

    record View(String id, String providerId, String label, boolean enabled, String status,
                String lastErrorCode, Instant lastVerifiedAt) {}
}
