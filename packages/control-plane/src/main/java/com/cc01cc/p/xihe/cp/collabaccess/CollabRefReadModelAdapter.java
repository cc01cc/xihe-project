package com.cc01cc.p.xihe.cp.collabaccess;

import com.cc01cc.p.xihe.cp.calendar.CalendarEvent;
import com.cc01cc.p.xihe.cp.calendar.CalendarEventRepository;
import com.cc01cc.p.xihe.cp.collab.CollabRefReadModel;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.CollabDecision;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceTaskRepository;
import com.cc01cc.p.xihe.cp.workspace.service.AnnouncementService;
import com.cc01cc.p.xihe.cp.workspace.service.DecisionService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
public class CollabRefReadModelAdapter implements CollabRefReadModel {
    private final WorkspaceService workspaces;
    private final WorkspaceTaskRepository tasks;
    private final CalendarEventRepository calendars;
    private final AnnouncementService announcements;
    private final DecisionService decisions;

    public CollabRefReadModelAdapter(WorkspaceService workspaces, WorkspaceTaskRepository tasks,
                                    CalendarEventRepository calendars,
                                    AnnouncementService announcements, DecisionService decisions) {
        this.workspaces = workspaces;
        this.tasks = tasks;
        this.calendars = calendars;
        this.announcements = announcements;
        this.decisions = decisions;
    }

    @Override
    public void requireWorkspaceAccess(UUID workspaceId, UUID userId) {
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), userId.toString());
    }

    @Override
    public Optional<Task> findTask(UUID workspaceId, UUID taskId) {
        return tasks.findByIdAndWorkspaceId(taskId, workspaceId)
                .map(row -> new Task(row.getId(), row.getTaskNo(), row.getSubject(),
                        row.getOwnerName(), row.getStatus()));
    }

    @Override
    public Optional<Calendar> findCalendar(UUID eventId) {
        return calendars.findById(eventId).map(row -> new Calendar(row.getId(),
                row.getWorkspaceId(), row.getOwnerUserId(), row.getTitle(),
                row.getStartsAt(), row.getEndsAt(),
                row.getViewKind(), row.getStatus(), visibilitySpelling(row),
                row.getWorkspaceId() != null
                        && CalendarEvent.VIEW_SCHEDULE.equals(row.getViewKind())
                        && CalendarEvent.STATUS_ACCEPTED.equals(row.getStatus())
                        && !CalendarEvent.AVAILABILITY_FREE.equals(row.getAvailability())));
    }

    /** Compatibility spelling for refs: only the explicit override can make a row "workspace". */
    private static String visibilitySpelling(CalendarEvent row) {
        if (row.getVisibilityOverride() == null) {
            return CalendarEvent.VISIBILITY_WORKSPACE;
        }
        return CalendarEvent.VISIBILITY_PRIVATE;
    }

    @Override
    public Optional<Announcement> findAnnouncement(UUID userId, UUID announcementId) {
        try {
            AnnouncementService.AnnouncementView row = announcements.get(userId, announcementId);
            return Optional.of(new Announcement(row.id(), row.workspaceId(), row.title(),
                    row.channel(), row.visibility()));
        } catch (CpApiException failure) {
            if (failure.getStatus() == HttpStatus.NOT_FOUND) {
                return Optional.empty();
            }
            throw failure;
        }
    }

    @Override
    public Optional<Decision> findDecision(UUID userId, UUID workspaceId, UUID decisionId) {
        try {
            DecisionService.DecisionView row = decisions.get(userId, workspaceId, decisionId);
            return Optional.of(toDecision(row));
        } catch (CpApiException failure) {
            if (failure.getStatus() == HttpStatus.NOT_FOUND) {
                return Optional.empty();
            }
            throw failure;
        }
    }

    @Override
    public List<Decision> findEffectiveDecisions(UUID userId, UUID workspaceId) {
        return decisions.list(userId, workspaceId, null).stream()
                .filter(row -> CollabDecision.STATUS_EFFECTIVE.equals(row.status()))
                .map(CollabRefReadModelAdapter::toDecision)
                .toList();
    }

    private static Decision toDecision(DecisionService.DecisionView row) {
        return new Decision(row.id(), row.title(), row.summary(), row.projectKey(),
                row.status(), row.visibility(), row.decidedAt(),
                row.refs().stream()
                        .map(ref -> new DecisionRef(ref.type(), ref.id()))
                        .toList());
    }
}
