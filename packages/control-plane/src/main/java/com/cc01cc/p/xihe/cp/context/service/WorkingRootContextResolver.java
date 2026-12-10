package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/**
 * Resolves the root identity frozen on the ChatRun that owns the current context entry.
 *
 * <p>The Run snapshot is the only source of a working root. This service deliberately has no
 * {@code roots[0]}, default-root or workspace-host-path fallback: a missing or inconsistent
 * snapshot fails closed before CP reads any root-scoped source.
 */
@Service
public class WorkingRootContextResolver {

    public static final String CODE_ROOT_ID_REQUIRED = "ROOT_ID_REQUIRED";
    public static final String CODE_ROOT_ID_INVALID = "ROOT_ID_INVALID";
    public static final String CODE_ROOT_NOT_DECLARED = "ROOT_NOT_DECLARED";
    public static final String CODE_WORKING_ROOT_SNAPSHOT_MISSING = "WORKING_ROOT_SNAPSHOT_MISSING";
    public static final String CODE_WORKING_ROOT_INVALID = "WORKING_ROOT_INVALID";

    private final ChatRunRepository runs;

    public WorkingRootContextResolver(ChatRunRepository runs) {
        this.runs = runs;
    }

    /** One validated Run/root pair. {@code rootId} is the explicitly accessed declared root. */
    public record Binding(String runId, String rootId, String workingRootId, String source) { }

    /** Resolve the Run id carried by the current worker MDC and its frozen working root. */
    public Binding currentRun(String sessionId, String workspaceId) {
        String runId = MDC.get("chatRunId");
        if (runId == null || runId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_ROOT_ID_REQUIRED,
                    "a frozen chatRunId is required for root-scoped context");
        }
        return requireRunRoot(runId, sessionId, workspaceId, null);
    }

    /** Resolve an active Run by id and validate its explicit or frozen working root. */
    public Binding requireRunRoot(String runId, String sessionId, String workspaceId,
                                  String requestedRootId) {
        ChatRun run = requireRun(runId, sessionId, workspaceId);
        String workingRootId = optionalUuid(run.getWorkingRoot().getRootId())
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.CONFLICT, CODE_WORKING_ROOT_SNAPSHOT_MISSING,
                        "the chat run has no frozen working root"));
        if (run.getWorkingRoot().getHostPath() == null
                || run.getWorkingRoot().getSource() == null
                || run.getWorkingRoot().getResolvedAt() == null) {
            throw new CpApiException(HttpStatus.CONFLICT, CODE_WORKING_ROOT_INVALID,
                    "the chat run working-root snapshot is incomplete");
        }

        String rootId = requestedRootId == null || requestedRootId.isBlank()
                ? workingRootId : requestedRootId.trim();
        if (rootId.contains("/") || rootId.contains("\\") || rootId.contains("..")) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_ROOT_ID_INVALID,
                    "rootId must be an opaque root identifier");
        }
        if (!rootIds(run).contains(rootId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, CODE_ROOT_NOT_DECLARED,
                    "rootId is not in the run's frozen permission root set");
        }
        return new Binding(run.getId().toString(), rootId, workingRootId,
                run.getWorkingRoot().getSource());
    }

    /** Load and validate Run ownership without selecting a root. */
    public ChatRun requireRun(String runId, String sessionId, String workspaceId) {
        if (runId == null || runId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_ROOT_ID_REQUIRED,
                    "runId is required");
        }
        UUID id;
        try {
            id = UUID.fromString(runId);
        } catch (IllegalArgumentException malformed) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_ROOT_ID_INVALID,
                    "runId must be a UUID");
        }
        ChatRun run = runs.findById(id)
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND, CODE_WORKING_ROOT_INVALID,
                        "chat run not found"));
        if (sessionId == null || !sessionId.equals(run.getSessionId())) {
            throw new CpApiException(HttpStatus.CONFLICT, CODE_WORKING_ROOT_INVALID,
                    "chat run does not belong to the requested session");
        }
        if (workspaceId != null && !workspaceId.equals(run.getWorkspaceId())) {
            throw new CpApiException(HttpStatus.CONFLICT, CODE_WORKING_ROOT_INVALID,
                    "chat run does not belong to the requested workspace");
        }
        return run;
    }

    private static java.util.Set<String> rootIds(ChatRun run) {
        java.util.Set<String> roots = new java.util.LinkedHashSet<>();
        var snapshot = run.getPermissionSnapshot();
        if (snapshot != null && snapshot.path("roots").isArray()) {
            snapshot.path("roots").forEach(node -> {
                String rootId = node.path("rootId").asText("");
                if (!rootId.isBlank()) {
                    roots.add(rootId);
                }
            });
        }
        return roots;
    }

    private static Optional<String> optionalUuid(UUID value) {
        return value == null ? Optional.empty() : Optional.of(value.toString());
    }
}
