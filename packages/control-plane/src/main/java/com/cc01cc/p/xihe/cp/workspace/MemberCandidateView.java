package com.cc01cc.p.xihe.cp.workspace;

import java.util.UUID;

public record MemberCandidateView(
        UUID userId,
        String username,
        String email,
        String name) {
}
