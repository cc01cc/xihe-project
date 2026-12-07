package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.agent.AgentUserDataReadGuard;
import com.cc01cc.p.xihe.cp.calendar.CalendarOwnerDisclosure;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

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

    private final AgentPrincipalReader principals;
    private final AgentUserDataReadGuard guard;

    public CalendarOwnerDisclosureAdapter(AgentPrincipalReader principals,
                                         AgentUserDataReadGuard guard) {
        this.principals = principals;
        this.guard = guard;
    }

    @Override
    public boolean mayReadOwnerContent(UUID ownerActorUserId, UUID agentPrincipalId,
                                       UUID subjectUserId, String eventId, String reason,
                                       String contentPolicy) {
        if (ownerActorUserId == null || agentPrincipalId == null || subjectUserId == null
                || eventId == null || eventId.isBlank() || contentPolicy == null) {
            return false;
        }
        Optional<AgentPrincipalReader.Policy> policy = principals.find(agentPrincipalId);
        if (policy.isEmpty()
                || "principal".equals(policy.get().dataPartition())
                || "workspace".equals(policy.get().dataPartition())
                || !contentPolicy.equals(policy.get().contentVisibilityPolicy())) {
            return false;
        }
        try {
            guard.authorize(new AgentUserDataReadGuard.ReadRequest(
                    subjectUserId, agentPrincipalId, "calendar_event", eventId,
                    ownerActorUserId, contentPolicy, reason));
            return true;
        } catch (RuntimeException denied) {
            return false;
        }
    }

    @Override
    public boolean mayListOwnerMetadata(UUID ownerActorUserId, UUID agentPrincipalId,
                                        UUID subjectUserId, String eventId) {
        if (ownerActorUserId == null || agentPrincipalId == null || subjectUserId == null
                || eventId == null || eventId.isBlank()) {
            return false;
        }
        Optional<AgentPrincipalReader.Policy> policy = principals.find(agentPrincipalId);
        if (policy.isEmpty()
                || "principal".equals(policy.get().dataPartition())
                || "workspace".equals(policy.get().dataPartition())) {
            return false;
        }
        try {
            guard.authorizeMetadata(new AgentUserDataReadGuard.ReadRequest(
                    subjectUserId, agentPrincipalId, "calendar_event", eventId,
                    ownerActorUserId, policy.get().contentVisibilityPolicy(), null));
            return true;
        } catch (RuntimeException denied) {
            return false;
        }
    }
}
