package com.cc01cc.p.xihe.cp.audit;

import java.util.List;

public record WorkspaceAuditListResponse(
        List<WorkspaceAuditEntry> entries,
        int page,
        int size,
        long totalElements,
        int totalPages) {}
