package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.UUID;

/**
 * File-event subscription validation layered on the task-1708 automation CRUD.
 *
 * <p>The generic management face still serves every event type. A file subscription is only
 * accepted here when it has a non-empty Workspace-relative path scope, a closed change-type set,
 * one of the three file-safe actions and an explicit action payload.</p>
 */
@Service
@Primary
public class TriggerFileSubscriptionService extends TriggerSubscriptionService {

    private static final Set<String> FILE_CHANGE_TYPES =
            Set.of("created", "modified", "deleted");
    private static final Set<String> FILE_FILTER_KEYS =
            Set.of("pathPrefixes", "changeTypes");

    private final TriggerDeliveryStore deliveries;

    @Autowired
    public TriggerFileSubscriptionService(TriggerDeliveryStore deliveries,
                                          TriggerEventStore events,
                                          AuditLogger audit,
                                          WorkspaceService workspaces,
                                          RequesterAuthority requesterAuthority,
                                          HumanNotificationStore notifications,
                                          JdbcTemplate jdbc) {
        super(deliveries, events, audit, workspaces, requesterAuthority, notifications, jdbc);
        this.deliveries = deliveries;
    }

    @Override
    @Transactional
    public SubscriptionView createForCaller(
            UUID workspaceId,
            UUID callerId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            TriggerTypes.EventType eventType,
            ObjectNode filter,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec) {
        if (eventType == TriggerTypes.EventType.WORKSPACE_FILE_CHANGED) {
            validateFileSubscription(eventType, filter, actionKind, actionSpec);
        }
        return super.createForCaller(workspaceId, callerId, ownerPrincipalKind, ownerPrincipalId,
                eventType, filter, actionKind, actionSpec);
    }

    @Override
    @Transactional
    public SubscriptionView updateForCaller(
            UUID workspaceId,
            UUID id,
            UUID callerId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            TriggerTypes.EventType eventType,
            ObjectNode filter,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            Boolean enabled,
            int expectedRevision) {
        TriggerRecords.Subscription existing = deliveries.findSubscription(id).orElse(null);
        if (existing != null && workspaceId.equals(existing.workspaceId())) {
            TriggerTypes.EventType chosenEvent =
                    eventType == null ? existing.eventType() : eventType;
            if (existing.eventType() == TriggerTypes.EventType.WORKSPACE_FILE_CHANGED
                    && chosenEvent != TriggerTypes.EventType.WORKSPACE_FILE_CHANGED) {
                throw invalid("workspace.file.changed subscriptions cannot change eventType");
            }
            if (chosenEvent == TriggerTypes.EventType.WORKSPACE_FILE_CHANGED) {
                TriggerTypes.ActionKind chosenAction =
                        actionKind == null ? existing.actionKind() : actionKind;
                ObjectNode chosenFilter = filter == null
                        ? existing.filter() : TriggerJson.objectNode(filter);
                ObjectNode chosenSpec = actionSpec == null
                        ? existing.actionSpec() : actionSpec;
                validateFileSubscription(chosenEvent, chosenFilter, chosenAction, chosenSpec);
            }
        }
        return super.updateForCaller(workspaceId, id, callerId, ownerPrincipalKind,
                ownerPrincipalId, eventType, filter, actionKind, actionSpec, enabled,
                expectedRevision);
    }

    @Override
    @Transactional
    public TriggerRecords.Subscription create(
            UUID workspaceId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            TriggerTypes.EventType eventType,
            ObjectNode filter,
            TriggerTypes.HandlerKind handlerKind,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            String createdByPrincipalKind,
            UUID createdByPrincipalId) {
        if (eventType == TriggerTypes.EventType.WORKSPACE_FILE_CHANGED) {
            validateFileSubscription(eventType, filter, actionKind, actionSpec);
        }
        return super.create(workspaceId, ownerPrincipalKind, ownerPrincipalId, eventType, filter,
                handlerKind, actionKind, actionSpec, createdByPrincipalKind, createdByPrincipalId);
    }

    /** File-specific create entry; the event type cannot be supplied by the caller. */
    @Transactional
    public SubscriptionView createFileForCaller(
            UUID workspaceId,
            UUID callerId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            ObjectNode filter,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec) {
        return createForCaller(workspaceId, callerId, ownerPrincipalKind, ownerPrincipalId,
                TriggerTypes.EventType.WORKSPACE_FILE_CHANGED, filter, actionKind, actionSpec);
    }

    /** File-specific update entry; the subscription must already be a file subscription. */
    @Transactional
    public SubscriptionView updateFileForCaller(
            UUID workspaceId,
            UUID id,
            UUID callerId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            ObjectNode filter,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            Boolean enabled,
            int expectedRevision) {
        TriggerRecords.Subscription existing = deliveries.findSubscription(id)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "TRIGGER_SUBSCRIPTION_NOT_FOUND", "Trigger subscription not found"));
        if (!workspaceId.equals(existing.workspaceId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "TRIGGER_SUBSCRIPTION_NOT_FOUND",
                    "Trigger subscription not found");
        }
        if (existing.eventType() != TriggerTypes.EventType.WORKSPACE_FILE_CHANGED) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "TRIGGER_FILE_SUBSCRIPTION_REQUIRED",
                    "This endpoint only updates workspace.file.changed subscriptions");
        }
        TriggerTypes.ActionKind chosenAction =
                actionKind == null ? existing.actionKind() : actionKind;
        ObjectNode chosenFilter = filter == null
                ? existing.filter() : TriggerJson.objectNode(filter);
        ObjectNode chosenSpec = actionSpec == null ? existing.actionSpec() : actionSpec;
        validateFileSubscription(existing.eventType(), chosenFilter, chosenAction, chosenSpec);
        return super.updateForCaller(workspaceId, id, callerId, ownerPrincipalKind,
                ownerPrincipalId, TriggerTypes.EventType.WORKSPACE_FILE_CHANGED, filter,
                actionKind, actionSpec, enabled, expectedRevision);
    }

    /**
     * Validates the file-only contract without writing. Public so the management face and tests
     * can share one rule set.
     */
    public static void validateFileSubscription(
            TriggerTypes.EventType eventType,
            ObjectNode filter,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec) {
        if (eventType != TriggerTypes.EventType.WORKSPACE_FILE_CHANGED) {
            throw invalid("file subscriptions only accept workspace.file.changed");
        }
        if (filter == null || !filter.isObject()) {
            throw invalid("workspace.file.changed filter must be an object");
        }
        Set<String> keys = fieldNames(filter);
        if (!keys.contains("pathPrefixes")) {
            throw invalid("workspace.file.changed filter requires pathPrefixes");
        }
        if (!keys.contains("changeTypes")) {
            throw invalid("workspace.file.changed filter requires changeTypes");
        }
        if (!FILE_FILTER_KEYS.containsAll(keys)) {
            throw invalid("workspace.file.changed filter may contain only pathPrefixes and "
                    + "changeTypes");
        }
        validatePathPrefixes(filter.get("pathPrefixes"));
        validateChangeTypes(filter.get("changeTypes"));
        validateAction(actionKind, actionSpec);
    }

    private static void validatePathPrefixes(JsonNode value) {
        if (value == null || !value.isArray() || value.size() == 0) {
            throw invalid("filter.pathPrefixes must be a non-empty array");
        }
        for (JsonNode item : value) {
            if (!item.isTextual()) {
                throw invalid("filter.pathPrefixes items must be strings");
            }
            String prefix = item.asText();
            if (prefix.isBlank()
                    || prefix.startsWith("/")
                    || prefix.contains("\\")
                    || prefix.matches("^[A-Za-z]:.*")
                    || Arrays.stream(prefix.split("/", -1)).anyMatch(".."::equals)) {
                throw invalid("filter.pathPrefixes items must be Workspace-relative POSIX "
                        + "prefixes without parent traversal");
            }
        }
    }

    private static void validateChangeTypes(JsonNode value) {
        if (value == null || !value.isArray() || value.size() == 0) {
            throw invalid("filter.changeTypes must be a non-empty array");
        }
        for (JsonNode item : value) {
            if (!item.isTextual() || !FILE_CHANGE_TYPES.contains(item.asText())) {
                throw invalid("filter.changeTypes must contain only created, modified or "
                        + "deleted");
            }
        }
    }

    private static void validateAction(TriggerTypes.ActionKind actionKind,
                                       ObjectNode actionSpec) {
        if (actionKind == null) {
            throw invalid("actionKind is required");
        }
        switch (actionKind) {
            case NOTIFY_HUMAN -> TriggerValidation.notifyHumanSpec(actionSpec);
            case START_AGENT_RUN -> TriggerActionSpec.startAgentRun(actionSpec);
            case START_WORKSPACE_JOB -> TriggerActionSpec.startWorkspaceJob(actionSpec);
            default -> throw invalid("workspace.file.changed subscriptions allow only "
                    + "notify_human, start_agent_run or start_workspace_job");
        }
    }

    private static Set<String> fieldNames(ObjectNode object) {
        Set<String> names = new HashSet<>();
        Iterator<String> iterator = object.fieldNames();
        iterator.forEachRemaining(names::add);
        return names;
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException("TRIGGER_INVALID: " + message);
    }
}
