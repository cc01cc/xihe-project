package com.cc01cc.p.xihe.cp.audit;

import java.util.List;

/** One page of the workspace governance log; newest first ({@code created_at DESC, id DESC}). */
public record WorkspaceAuditListResponse(
        List<WorkspaceAuditEntry> entries,
        int page,
        int size,
        long totalElements,
        int totalPages) {}
