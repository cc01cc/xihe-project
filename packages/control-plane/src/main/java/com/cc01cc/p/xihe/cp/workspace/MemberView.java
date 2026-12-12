package com.cc01cc.p.xihe.cp.workspace;

import java.time.Instant;
import java.util.UUID;

/**
 * The public member view (spec §2). {@code role} is the canonical
 * OWNER/EDITOR/VIEWER value; stored ADMIN/MEMBER values project as EDITOR.
 */
public record MemberView(
        UUID userId,
        String username,
        String email,
        String name,
        String role,
        Instant createdAt) {
}
