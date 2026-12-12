package com.cc01cc.p.xihe.cp.event;

public record WorkspaceEvent(
        String workspaceId,
        String rootId,
        long sequence,
        String kind,
        String path,
        String changeType,
        String source,
        String reason,
        String status) {
}
