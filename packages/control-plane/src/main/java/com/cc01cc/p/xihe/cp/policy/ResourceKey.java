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

    /**
     * task-1239: the <b>principal</b>-scoped chat-run admission slot — a second, inner layer under
     * {@link #run(String)}, not a replacement for it. The workspace ceiling bounds how many provider
     * streams one tenant's CP drives; this one bounds how many concurrent runs one subject drives,
     * so a single principal cannot take the whole workspace budget.
     *
     * <p>{@link Kind#RUN} is reused on purpose (no new enum value): the refusal body keeps
     * {@code resourceKind=RUN}, and the layer is named in the <b>scope</b> ({@code run:principal:…}
     * vs {@code run:<workspaceId>}), which is the field clients already receive.</p>
     *
     * <p>{@code principalRef} is the caller-composed {@code <kind>:<id>} reference (for example
     * {@code agent:<uuid>} or {@code human:<uuid>}) so agent ids and user ids can never share a
     * bucket by accident. A blank reference is <b>not</b> skipped: it lands in one explicit shared
     * bucket, mirroring the {@code run:instance} fallback above — silently skipping admission would
     * turn an unset identity into an unbounded quota (the failure mode this card exists to prevent).</p>
     */
    public static ResourceKey runPrincipal(String principalRef) {
        String bucket = principalRef == null || principalRef.isBlank() ? "unattributed" : principalRef.trim();
        return new ResourceKey(Kind.RUN, "run:principal:" + bucket);
    }

    /**
     * task-1239: composes the principal reference for {@link #runPrincipal(String)} out of the run's
     * answering identity, so the caller passes what it already has instead of hand-building a key.
     *
     * <p>{@code principalKind} is the participant kind string whose authoritative constants live in
     * {@code SessionParticipant.KIND_AGENT}/{@code KIND_HUMAN}; only the literal is repeated here on
     * purpose — {@code policy} must not import {@code entity} for a string comparison. A HUMAN row's
     * {@code principalId} is a user id and an AGENT row's is an agent-principal id, so the prefix is
     * what keeps the two namespaces from sharing a bucket by coincidence.</p>
     *
     * <p>An unresolvable responder falls back to the caller's own user id rather than to a blank
     * string: the quota should be charged to a real subject whenever one is identifiable.</p>
     */
    public static String principalRef(String principalKind, java.util.UUID principalId, String fallbackUserId) {
        if (principalId == null) {
            return "human:" + fallbackUserId;
        }
        return "AGENT".equals(principalKind) ? "agent:" + principalId : "human:" + principalId;
    }
}
