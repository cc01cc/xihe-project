package com.cc01cc.p.xihe.cp.workspace;

import java.time.Instant;
import java.util.UUID;

public record MemberView(
        UUID userId,
        String username,
        String email,
        String name,
        String role,
        Instant createdAt) {
}
