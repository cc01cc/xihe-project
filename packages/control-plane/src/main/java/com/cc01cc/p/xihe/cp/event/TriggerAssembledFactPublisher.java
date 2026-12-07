package com.cc01cc.p.xihe.cp.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

/**
 * task-1912: the production producer of the three assembled guard facts.
 *
 * <p>Before this class, {@code run.context.assembled}, {@code tool.surface.assembled} and
 * {@code skill.surface.assembled} existed only as catalog values: templates could subscribe to
 * them, but nothing ever published them, so a registered advisor could never run. The conversation
 * pipeline now calls this at the exact point where the fact is decided:</p>
 *
 * <ul>
 *   <li>{@code context.factory} — after the run payload is fingerprinted, before the first provider
 *       dispatch: budget (configured window vs the CP's own chars/4 estimate), compaction flag and
 *       the resolved context source list.</li>
 *   <li>{@code tool} — after the surface is resolved: {@code toolMode}, the built-in tool face the
 *       CP exposes, the caller's cap atoms (the declared allow-list) and this run's call history.</li>
 *   <li>{@code skills} — after the admission-frozen listing is projected: the bound skills and the
 *       run's hit records.</li>
 * </ul>
 *
 * <p><b>Silence is the default.</b> A deployment with no guard principal subscribed to these events
 * pays one cheap {@code SELECT} per fact and publishes nothing: the event table is never touched,
 * so the existing behaviour of an installation without guards is unchanged (the card's acceptance
 * line). The gate is {@code trigger_subscriptions} — the same table the fan-out reads — not a new
 * flag.</p>
 *
 * <p><b>Failures never block the run.</b> A guard fact is advice input; a trigger write that fails
 * is logged and the run continues. The publish happens <em>after</em> the run's own admission
 * transaction committed, so a retried/rolled-back admission does not leave an orphan fact either
 * (the event key includes the run id and {@code insertOrGet} is idempotent).</p>
 */
@Service
public class TriggerAssembledFactPublisher {

    private static final Logger logger =
            LoggerFactory.getLogger(TriggerAssembledFactPublisher.class);

    /** Publisher name used only for operator logs; the event actor stays the run's principal. */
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

    /**
     * Publishes a fact when at least one enabled advice subscription of this workspace targets its
     * event type. The caller supplies the whole fact; this method only decides whether anyone
     * cares and owns the failure policy.
     */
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

    /** Which assembled events have (at least one) enabled advice subscriber for a workspace. */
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
                // Fail closed on advice: no subscriber, no event. A missing table must not turn
                // every chat run into a failed trigger publish.
                return false;
            }
        }
    }

}
