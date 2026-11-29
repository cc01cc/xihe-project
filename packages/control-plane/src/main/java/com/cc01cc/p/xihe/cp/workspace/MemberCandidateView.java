package com.cc01cc.p.xihe.cp.workspace;

import java.util.UUID;

/**
 * task-1562: one not-yet-member account for the add-member live search.
 * Deliberately carries no role or membership facts — those belong to {@link MemberView}.
 */
public record MemberCandidateView(
        UUID userId,
        String username,
        String email,
        String name) {
}
