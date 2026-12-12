package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

/** Extracted helpers. */
final class ScheduledTaskApiServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(ScheduledTaskApiService.class);
    private final ScheduledTaskApiService owner;
    private final ScheduledTaskRepository scheduledTaskRepository;
    private final SessionService sessionService;
    private final AgentPrincipalRepository agentPrincipalRepository;
    private final UserRepository userRepository;
    private final AuditLogger auditLogger;
    private final SessionParticipantRepository sessionParticipants;

    ScheduledTaskApiServiceSupport(ScheduledTaskApiService owner,
                                   ScheduledTaskRepository scheduledTaskRepository,
                                   SessionService sessionService,
                                   AgentPrincipalRepository agentPrincipalRepository,
                                   UserRepository userRepository, AuditLogger auditLogger,
                                   SessionParticipantRepository sessionParticipants) {
        this.owner = owner;
        this.scheduledTaskRepository = scheduledTaskRepository;
        this.sessionService = sessionService;
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.userRepository = userRepository;
        this.auditLogger = auditLogger;
        this.sessionParticipants = sessionParticipants;
    }
    static ScheduledTaskContracts.ParamPresence wirePresence(ScheduledTaskApiService.CreateRequest request) {
        return field -> switch (field) {
            case "cronExpr" -> isPresent(request.cronExpr());
            case "at" -> isPresent(request.at());
            case "timezone" -> isPresent(request.timezone());
            case "targetSessionId" -> isPresent(request.targetSessionId());
            case "prompt" -> isPresent(request.prompt());
            case "intervalSeconds" -> request.intervalSeconds() != null;
            case "payload" -> request.payload() != null && request.payload().isObject();
            default -> throw new IllegalStateException("undeclared wire field: " + field);
        };
    }
    static boolean isPresent(String value) {
        return value != null && !value.isBlank();
    }
    static JsonNode domainPayload(tools.jackson.databind.JsonNode wire) {
        return wire;
    }
    ScheduledTaskContracts.SessionGate targetSessionGate(ScheduledTaskApiService.Creator creator, String userId,
                                                                String workspaceId) {
        return targetSessionId -> {
            UUID sessionId = parseUuid(targetSessionId, "INVALID_REQUEST");
            Session session = sessionService.requireCurrent(sessionId.toString(), userId, workspaceId);
            if (creator.agentPrincipalId() != null) {
                UUID targetPrincipalId = sessionParticipants.defaultToPrincipalId(session.getId())
                        .orElse(null);
                if (!creator.agentPrincipalId().equals(targetPrincipalId)) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "session_wakeup target must be a Session of the creating agent principal");
                }
            }
            return sessionId;
        };
    }
    static Instant parseInstant(String value, String detail) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
        }
        try {
            return Instant.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "at must be an ISO-8601 UTC instant, got: " + value);
        }
    }
    ScheduledTask requireTask(String workspaceId, String taskId) {
        UUID id = parseUuid(taskId, "INVALID_REQUEST");
        ScheduledTask task = scheduledTaskRepository.findById(id)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "SCHEDULED_TASK_NOT_FOUND", "Scheduled task not found"));
        if (!workspaceId.equals(task.getWorkspaceId().toString())) {
            throw new CpApiException(HttpStatus.NOT_FOUND,
                    "SCHEDULED_TASK_NOT_FOUND", "Scheduled task not found");
        }
        return task;
    }
    ScheduledTask reload(UUID taskId) {
        return scheduledTaskRepository.findById(taskId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "SCHEDULED_TASK_NOT_FOUND", "Scheduled task disappeared during disposition"));
    }
    static CpApiException stateConflict(ScheduledTask task, String detail) {
        return new CpApiException(HttpStatus.CONFLICT, "SCHEDULED_TASK_STATE",
                "Task is " + task.getStatus() + "; " + detail);
    }
    static UUID parseUuid(String value, String code) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, code, "a UUID value is required");
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, code, "invalid UUID: " + value);
        }
    }
    void audit(String actorUserId, String workspaceId, String action, ScheduledTask task,
                       ScheduledTaskApiService.Creator actor, String extra) {
        String detail = "action=" + action
                + " taskId=" + task.getId()
                + " status=" + task.getStatus()
                + " actorType=" + actor.actorType()
                + (actor.agentPrincipalId() == null ? "" : " agentPrincipalId=" + actor.agentPrincipalId())
                + " " + extra;
        auditLogger.recordDurableChange(actorUserId, workspaceId, action,
                "scheduled_task", task.getId().toString(), detail);
    }
    ScheduledTaskApiService.TaskView toView(ScheduledTask task, boolean truncatePrompt) {
        return toView(task, truncatePrompt ? ScheduledTaskApiService.LIST_PROMPT_MAX : 0);
    }
    ScheduledTaskApiService.TaskView toView(ScheduledTask task, int promptMax) {
        String prompt = task.getPrompt();
        if (promptMax > 0 && prompt != null && prompt.length() > promptMax) {
            prompt = prompt.substring(0, promptMax);
        }
        return new ScheduledTaskApiService.TaskView(
                task.getId().toString(),
                task.getTriggerKind(),
                task.getCronExpr(),
                task.getTimezone(),
                task.getTargetKind(),
                task.getTargetSessionId() == null ? null : task.getTargetSessionId().toString(),
                prompt,
                task.getStatus(),
                task.getNextFireAt() == null ? null : task.getNextFireAt().toString(),
                task.getExpiresAt() == null ? null : task.getExpiresAt().toString(),
                task.getMissedCount(),
                task.getLastMissedAt() == null ? null : task.getLastMissedAt().toString(),
                task.getMissedReason(),
                task.getLastRunId() == null ? null : task.getLastRunId().toString(),
                resolveCreatedBy(task),
                task.getCreatedAt() == null ? null : task.getCreatedAt().toString(),
                task.getUpdatedAt() == null ? null : task.getUpdatedAt().toString());
    }
    ScheduledTaskApiService.CreatedBy resolveCreatedBy(ScheduledTask task) {
        UUID agentPrincipalId = task.getAgentPrincipalId();
        if (agentPrincipalId != null) {
            AgentPrincipal principal = agentPrincipalRepository.findById(agentPrincipalId)
                    .orElse(null);
            if (principal != null) {
                return new ScheduledTaskApiService.CreatedBy(principal.getName(), ScheduledTaskApiService.ACTOR_AGENT);
            }
        }
        UUID userId = task.getUserId();
        if (userId == null) {
            return new ScheduledTaskApiService.CreatedBy(null, ScheduledTaskApiService.ACTOR_HUMAN);
        }
        return userRepository.findById(userId)
                .map(user -> new ScheduledTaskApiService.CreatedBy(displayName(user), ScheduledTaskApiService.ACTOR_HUMAN))
                .orElseGet(() -> new ScheduledTaskApiService.CreatedBy(null, ScheduledTaskApiService.ACTOR_HUMAN));
    }
    static String displayName(User user) {
        if (user.getName() != null && !user.getName().isBlank()) {
            return user.getName();
        }
        return user.getEmail();
    }
}
