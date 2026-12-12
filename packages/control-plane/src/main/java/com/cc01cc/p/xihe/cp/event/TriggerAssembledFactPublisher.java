package com.cc01cc.p.xihe.cp.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import java.util.UUID;

@Service
public class TriggerAssembledFactPublisher {
    private static final Logger logger =
            LoggerFactory.getLogger(TriggerAssembledFactPublisher.class);
    static final String EVENT_FAMILY = "guard_assembled";
    private final TriggerEventPublisher events;
    private final ObjectMapper mapper;
    private final JdbcGate gate;
    public TriggerAssembledFactPublisher(TriggerEventPublisher events, ObjectMapper mapper,
                                         org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.events = events;
        this.mapper = mapper;
        this.gate = new JdbcGate(jdbc);
    }
    public void publish(TriggerAssembledPayload.Fact fact) {
        if (fact == null || fact.workspaceId() == null) {
            return;
        }
        if (!gate.hasAdviceSubscriber(fact.workspaceId(), fact.type().wireName())) {
            return;
        }
        try {
            events.publishStandalone(TriggerAssembledPayload.eventDraft(mapper, fact));
        } catch (RuntimeException failure) {
            logger.warn("[LIFECYCLE] service=cp event={}_publish_failed runId={} eventType={}"
                            + " failureType={}", EVENT_FAMILY, fact.runId(),
                    fact.type().wireName(), failure.getClass().getSimpleName());
        }
    }
    static final class JdbcGate {
        private final org.springframework.jdbc.core.JdbcTemplate jdbc;
        JdbcGate(org.springframework.jdbc.core.JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }
        boolean hasAdviceSubscriber(UUID workspaceId,
                                    String eventType) {
            try {
                Integer count = jdbc.queryForObject("""
                        SELECT COUNT(*)
                        FROM trigger_subscriptions
                        WHERE workspace_id = ?
                          AND handler_kind = 'advice'
                          AND action_kind = 'advise'
                          AND event_type = ?
                          AND enabled
                        """, Integer.class, workspaceId, eventType);
                return count != null && count > 0;
            } catch (RuntimeException unreadable) {
                return false;
            }
        }
    }
}
