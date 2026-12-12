package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

final class ChatToTargets {
    static final String FIELD = "toParticipantIds";
    private ChatToTargets() {}
    static List<UUID> parse(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw invalid("toParticipantIds must be an array of participant UUID strings");
        }
        LinkedHashSet<UUID> ordered = new LinkedHashSet<>();
        for (Object item : list) {
            if (!(item instanceof String value) || value.isBlank()) {
                throw invalid("toParticipantIds entries must be participant UUID strings");
            }
            try {
                ordered.add(UUID.fromString(value.trim()));
            } catch (IllegalArgumentException notAUuid) {
                throw invalid("toParticipantIds entries must be participant UUID strings");
            }
        }
        return new ArrayList<>(ordered);
    }
    static boolean isExplicitEmptySelection(Object raw) {
        return raw instanceof List<?> list && list.isEmpty();
    }
    static boolean isAbsent(Object raw) {
        return raw == null;
    }
    static List<String> canonical(List<UUID> participantIds) {
        if (participantIds == null || participantIds.isEmpty()) {
            return List.of();
        }
        return participantIds.stream()
                .filter(java.util.Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .sorted()
                .toList();
    }
    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
