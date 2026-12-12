package com.cc01cc.p.xihe.cp.policy;

public record ResourceKey(Kind kind, String scope) {
    public enum Kind {
        CONNECTION,
        MODEL,
        FILE_WRITE,
        PROCESS,
        JOB,
        MCP,
        RUN
    }
    public ResourceKey {
        if (kind == null) {
            throw new IllegalArgumentException("Resource kind is required");
        }
        if (scope == null || scope.isBlank()) {
            throw new IllegalArgumentException("Resource scope is required");
        }
        if (scope.startsWith("session:") || scope.contains("/session:")) {
            throw new IllegalArgumentException("Session-scoped resource keys are not allowed");
        }
    }
    public static ResourceKey connection(String connectionId) {
        return new ResourceKey(Kind.CONNECTION, "connection:" + connectionId);
    }
    public static ResourceKey job(String scope) {
        return new ResourceKey(Kind.JOB, "job:" + scope);
    }
    public static ResourceKey model(String connectionId, String provider, String model) {
        return new ResourceKey(Kind.MODEL, "connection:" + connectionId + "/" + provider + "/" + model);
    }
    public static ResourceKey run(String workspaceId) {
        String bucket = workspaceId == null || workspaceId.isBlank() ? "instance" : workspaceId;
        return new ResourceKey(Kind.RUN, "run:" + bucket);
    }
    public static ResourceKey runPrincipal(String principalRef) {
        String bucket = principalRef == null || principalRef.isBlank() ? "unattributed" : principalRef.trim();
        return new ResourceKey(Kind.RUN, "run:principal:" + bucket);
    }
    public static String principalRef(String principalKind, java.util.UUID principalId, String fallbackUserId) {
        if (principalId == null) {
            return "human:" + fallbackUserId;
        }
        return "AGENT".equals(principalKind) ? "agent:" + principalId : "human:" + principalId;
    }
}
