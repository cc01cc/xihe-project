package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import tools.jackson.databind.node.ObjectNode;

public interface GuardApplyPort {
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
    Prepared prepare(TriggerRecords.DeliveryContext context, String advisorKind,
                     String recommendation, ObjectNode beforeDoc);
    static GuardApplyPort unavailable() {
        return (context, advisorKind, recommendation, beforeDoc) ->
                Prepared.advice("apply:guard_unwired");
    }
}
