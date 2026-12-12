package com.cc01cc.p.xihe.cp.calendar;

import java.util.UUID;
import java.util.function.Supplier;

public interface CalendarOwnerDisclosure {
    boolean mayReadOwnerContent(UUID ownerActorUserId, UUID agentPrincipalId, UUID subjectUserId,
                                String eventId, String reason, String contentPolicy);
    boolean mayListOwnerMetadata(UUID ownerActorUserId, UUID agentPrincipalId, UUID subjectUserId,
                                 String eventId);
    default <T> OwnerContentRead<T> readOwnerContent(
            UUID ownerActorUserId, UUID agentPrincipalId, UUID subjectUserId, String eventId,
            String reason, String contentPolicy, Supplier<T> contentRead) {
        return OwnerContentRead.masked("subject_partition_masked");
    }
    record OwnerContentRead<T>(boolean masked, String maskedReason, T content) {
        public static <T> OwnerContentRead<T> masked(String reason) {
            return new OwnerContentRead<>(true, reason, null);
        }
    }
}
