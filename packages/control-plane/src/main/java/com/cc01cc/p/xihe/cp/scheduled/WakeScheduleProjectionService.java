package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class WakeScheduleProjectionService {
    private static final Logger logger = LoggerFactory.getLogger(WakeScheduleProjectionService.class);
    public static final int DEFAULT_MAX_CONCURRENT = 4;
    public static final int MIN_INTERVAL_SECONDS = 60;
    private final ScheduledTaskRepository scheduledTaskRepository;
    private final ObjectMapper objectMapper;
    public WakeScheduleProjectionService(ScheduledTaskRepository scheduledTaskRepository,
                                         ObjectMapper objectMapper) {
        this.scheduledTaskRepository = scheduledTaskRepository;
        this.objectMapper = objectMapper;
    }
    @Transactional
    public void syncParticipant(SessionParticipant participant, Session session) {
        List<ScheduledTask> projections = scheduledTaskRepository.findByTargetKindAndOrigin(
                ScheduledTask.TARGET_PARTICIPANT_WAKE, ScheduledTask.ORIGIN_SYSTEM).stream()
                .filter(row -> row.getPayload() != null
                        && row.getPayload().path("participantId").asText("")
                                .equals(participant.getId().toString()))
                .toList();
        boolean scheduled = SessionParticipant.WAKE_SCHEDULE.equals(participant.getWakePolicy())
                && participant.getDisabledAt() == null;
        if (!scheduled) {
            projections.forEach(this::cancelRow);
            return;
        }
        JsonNode config = participantWakeConfig(participant);
        int interval = config.path("intervalSeconds").asInt(MIN_INTERVAL_SECONDS);
        Integer jitter = config.hasNonNull("jitterSeconds")
                ? config.path("jitterSeconds").asInt() : null;
        int maxConcurrent = maxConcurrentOrDefault(config);
        if (projections.isEmpty()) {
            ScheduledTask row = new ScheduledTask();
            row.setWorkspaceId(session.getWorkspaceId() == null ? null
                    : UUID.fromString(session.getWorkspaceId()));
            row.setUserId(UUID.fromString(session.getUserId()));
            row.setTriggerKind(ScheduledTask.TRIGGER_INTERVAL);
            row.setIntervalSeconds(interval);
            row.setTimezone("UTC");
            row.setTargetKind(ScheduledTask.TARGET_PARTICIPANT_WAKE);
            row.setTargetSessionId(participant.getSessionId());
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("participantId", participant.getId().toString());
            if (jitter != null) {
                payload.put("jitterSeconds", jitter);
            }
            payload.put("maxConcurrent", maxConcurrent);
            row.setPayload(payload);
            row.setStatus(ScheduledTask.STATUS_SCHEDULED);
            row.setEnabled(true);
            row.setOrigin(ScheduledTask.ORIGIN_SYSTEM);
            row.setNextFireAt(nextFireAfter(interval, jitter, Instant.now()));
            scheduledTaskRepository.save(row);
            logger.info("[LIFECYCLE] service=cp event=wake_projection_created participantId={} "
                    + "intervalSeconds={}", participant.getId(), interval);
            return;
        }
        for (ScheduledTask row : projections) {
            boolean intervalChanged = !java.util.Objects.equals(row.getIntervalSeconds(), interval);
            boolean reactivated = !ScheduledTask.STATUS_SCHEDULED.equals(row.getStatus())
                    || !row.isEnabled();
            row.setIntervalSeconds(interval);
            ((ObjectNode) row.getPayload()).put("maxConcurrent", maxConcurrent);
            if (jitter != null) {
                ((ObjectNode) row.getPayload()).put("jitterSeconds", jitter);
            } else {
                ((ObjectNode) row.getPayload()).remove("jitterSeconds");
            }
            if (intervalChanged || reactivated) {
                row.setNextFireAt(nextFireAfter(interval, jitter, Instant.now()));
            }
            row.setStatus(ScheduledTask.STATUS_SCHEDULED);
            row.setEnabled(true);
            row.setCancelReason(null);
            scheduledTaskRepository.save(row);
        }
    }
    @Transactional
    public void cancelProjection(SessionParticipant participant) {
        scheduledTaskRepository.findByTargetKindAndOrigin(
                        ScheduledTask.TARGET_PARTICIPANT_WAKE, ScheduledTask.ORIGIN_SYSTEM)
                .stream()
                .filter(row -> row.getPayload() != null
                        && row.getPayload().path("participantId").asText("")
                                .equals(participant.getId().toString())
                        && (ScheduledTask.STATUS_SCHEDULED.equals(row.getStatus())
                                || ScheduledTask.STATUS_FIRING.equals(row.getStatus())))
                .forEach(this::cancelRow);
    }
    private void cancelRow(ScheduledTask row) {
        row.setStatus(ScheduledTask.STATUS_CANCELLED);
        row.setEnabled(false);
        row.setCancelReason("participant_disabled");
        scheduledTaskRepository.save(row);
        logger.info("[LIFECYCLE] service=cp event=wake_projection_cancelled taskId={} "
                + "participantId={}", row.getId(), row.getPayload().path("participantId").asText());
    }
    static JsonNode participantWakeConfig(SessionParticipant participant) {
        JsonNode config = participant.getWakeConfig();
        return config == null || config.isNull()
                ? tools.jackson.databind.node.MissingNode.getInstance() : config;
    }
    public static Instant nextFireAfter(int intervalSeconds, Integer jitterSeconds, Instant base) {
        long jitterBound = jitterSeconds != null
                ? Math.max(0, jitterSeconds)
                : Math.max(1, intervalSeconds / 10);
        long jitter = jitterBound <= 0 ? 0 : ThreadLocalRandom.current().nextLong(jitterBound);
        return base.plusSeconds(intervalSeconds + jitter);
    }
    public static int maxConcurrentOrDefault(JsonNode config) {
        return config != null && config.hasNonNull("maxConcurrent")
                ? Math.max(1, config.path("maxConcurrent").asInt(DEFAULT_MAX_CONCURRENT))
                : DEFAULT_MAX_CONCURRENT;
    }
}
