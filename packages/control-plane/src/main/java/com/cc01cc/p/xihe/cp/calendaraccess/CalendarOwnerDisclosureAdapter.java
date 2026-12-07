package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.agent.OwnerContentDisclosure;
import com.cc01cc.p.xihe.cp.calendar.CalendarOwnerDisclosure;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Composition adapter: the calendar slice states the question, the Agent slice evaluates it.
 *
 * <p>Every fact comes from the persisted row and the resolved Agent principal; the request never
 * supplies an identity. A factory that does not implement {@code should-read} stays outside any
 * Spring context; only an active, acting-user Agent on a non-principal partition has protected
 * content to ask about.</p>
 */
@Component
public class CalendarOwnerDisclosureAdapter implements CalendarOwnerDisclosure {

    private final OwnerContentDisclosure disclosure;

    public CalendarOwnerDisclosureAdapter(OwnerContentDisclosure disclosure) {
        this.disclosure = disclosure;
    }

    @Override
    public boolean mayReadOwnerContent(UUID ownerActorUserId, UUID agentPrincipalId,
                                       UUID subjectUserId, String eventId, String reason,
                                       String contentPolicy) {
        OwnerContentDisclosure.ResourceFact fact = fact(ownerActorUserId, agentPrincipalId,
                subjectUserId, eventId, reason);
        if (fact == null || contentPolicy == null) {
            return false;
        }
        try {
            return disclosure.mayReadBody(fact, ownerActorUserId);
        } catch (RuntimeException denied) {
            return false;
        }
    }

    @Override
    public boolean mayListOwnerMetadata(UUID ownerActorUserId, UUID agentPrincipalId,
                                        UUID subjectUserId, String eventId) {
        OwnerContentDisclosure.ResourceFact fact = fact(ownerActorUserId, agentPrincipalId,
                subjectUserId, eventId, null);
        if (fact == null) {
            return false;
        }
        try {
            return disclosure.mayListMetadata(fact, ownerActorUserId);
        } catch (RuntimeException denied) {
            return false;
        }
    }

    @Override
    public <T> OwnerContentRead<T> readOwnerContent(
            UUID ownerActorUserId, UUID agentPrincipalId, UUID subjectUserId, String eventId,
            String reason, String contentPolicy, Supplier<T> contentRead) {
        OwnerContentDisclosure.ResourceFact fact = fact(ownerActorUserId, agentPrincipalId,
                subjectUserId, eventId, reason);
        if (fact == null || contentPolicy == null || contentRead == null) {
            return OwnerContentRead.masked("subject_partition_masked");
        }
        OwnerContentDisclosure.ReadResult<T> result =
                disclosure.readOrMask(fact, ownerActorUserId, contentRead);
        return new OwnerContentRead<>(result.decision().masked(),
                result.decision().maskedReason(), result.content());
    }

    private static OwnerContentDisclosure.ResourceFact fact(
            UUID ownerActorUserId, UUID agentPrincipalId, UUID subjectUserId, String eventId,
            String reason) {
        if (ownerActorUserId == null || agentPrincipalId == null || subjectUserId == null
                || eventId == null || eventId.isBlank()) {
            return null;
        }
        return new OwnerContentDisclosure.ResourceFact(
                subjectUserId, agentPrincipalId, "calendar_event", eventId, reason);
    }
}
