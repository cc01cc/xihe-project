package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class SessionParticipantDeliveryDefaults {
    public static final String TO = "to";
    public static final String CC = "cc";
    public static final String MENTION_ONLY = "mention_only";
    public static final Set<String> ALLOWED = Set.of(TO, CC, MENTION_ONLY);
    private SessionParticipantDeliveryDefaults() {}
    public static String[] normalize(List<String> requested) {
        if (requested == null) {
            return null;
        }
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (String value : requested) {
            if (value == null || !ALLOWED.contains(value)) {
                throw invalid();
            }
            values.add(value);
        }
        return values.toArray(String[]::new);
    }
    public static List<String> viewOf(String[] stored) {
        return stored == null ? null : List.copyOf(Arrays.asList(stored));
    }
    public static boolean hasTo(String[] stored) {
        if (stored == null) {
            return false;
        }
        for (String value : stored) {
            if (TO.equals(value)) {
                return true;
            }
        }
        return false;
    }
    public static String[] withTo(String[] stored, boolean enabled) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        if (stored != null) {
            for (String value : stored) {
                if (ALLOWED.contains(value)) {
                    values.add(value);
                }
            }
        }
        if (enabled) {
            values.add(TO);
        } else {
            values.remove(TO);
        }
        return values.toArray(String[]::new);
    }
    private static CpApiException invalid() {
        return new CpApiException(HttpStatus.BAD_REQUEST, "PARTICIPANT_DELIVERY_DEFAULTS_INVALID",
                "deliveryDefaults may contain only to, cc, mention_only");
    }
}
