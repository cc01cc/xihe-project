package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/**
 * task-1856: one place decides whether an actor may see calendar details, write an event, or
 * manage a calendar. No controller or repository repeats this matrix.
 *
 * <p>Agent Owner means the human resolved by {@code agent_principals.agent_owner_user_id}. A
 * calendar is owner-visible in full; a private calendar is busy-only for everyone else. An
 * instance administrator can only break-glass with an explicit reason, and the read is audited.</p>
 */
@Service
public class CalendarAccess {

    private final CalendarAgentLookup agents;
    private final CalendarWorkspaceAccess workspaces;
    private final CalendarOrgAudience orgAudience;
    private final AuthzContext authz;
    private final CalendarAudit audit;

    public CalendarAccess(CalendarAgentLookup agents, CalendarWorkspaceAccess workspaces,
                          CalendarOrgAudience orgAudience, AuthzContext authz,
                          CalendarAudit audit) {
        this.agents = agents;
        this.workspaces = workspaces;
        this.orgAudience = orgAudience;
        this.authz = authz;
        this.audit = audit;
    }

    public enum Group { MINE, AGENT, MEMBER }

    public record Decision(Group group, boolean owner, boolean member,
            CalendarVisibility.Settings effective, boolean breakGlass) {

        public boolean detailsVisible() {
            return owner || breakGlass
                    || effective.timeVisibility().equals(CalendarVisibility.TIME_FULL_DETAILS)
                    || effective.timeVisibility().equals(CalendarVisibility.TIME_TIME_TITLE);
        }

        public boolean canReadDetails() {
            return owner || breakGlass || effective.management().readDetails();
        }

        public boolean canWriteEvents() {
            return owner || effective.management().writeEvents();
        }

        public boolean canManage() {
            return owner || effective.management().manage();
        }

        public boolean canCancel() {
            return owner || effective.management().cancel();
        }
    }

    /**
     * Resolve visibility for a calendar. {@code reason} is only consulted for the explicit
     * break-glass path; a blank reason on an otherwise denied admin read is rejected.
     */
    public Decision resolve(UUID actorId, CalendarSubject calendar,
                            CalendarVisibility.Override eventOverride, String reason) {
        CalendarVisibility.Settings defaults = CalendarVisibility.fromJson(
                CalendarSubjectJson.mapper(), calendar.getVisibilityDefault());
        CalendarVisibility.Settings effective = CalendarVisibility.narrow(defaults, eventOverride);

        boolean humanOwner = CalendarSubject.OWNER_HUMAN.equals(calendar.getOwnerPrincipalKind())
                && calendar.getOwnerPrincipalId().equals(actorId);
        Optional<CalendarAgentLookup.AgentRef> agent = Optional.empty();
        if (CalendarSubject.OWNER_AGENT.equals(calendar.getOwnerPrincipalKind())) {
            agent = agents.find(calendar.getOwnerPrincipalId());
            CalendarAgentLookup.AgentRef agentRef = agent.orElseThrow(() ->
                    new CpApiException(HttpStatus.FORBIDDEN, "CALENDAR_FORBIDDEN",
                            "Agent calendar owner is unavailable"));
            if (agentRef.disabled() || agentRef.ownerUserId() == null) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "CALENDAR_FORBIDDEN",
                        "Agent calendar owner is unavailable");
            }
        }
        boolean agentOwner = agent.map(CalendarAgentLookup.AgentRef::ownerUserId)
                .filter(actorId::equals)
                .isPresent();
        boolean owner = humanOwner || agentOwner;
        boolean member = calendar.getWorkspaceId() != null
                && workspaces.isMember(calendar.getWorkspaceId(), actorId);

        if (owner) {
            return new Decision(groupFor(calendar, humanOwner, agentOwner), true, member,
                    CalendarVisibility.fullForOwner(), false);
        }
        if (instanceAudience(effective) && authz.isInstanceAdmin(actorId)
                && reason != null && !reason.isBlank()
                ) {
            audit.breakGlass(actorId, calendar, reason);
            return new Decision(groupFor(calendar, false, false), false, member,
                    CalendarVisibility.fullForOwner(), true);
        }
        if (explicitAudience(effective) && explicitlyNamed(effective, actorId)) {
            return new Decision(groupFor(calendar, false, false), false, member,
                    effective, false);
        }
        if (workspaceAudience(effective) && member) {
            return new Decision(Group.MEMBER, false, true, effective, false);
        }
        if (orgAudience(effective) && orgAudience.isNamedAudience(actorId, calendar,
                effective)) {
            return new Decision(Group.MEMBER, false, true, effective, false);
        }
        throw new CpApiException(HttpStatus.FORBIDDEN, "CALENDAR_FORBIDDEN",
                "Calendar is not visible to this principal");
    }

    public Decision resolveListed(UUID actorId, CalendarSubject calendar) {
        try {
            return resolve(actorId, calendar, null, null);
        } catch (CpApiException denied) {
            if (denied.getStatus() == HttpStatus.FORBIDDEN) {
                return null;
            }
            throw denied;
        }
    }

    public static CalendarVisibility.Settings eventSettings(CalendarSubject calendar,
            CalendarVisibility.Override override) {
        CalendarVisibility.Settings defaults = CalendarVisibility.fromJson(
                CalendarSubjectJson.mapper(), calendar.getVisibilityDefault());
        return CalendarVisibility.narrow(defaults, override);
    }

    private static Group groupFor(CalendarSubject calendar, boolean humanOwner,
            boolean agentOwner) {
        if (humanOwner) {
            return Group.MINE;
        }
        if (agentOwner) {
            return Group.AGENT;
        }
        return Group.MEMBER;
    }

    private static boolean explicitAudience(CalendarVisibility.Settings settings) {
        return settings.audiences().contains(CalendarVisibility.AUD_EXPLICIT);
    }

    private static boolean explicitlyNamed(CalendarVisibility.Settings settings, UUID actorId) {
        return settings.explicitPrincipals().stream()
                .anyMatch(value -> value.equalsIgnoreCase(actorId.toString()));
    }

    private static boolean workspaceAudience(CalendarVisibility.Settings settings) {
        return settings.audiences().contains(CalendarVisibility.AUD_WORKSPACE);
    }

    private static boolean orgAudience(CalendarVisibility.Settings settings) {
        return settings.audiences().contains(CalendarVisibility.AUD_ORG_SUBTREE)
                || settings.audiences().contains(CalendarVisibility.AUD_ORG_ANCESTORS);
    }

    private static boolean instanceAudience(CalendarVisibility.Settings settings) {
        return settings.audiences().contains(CalendarVisibility.AUD_INSTANCE_ADMIN);
    }
}
