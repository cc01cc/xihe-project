package com.cc01cc.p.xihe.cp.collab;

import com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * task-1653: target visibility for the unified collaboration refs surface.
 *
 * <p>This class is read-only. It checks every target through its owning read face and never
 * publishes an event or creates a second workflow path. Private decisions reuse the owning read
 * service; a missing and a visible-but-forbidden target therefore both become an
 * empty result, so refs cannot act as an existence oracle.</p>
 */
@Service
public class RefVisibility {

    private static final Set<String> REF_TYPES = Set.of(
            "task", "calendar", "announcement", "decision");
    private static final Map<String, Set<String>> ALLOWED_EDGES = Map.of(
            "task", Set.of("decision", "calendar"),
            "announcement", Set.of("task", "decision", "calendar"),
            "decision", Set.of("task", "calendar", "announcement"));

    private final CollabRefReadModel readModel;
    private final AgentPrincipalRepository agents;
    private final GrantPresetBindingRepository bindings;

    public RefVisibility(CollabRefReadModel readModel,
                         AgentPrincipalRepository agents,
                         GrantPresetBindingRepository bindings) {
        this.readModel = readModel;
        this.agents = agents;
        this.bindings = bindings;
    }

    public enum ActorKind {
        HUMAN,
        AGENT
    }

    public record Actor(UUID subjectId, ActorKind kind, UUID workspaceUserId) {
    }

    public record RefKey(String type, String id) {
    }

    public record Target(String type, UUID id, String title, String subtitle,
                         String status, String visibility, boolean masked) {
    }

    /** A human caller must be a workspace member (or owner). */
    public Actor human(UUID userId, UUID workspaceId) {
        requireUuid(userId, "A caller is required");
        requireUuid(workspaceId, "A workspace is required");
        readModel.requireWorkspaceAccess(workspaceId, userId);
        return new Actor(userId, ActorKind.HUMAN, userId);
    }

    /**
     * An Agent caller acts for the human who created it, and only while bound to this workspace.
     * The owner identity is used for the existing human read faces; it is never inferred from an
     * Agent name or role.
     */
    public Actor agent(UUID principalId, UUID workspaceId) {
        requireUuid(principalId, "An Agent principal is required");
        requireUuid(workspaceId, "A workspace is required");
        AgentPrincipal principal = agents.findById(principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "REF_ACTOR_NOT_FOUND", "Ref actor not found"));
        if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "REF_ACTOR_DISABLED",
                    "Ref actor is disabled");
        }
        UUID ownerId = parseUuid(principal.getCreatedByUserId())
                .orElseThrow(() -> new CpApiException(HttpStatus.FORBIDDEN,
                        "REF_ACTOR_UNBOUND", "Ref actor has no human owner"));
        boolean bound = bindings.existsBySubjectTypeAndSubjectIdAndScopeTypeAndScopeId(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                "workspace", workspaceId);
        if (!bound) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "REF_ACTOR_UNBOUND",
                    "Ref actor is not bound to this workspace");
        }
        readModel.requireWorkspaceAccess(workspaceId, ownerId);
        return new Actor(principalId, ActorKind.AGENT, ownerId);
    }

    public boolean supports(String type) {
        return REF_TYPES.contains(type);
    }

    public boolean allowsEdge(String sourceType, String targetType) {
        return ALLOWED_EDGES.getOrDefault(sourceType, Set.of()).contains(targetType);
    }

    /**
     * Resolve one target through the same read rule its own page uses. A denied target and a
     * missing target are both empty; callers must omit the ref rather than returning a reason.
     */
    public Optional<Target> resolve(Actor actor, UUID workspaceId, RefKey ref) {
        if (ref == null || !supports(ref.type())) {
            return Optional.empty();
        }
        Optional<UUID> targetId = parseUuid(ref.id());
        if (targetId.isEmpty()) {
            return Optional.empty();
        }
        return switch (ref.type()) {
            case "task" -> task(workspaceId, targetId.get());
            case "calendar" -> calendar(actor, workspaceId, targetId.get());
            case "announcement" -> announcement(actor, workspaceId, targetId.get());
            case "decision" -> decision(actor, workspaceId, targetId.get());
            default -> Optional.empty();
        };
    }

    private Optional<Target> task(UUID workspaceId, UUID taskId) {
        Optional<CollabRefReadModel.Task> found = readModel.findTask(workspaceId, taskId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        CollabRefReadModel.Task row = found.get();
        String title = "TASK-" + row.number() + " " + row.subject();
        String subtitle = row.ownerName() == null ? "" : row.ownerName();
        return Optional.of(new Target("task", row.id(), title, subtitle,
                row.status(), "workspace", false));
    }

    private Optional<Target> calendar(Actor actor, UUID workspaceId, UUID eventId) {
        Optional<CollabRefReadModel.Calendar> found = readModel.findCalendar(eventId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        CollabRefReadModel.Calendar row = found.get();
        if (row.workspaceId() != null && !workspaceId.equals(row.workspaceId())) {
            return Optional.empty();
        }
        if (actor.workspaceUserId().equals(row.ownerUserId())) {
            String subtitle = row.startsAt() + " - " + row.endsAt();
            return Optional.of(new Target("calendar", row.id(), row.title(), subtitle,
                    row.viewKind() + ":" + row.status(), row.visibility(), false));
        }
        if (!row.teamBusy()) {
            return Optional.empty();
        }
        String subtitle = row.startsAt() + " - " + row.endsAt();
        return Optional.of(new Target("calendar", row.id(), "Busy", subtitle,
                row.status(), "workspace", true));
    }

    private Optional<Target> announcement(Actor actor, UUID workspaceId, UUID announcementId) {
        return readModel.findAnnouncement(actor.workspaceUserId(), announcementId)
                .filter(row -> row.workspaceId() == null || workspaceId.equals(row.workspaceId()))
                .map(row -> new Target("announcement", row.id(), row.title(), row.channel(),
                        row.channel(), row.visibility(), false));
    }

    private Optional<Target> decision(Actor actor, UUID workspaceId, UUID decisionId) {
        return readModel.findDecision(actor.workspaceUserId(), workspaceId, decisionId)
                .map(row -> new Target("decision", row.id(), row.title(), row.summary(),
                        row.status(), row.visibility(), false));
    }

    private static Optional<UUID> parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(raw.trim()));
        } catch (IllegalArgumentException failure) {
            return Optional.empty();
        }
    }

    private static void requireUuid(UUID value, String detail) {
        if (value == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REF_ACTOR", detail);
        }
    }
}
