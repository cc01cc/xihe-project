package com.cc01cc.p.xihe.cp.calendar;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * task-1856: the canonical visibility model for calendars.
 *
 * <p>Time visibility and detail-field visibility are deliberately separate from management.
 * An event-level override may only narrow a calendar default: it can lower time visibility,
 * switch detail fields off, or remove an audience, never add capability.</p>
 */
public final class CalendarVisibility {

    public static final String TIME_NONE = "none";
    public static final String TIME_BUSY_ONLY = "busy_only";
    public static final String TIME_TIME_TITLE = "time_title";
    public static final String TIME_FULL_DETAILS = "full_details";

    public static final String AUD_OWNER = "owner";
    public static final String AUD_EXPLICIT = "explicit";
    public static final String AUD_WORKSPACE = "workspace";
    public static final String AUD_ORG_SUBTREE = "org_subtree";
    public static final String AUD_ORG_ANCESTORS = "org_ancestors";
    public static final String AUD_INSTANCE_ADMIN = "instance_admin";

    public static final String MANAGE_READ_DETAILS = "read_details";
    public static final String MANAGE_WRITE_EVENTS = "write_events";
    public static final String MANAGE_MANAGE = "manage";
    public static final String MANAGE_CANCEL = "cancel";

    private static final List<String> TIME_ORDER = List.of(
            TIME_NONE, TIME_BUSY_ONLY, TIME_TIME_TITLE, TIME_FULL_DETAILS);
    private static final Set<String> AUDIENCES = Set.of(
            AUD_OWNER, AUD_EXPLICIT, AUD_WORKSPACE, AUD_ORG_SUBTREE, AUD_ORG_ANCESTORS,
            AUD_INSTANCE_ADMIN);

    private CalendarVisibility() {
    }

    public record Details(boolean title, boolean description, boolean participants,
            boolean refs, boolean conclusion) {

        public static Details hidden() {
            return new Details(false, false, false, false, false);
        }

        public static Details visible() {
            return new Details(true, true, true, true, true);
        }

        public Details narrow(Details override) {
            if (override == null) {
                return this;
            }
            return new Details(title() && override.title(),
                    description() && override.description(),
                    participants() && override.participants(),
                    refs() && override.refs(),
                    conclusion() && override.conclusion());
        }

        public Details onlyTitle() {
            return new Details(true, false, false, false, false);
        }
    }

    public record Management(boolean readDetails, boolean writeEvents, boolean manage,
            boolean cancel) {

        public static Management none() {
            return new Management(false, false, false, false);
        }

        public static Management owner() {
            return new Management(true, true, true, true);
        }
    }

    public record Settings(String timeVisibility, Details details, Management management,
            List<String> audiences, List<String> explicitPrincipals) {

        public Settings(String timeVisibility, Details details, Management management,
                List<String> audiences) {
            this(timeVisibility, details, management, audiences, List.of());
        }
    }

    /** Nullable fields mean "inherit"; an explicitly empty audience list removes all sharing. */
    public record Override(String timeVisibility, Details details, List<String> audiences) {
    }

    public record Access(boolean member, boolean owner, String group,
            Settings effective, boolean breakGlass) {
        public boolean detailsVisible() {
            return CalendarVisibility.project(effective, owner || breakGlass).anyDetailVisible();
        }
        public boolean masked() {
            return CalendarVisibility.project(effective, owner || breakGlass).masked();
        }
    }

    public static Settings defaultSettings() {
        return new Settings(TIME_BUSY_ONLY, Details.hidden(), Management.none(),
                List.of(AUD_OWNER, AUD_INSTANCE_ADMIN), List.of());
    }

    public static Settings ownerSettings() {
        return new Settings(TIME_FULL_DETAILS, Details.visible(), Management.owner(),
                List.of(AUD_OWNER, AUD_EXPLICIT, AUD_WORKSPACE, AUD_ORG_SUBTREE,
                        AUD_ORG_ANCESTORS, AUD_INSTANCE_ADMIN), List.of());
    }

    public static Settings normalizeDefault(Settings value) {
        if (value == null) {
            return defaultSettings();
        }
        String time = value.timeVisibility() == null ? TIME_BUSY_ONLY
                : requireTime(value.timeVisibility());
        Details details = value.details() == null ? Details.hidden() : value.details();
        Management management = value.management() == null ? Management.none()
                : value.management();
        return new Settings(time, details, management, normalizeAudiences(value.audiences()),
                normalizePrincipalIds(value.explicitPrincipals()));
    }

    public static Settings narrow(Settings defaults, Override override) {
        Settings base = normalizeDefault(defaults);
        if (override == null) {
            return base;
        }
        String time = override.timeVisibility() == null ? base.timeVisibility()
                : narrowerTime(base.timeVisibility(), requireTime(override.timeVisibility()));
        Details details = base.details().narrow(override.details());
        List<String> audiences = override.audiences() == null ? base.audiences()
                : intersectAudiences(base.audiences(), override.audiences());
        return new Settings(time, details, base.management(), audiences,
                base.explicitPrincipals());
    }

    /**
     * A requested override may equal or narrow a default, never broaden it. The service calls
     * this before persisting so an over-broad request is a 400, not a silently clamped write.
     */
    public static Override validateNarrowing(Settings defaults, Override override) {
        Settings base = normalizeDefault(defaults);
        if (override == null) {
            return null;
        }
        String requestedTime = override.timeVisibility() == null ? base.timeVisibility()
                : requireTime(override.timeVisibility());
        if (TIME_ORDER.indexOf(requestedTime) > TIME_ORDER.indexOf(base.timeVisibility())) {
            throw new IllegalArgumentException("event visibility cannot broaden time visibility");
        }
        Details requestedDetails = override.details() == null ? base.details()
                : override.details();
        if (requestedDetails.title() && !base.details().title()
                || requestedDetails.description() && !base.details().description()
                || requestedDetails.participants() && !base.details().participants()
                || requestedDetails.refs() && !base.details().refs()
                || requestedDetails.conclusion() && !base.details().conclusion()) {
            throw new IllegalArgumentException("event visibility cannot broaden detail fields");
        }
        if (override.audiences() != null) {
            List<String> requested = normalizeAudiences(override.audiences());
            if (!base.audiences().containsAll(requested)) {
                throw new IllegalArgumentException("event visibility cannot broaden audiences");
            }
        }
        return override;
    }

    public static Settings fullForOwner() {
        return ownerSettings();
    }

    /** One wire projection: which time and which detail fields a viewer may receive. */
    public record Projection(boolean timeVisible, boolean titleVisible, boolean descriptionVisible,
            boolean participantsVisible, boolean refsVisible, boolean conclusionVisible,
            boolean provenanceVisible, boolean eventRowVisible) {

        public boolean anyDetailVisible() {
            return titleVisible || descriptionVisible || participantsVisible
                    || refsVisible || conclusionVisible;
        }

        public boolean masked() {
            return !(titleVisible && descriptionVisible && participantsVisible && refsVisible
                    && conclusionVisible && provenanceVisible);
        }
    }

    /**
     * The four time-visibility levels are projected here once. Owners and audited break-glass
     * readers keep their privileged full view; everyone else receives exactly the calendar/event
     * default. A busy-only row is a busy block, not an event row, so list reads do not leak its
     * identifier or details.
     */
    public static Projection project(Settings effective, boolean privileged) {
        Settings settings = normalizeDefault(effective);
        if (privileged) {
            return new Projection(true, true, true, true, true, true, true, true);
        }
        return switch (settings.timeVisibility()) {
            case TIME_NONE -> new Projection(false, false, false, false, false, false, false,
                    false);
            case TIME_BUSY_ONLY -> new Projection(true, false, false, false, false, false, false,
                    false);
            case TIME_TIME_TITLE -> new Projection(true, true, false, false, false, false, false,
                    true);
            case TIME_FULL_DETAILS -> new Projection(true, settings.details().title(),
                    settings.details().description(), settings.details().participants(),
                    settings.details().refs(), settings.details().conclusion(), true, true);
            default -> throw new IllegalStateException(
                    "unknown calendar time visibility: " + settings.timeVisibility());
        };
    }

    public static String narrowerTime(String left, String right) {
        int l = TIME_ORDER.indexOf(left);
        int r = TIME_ORDER.indexOf(right);
        return TIME_ORDER.get(Math.min(l, r));
    }

    public static boolean includesAudience(Settings value, String audience) {
        return normalizeDefault(value).audiences().contains(audience);
    }

    static JsonNode toJson(ObjectMapper mapper, Settings value) {
        return mapper.valueToTree(normalizeDefault(value));
    }

    static Settings fromJson(ObjectMapper mapper, JsonNode node) {
        if (node == null || node.isNull()) {
            return defaultSettings();
        }
        return normalizeDefault(mapper.convertValue(node, Settings.class));
    }

    static Override fromOverrideJson(ObjectMapper mapper, JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return mapper.convertValue(node, Override.class);
    }

    static List<String> normalizeAudiences(List<String> values) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (values != null) {
            for (String value : values) {
                if (value == null || value.isBlank()) {
                    continue;
                }
                String normalized = value.trim();
                if (!AUDIENCES.contains(normalized)) {
                    throw new IllegalArgumentException("unknown calendar audience: " + normalized);
                }
                result.add(normalized);
            }
        }
        return List.copyOf(result);
    }

    static List<String> intersectAudiences(List<String> defaults, List<String> override) {
        List<String> normalizedOverride = normalizeAudiences(override);
        ArrayList<String> result = new ArrayList<>();
        for (String value : normalizeAudiences(defaults)) {
            if (normalizedOverride.contains(value)) {
                result.add(value);
            }
        }
        return List.copyOf(result);
    }

    static List<String> normalizePrincipalIds(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        ArrayList<String> result = new ArrayList<>();
        for (String value : values) {
            if (value == null || value.isBlank()) {
                continue;
            }
            String normalized = value.trim();
            if (!normalized.matches(
                    "[0-9a-fA-F-]{36}")) {
                throw new IllegalArgumentException(
                        "explicitPrincipals entries must be principal UUIDs");
            }
            if (!result.contains(normalized)) {
                result.add(normalized);
            }
        }
        if (result.size() > 100) {
            throw new IllegalArgumentException("explicitPrincipals is capped at 100 entries");
        }
        return List.copyOf(result);
    }

    private static String requireTime(String value) {
        if (!TIME_ORDER.contains(value)) {
            throw new IllegalArgumentException("unknown calendar time visibility: " + value);
        }
        return value;
    }
}
