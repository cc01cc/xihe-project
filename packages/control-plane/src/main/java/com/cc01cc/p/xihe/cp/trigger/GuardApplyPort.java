package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import tools.jackson.databind.node.ObjectNode;

/**
 * task-1912: the dependency-inverted seam between the advice executor and the guard side.
 *
 * <p>Why a port instead of a direct call: the apply decision reads org-unit grants and narrows
 * surface documents, both of which live in {@code cp.service}/{@code cp.policy}; importing those
 * from {@code cp.trigger} would add an owner edge the architecture baseline does not carry. The
 * executor (trigger side) asks this port; the guard side supplies a real implementation. A missing
 * implementation is a deliberate <b>advice-only</b> answer: the human stays answerable, and no
 * surface changes.</p>
 *
 * <p>One method, one transaction boundary. {@link #prepare} answers either "advice only" (no
 * grant or a blocked recommendation) or "apply" with the exact documents to persist. The caller
 * owns the durable insert and the delivery settlement, so a crash between them is recoverable
 * (the unique delivery key makes a replay idempotent).</p>
 */
public interface GuardApplyPort {

    /**
     * One prepared apply.
     *
     * @param apply   whether this delivery is allowed to apply (grant + narrowing + applicability)
     * @param reason  a bounded settlement token (e.g. {@code apply:no_central_grant},
     *                {@code apply:tool_surface_narrowed}); never free text from the advice
     * @param before  the assembled surface before the apply (may be {@code null} when not applying)
     * @param after   the narrowed surface to persist (may be {@code null} when not applying)
     * @param grantRefs bounded org-unit identifiers for the audit row
     */
    record Prepared(
            boolean apply,
            String reason,
            ObjectNode before,
            ObjectNode after,
            java.util.List<String> grantRefs) {

        public static Prepared advice(String reason) {
            return new Prepared(false, reason, null, null, java.util.List.of());
        }
    }

    /**
     * Decides what one advice delivery of an assembled guard event may do.
     *
     * @param context   the loaded delivery context (event + subscription + claim)
     * @param advisorKind the registered advisor kind the subscription named
     * @param recommendation the presentation the advisor produced (e.g. {@code narrow})
     * @param beforeDoc the surface document the producer published
     */
    Prepared prepare(TriggerRecords.DeliveryContext context, String advisorKind,
                     String recommendation, ObjectNode beforeDoc);

    /** No guard side wired (bootstrap/tests): every apply opportunity answers advice only. */
    static GuardApplyPort unavailable() {
        return (context, advisorKind, recommendation, beforeDoc) ->
                Prepared.advice("apply:guard_unwired");
    }
}
