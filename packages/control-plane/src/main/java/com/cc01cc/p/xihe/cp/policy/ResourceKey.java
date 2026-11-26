package com.cc01cc.p.xihe.cp.policy;

/**
 * PLAN-0622 M1.5 (design §3.1): one resource identity for the unified governor.
 *
 * <p>{@code kind} is the resource class; {@code scope} is the concrete key inside that class
 * (for example {@code connection:<uuid>} or {@code connection:<uuid>/<provider>/<model>}).
 * A session-scoped key is rejected on construction: the session is a UX container, never a
 * concurrency limit (design decision "资源限额不挂会话"; checklist V8).</p>
 */
public record ResourceKey(Kind kind, String scope) {

    /**
     * The resource classes of the unified governor (design §3.1). {@code RUN} (task-1200) is the
     * per-workspace chat-run admission class: a run is not a durable job ({@code JOB} is the job
     * scope ceiling), and it must be counted before the run row exists.
     */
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

    /** PLAN-0624 M2: JOB-class concurrency ceiling (BL-184 first production call site). */
    public static ResourceKey job(String scope) {
        return new ResourceKey(Kind.JOB, "job:" + scope);
    }

    public static ResourceKey model(String connectionId, String provider, String model) {
        return new ResourceKey(Kind.MODEL, "connection:" + connectionId + "/" + provider + "/" + model);
    }

    /**
     * task-1200: the chat-run admission slot is scoped to the workspace, because the ceiling exists
     * to bound how many provider streams one tenant's CP is driving. A workspace-less (pure chat)
     * session has no tenant to share the ceiling with, so it uses the instance-wide bucket instead of
     * silently skipping admission.
     */
    public static ResourceKey run(String workspaceId) {
        String bucket = workspaceId == null || workspaceId.isBlank() ? "instance" : workspaceId;
        return new ResourceKey(Kind.RUN, "run:" + bucket);
    }
}
