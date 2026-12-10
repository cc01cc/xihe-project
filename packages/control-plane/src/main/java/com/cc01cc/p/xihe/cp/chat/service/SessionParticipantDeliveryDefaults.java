package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * PLAN-0690 T2.1: the roster-level default delivery roles stored in
 * {@code session_participants.delivery_defaults}. The values are lower-case wire tokens (not the
 * upper-case policy vocabulary) because they travel in the same shape the composer consumes.
 *
 * <p>The database CHECK is the last line of defence; this class gives the API a stable 400 before
 * the row is written and normalises duplicates so the stored array stays a set.</p>
 */
public final class SessionParticipantDeliveryDefaults {

    public static final String TO = "to";
    public static final String CC = "cc";
    public static final String MENTION_ONLY = "mention_only";
    public static final Set<String> ALLOWED = Set.of(TO, CC, MENTION_ONLY);

    private SessionParticipantDeliveryDefaults() {}

    /**
     * Validates and de-duplicates a requested set, preserving the caller's first-seen order.
     * {@code null} means "no defaults configured" and stays {@code null}; an empty list is legal
     * and stores an empty array.
     */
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

    /** The read face: {@code null} stays {@code null}; a stored array becomes an ordered list. */
    public static List<String> viewOf(String[] stored) {
        return stored == null ? null : List.copyOf(Arrays.asList(stored));
    }

    /** True when the stored array carries the default-TO flag. */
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

    /**
     * Returns the stored defaults with the default-TO flag added or removed. Other flags keep their
     * order; a {@code null} input is treated as "no defaults configured" and becomes an empty array
     * only when the caller is asking for a concrete value.
     */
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
