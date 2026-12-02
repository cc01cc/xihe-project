package com.cc01cc.p.xihe.cp.collab;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface CollabRefReadModel {
    void requireWorkspaceAccess(UUID workspaceId, UUID userId);

    Optional<Task> findTask(UUID workspaceId, UUID taskId);

    Optional<Calendar> findCalendar(UUID eventId);

    Optional<Announcement> findAnnouncement(UUID userId, UUID announcementId);

    Optional<Decision> findDecision(UUID userId, UUID workspaceId, UUID decisionId);

    record Task(UUID id, long number, String subject, String ownerName, String status) { }

    record Calendar(UUID id, UUID workspaceId, UUID ownerUserId, String title,
                    Instant startsAt, Instant endsAt, String viewKind, String status,
                    String visibility, boolean teamBusy) { }

    record Announcement(UUID id, UUID workspaceId, String title, String channel,
                        String visibility) { }

    record Decision(UUID id, String title, String summary, String status, String visibility) { }
}
