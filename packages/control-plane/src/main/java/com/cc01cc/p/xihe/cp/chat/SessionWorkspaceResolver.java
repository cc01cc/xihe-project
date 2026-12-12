package com.cc01cc.p.xihe.cp.chat;

public final class SessionWorkspaceResolver {
    public enum Outcome {
        USE,
        CONFLICT,
        REQUIRED
    }
    public record Resolution(Outcome outcome, String workspaceId, String source) {}
    private SessionWorkspaceResolver() {}
    public static Resolution resolve(String pathWorkspaceId,
                                     String headerWorkspaceId,
                                     int memberWorkspaceCount,
                                     String contextWorkspaceId,
                                     String contextSource) {
        if (pathWorkspaceId != null && headerWorkspaceId != null
                && !pathWorkspaceId.equalsIgnoreCase(headerWorkspaceId)) {
            return new Resolution(Outcome.CONFLICT, null, null);
        }
        if (pathWorkspaceId != null) {
            return new Resolution(Outcome.USE, pathWorkspaceId, "path");
        }
        if (headerWorkspaceId != null) {
            return new Resolution(Outcome.USE, headerWorkspaceId, "header");
        }
        if (memberWorkspaceCount > 1) {
            return new Resolution(Outcome.REQUIRED, null, null);
        }
        return new Resolution(Outcome.USE, contextWorkspaceId, contextSource);
    }
}
