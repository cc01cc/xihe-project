package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Resolves only the five closed recipient selectors; no arbitrary user broadcast exists. */
@Component
public class TriggerRecipientResolver {

    private final HumanNotificationStore notifications;

    public TriggerRecipientResolver(HumanNotificationStore notifications) {
        this.notifications = notifications;
    }

    public boolean ownerCanRead(TriggerRecords.DeliveryContext context) {
        TriggerRecords.Subscription subscription = context.subscription();
        TriggerRecords.EventFact event = context.event();
        if ("user".equals(subscription.ownerPrincipalKind())) {
            return notifications.activeUser(subscription.ownerPrincipalId())
                    && canReadUser(event, subscription.ownerPrincipalId());
        }
        return notifications.activeAgent(event.workspaceId(), subscription.ownerPrincipalId())
                && canReadAgent(event, subscription.ownerPrincipalId());
    }

    public List<UUID> resolve(TriggerTypes.RecipientSelector selector,
                              TriggerRecords.DeliveryContext context) {
        TriggerRecords.Subscription subscription = context.subscription();
        TriggerRecords.EventFact event = context.event();
        LinkedHashSet<UUID> candidates = new LinkedHashSet<>();
        switch (selector) {
            case SELF -> {
                if ("user".equals(subscription.ownerPrincipalKind())) {
                    candidates.add(subscription.ownerPrincipalId());
                }
            }
            case TASK_OWNER -> addTextCandidate(candidates,
                    event.payload().path("ownerPrincipalId").asText(null));
            case TASK_LEADER -> {
                addTextCandidate(candidates, event.payload().path("leaderPrincipalId").asText(null));
                addTextCandidate(candidates,
                        event.payload().path("taskLeaderPrincipalId").asText(null));
            }
            case COMPLETED_BY -> addTextCandidate(candidates,
                    event.payload().path("completedBy").asText(null));
            case PARTICIPANTS -> {
                JsonNode participantIds = event.payload().path("participantIds");
                if (participantIds.isArray()) {
                    participantIds.forEach(id -> addTextCandidate(candidates, id.asText(null)));
                }
                String sessionId = event.payload().path("sessionId").asText(null);
                if (sessionId != null && !sessionId.isBlank()) {
                    try {
                        candidates.addAll(notifications.humanSessionParticipants(
                                UUID.fromString(sessionId)));
                    } catch (IllegalArgumentException ignored) {
                        // The event validator owns sessionId shape; a malformed row is target_gone.
                    }
                }
            }
        }
        List<UUID> recipients = new ArrayList<>();
        for (UUID candidate : candidates) {
            if (notifications.activeUser(candidate) && canReadUser(event, candidate)) {
                recipients.add(candidate);
            }
        }
        return List.copyOf(recipients);
    }

    private boolean canReadUser(TriggerRecords.EventFact event, UUID userId) {
        String sessionId = event.payload().path("sessionId").asText(null);
        if (sessionId != null && !sessionId.isBlank()) {
            try {
                return notifications.sessionReadableByUser(UUID.fromString(sessionId), userId);
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }
        return switch (event.visibility()) {
            case SESSION -> false;
            case WORKSPACE -> notifications.workspaceMember(event.workspaceId(), userId);
            case OWNER -> ownerMatches(event, userId)
                    && notifications.workspaceMember(event.workspaceId(), userId);
            case PARTICIPANTS -> participantMatches(event, userId)
                    && notifications.workspaceMember(event.workspaceId(), userId);
        };
    }

    private boolean canReadAgent(TriggerRecords.EventFact event, UUID principalId) {
        String sessionId = event.payload().path("sessionId").asText(null);
        if (sessionId != null && !sessionId.isBlank()) {
            try {
                return notifications.sessionReadableByAgent(UUID.fromString(sessionId), principalId);
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }
        return switch (event.visibility()) {
            case SESSION -> false;
            case WORKSPACE -> notifications.activeAgent(event.workspaceId(), principalId);
            case OWNER -> ownerMatches(event, principalId);
            case PARTICIPANTS -> participantMatches(event, principalId);
        };
    }

    private static boolean ownerMatches(TriggerRecords.EventFact event, UUID principalId) {
        String owner = event.payload().path("ownerPrincipalId").asText(null);
        return owner != null && owner.equals(principalId.toString());
    }

    private static boolean participantMatches(TriggerRecords.EventFact event, UUID principalId) {
        JsonNode participantIds = event.payload().path("participantIds");
        if (participantIds.isArray()) {
            for (JsonNode id : participantIds) {
                if (principalId.toString().equals(id.asText())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void addTextCandidate(Set<UUID> candidates, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        String value = text.startsWith("user:") ? text.substring("user:".length()) : text;
        try {
            candidates.add(UUID.fromString(value));
        } catch (IllegalArgumentException ignored) {
            // A malformed target is not a recipient; the action will end as target_gone.
        }
    }
}
