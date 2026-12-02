package com.cc01cc.p.xihe.cp.collab;

import com.cc01cc.p.xihe.cp.calendar.CalendarEvent;
import com.cc01cc.p.xihe.cp.calendar.CalendarEventRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.WorkspaceTask;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceTaskRepository;
import com.cc01cc.p.xihe.cp.service.AnnouncementService;
import com.cc01cc.p.xihe.cp.service.DecisionService;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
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
 * publishes an event or creates a second workflow path. Private decisions intentionally reuse
 * {@link DecisionService}; a missing and a visible-but-forbidden target therefore both become an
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

    private final WorkspaceService workspaces;
    private final WorkspaceTaskRepository tasks;
    private final CalendarEventRepository calendars;
    private final AnnouncementService announcements;
    private final DecisionService decisions;
    private final AgentPrincipalRepository agents;
    private final GrantPresetBindingRepository bindings;

    public RefVisibility(WorkspaceService workspaces,
                         WorkspaceTaskRepository tasks,
                         CalendarEventRepository calendars,
                         AnnouncementService announcements,
                         DecisionService decisions,
                         AgentPrincipalRepository agents,
                         GrantPresetBindingRepository bindings) {
        this.workspaces = workspaces;
        this.tasks = tasks;
        this.calendars = calendars;
        this.announcements = announcements;
        this.decisions = decisions;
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
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), userId.toString());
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
        if (principal.getDisabledAt() != null) {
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
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), ownerId.toString());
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
        Optional<WorkspaceTask> found = tasks.findByIdAndWorkspaceId(taskId, workspaceId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        WorkspaceTask row = found.get();
        String title = "TASK-" + row.getTaskNo() + " " + row.getSubject();
        String subtitle = row.getOwnerName() == null ? "" : row.getOwnerName();
        return Optional.of(new Target("task", row.getId(), title, subtitle,
                row.getStatus(), "workspace", false));
    }

    private Optional<Target> calendar(Actor actor, UUID workspaceId, UUID eventId) {
        Optional<CalendarEvent> found = calendars.findById(eventId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        CalendarEvent row = found.get();
        if (row.getWorkspaceId() != null && !workspaceId.equals(row.getWorkspaceId())) {
            return Optional.empty();
        }
        if (actor.workspaceUserId().equals(row.getOwnerUserId())) {
            String subtitle = row.getStartsAt() + " - " + row.getEndsAt();
            return Optional.of(new Target("calendar", row.getId(), row.getTitle(), subtitle,
                    row.getViewKind() + ":" + row.getStatus(), row.getVisibility(), false));
        }
        boolean teamBusy = CalendarEvent.VISIBILITY_WORKSPACE.equals(row.getVisibility())
                && CalendarEvent.VIEW_SCHEDULE.equals(row.getViewKind())
                && CalendarEvent.STATUS_ACCEPTED.equals(row.getStatus())
                && !CalendarEvent.AVAILABILITY_FREE.equals(row.getAvailability());
        if (!teamBusy) {
            return Optional.empty();
        }
        String subtitle = row.getStartsAt() + " - " + row.getEndsAt();
        return Optional.of(new Target("calendar", row.getId(), "Busy", subtitle,
                row.getStatus(), "workspace", true));
    }

    private Optional<Target> announcement(Actor actor, UUID workspaceId, UUID announcementId) {
        try {
            AnnouncementService.AnnouncementView row =
                    announcements.get(actor.workspaceUserId(), announcementId);
            if (row.workspaceId() != null && !workspaceId.equals(row.workspaceId())) {
                return Optional.empty();
            }
            return Optional.of(new Target("announcement", row.id(), row.title(), row.channel(),
                    row.channel(), row.visibility(), false));
        } catch (CpApiException failure) {
            if (failure.getStatus() == HttpStatus.NOT_FOUND) {
                return Optional.empty();
            }
            throw failure;
        }
    }

    private Optional<Target> decision(Actor actor, UUID workspaceId, UUID decisionId) {
        try {
            DecisionService.DecisionView row =
                    decisions.get(actor.workspaceUserId(), workspaceId, decisionId);
            return Optional.of(new Target("decision", row.id(), row.title(), row.summary(),
                    row.status(), row.visibility(), false));
        } catch (CpApiException failure) {
            if (failure.getStatus() == HttpStatus.NOT_FOUND) {
                return Optional.empty();
            }
            throw failure;
        }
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
