package com.cc01cc.p.xihe.cp.calendar;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * task-1920/task-2001 boundary: asks whether an Agent Owner may read the body of a row that
 * belongs to another human's subject partition.
 *
 * <p>The calendar package owns the partition fact (a non-null {@code subject_user_id} that is not
 * the viewer) but must not own the consent model, the four-tier policy or the audit/notice rows.
 * That evaluation lives in the Agent slice. This port is implemented in {@code cp.calendaraccess},
 * the same composition package that already supplies {@link CalendarAgentLookup}, so the calendar
 * slice keeps its inward dependencies and no {@code calendar -> agent} edge is created.</p>
 *
 * <p>Implementations must be read-only: a list read asks this question per row and must never
 * write audit rows or security-access notices. Allowed single-resource reads therefore have to go
 * through the full read path, not only this predicate.</p>
 */
public interface CalendarOwnerDisclosure {

    /**
     * @param ownerActorUserId the Agent Owner as resolved from the calendar row, never from the request
     * @param agentPrincipalId the Agent that authored the row
     * @param subjectUserId    the partition owner whose body would be exposed
     * @param eventId          the event identity the consent is scoped to
     * @param reason           caller-supplied break-glass reason, or null
     * @param contentPolicy    the Agent's persisted {@code content_visibility_policy}
     * @return true when the Owner may receive the body instead of metadata
     */
    boolean mayReadOwnerContent(UUID ownerActorUserId, UUID agentPrincipalId, UUID subjectUserId,
                                String eventId, String reason, String contentPolicy);

    /**
     * Whether the Owner may see that a protected row exists at all (still metadata-only). This is
     * a weaker question than {@link #mayReadOwnerContent}: a row must never silently disappear
     * from the Owner's list just because the body policy refuses. Implementations must not write
     * audit rows or notices.
     */
    boolean mayListOwnerMetadata(UUID ownerActorUserId, UUID agentPrincipalId, UUID subjectUserId,
                                 String eventId);

    /**
     * Single-resource body read through the shared disclosure service. Implementations write the
     * durable audit row and the owner notice inside the guarded read, and return a masked decision
     * (with no body) when the four-tier policy refuses.
     *
     * <p>A default keeps the port testable for list-only fixtures; production composition
     * overrides it with the Agent-slice adapter.</p>
     */
    default <T> OwnerContentRead<T> readOwnerContent(
            UUID ownerActorUserId, UUID agentPrincipalId, UUID subjectUserId, String eventId,
            String reason, String contentPolicy, Supplier<T> contentRead) {
        return OwnerContentRead.masked("subject_partition_masked");
    }

    /** Body/decision pair returned by {@link #readOwnerContent}. */
    record OwnerContentRead<T>(boolean masked, String maskedReason, T content) {

        public static <T> OwnerContentRead<T> masked(String reason) {
            return new OwnerContentRead<>(true, reason, null);
        }
    }
}
