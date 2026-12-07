package com.cc01cc.p.xihe.cp.event;

/**
 * task-1912: the one mapping from an assembled guard event's wire name to the surface it describes.
 *
 * <p>It lives in {@code event} because both ends need it and neither owns the other: the trigger
 * delivery path (which settles the apply reference) and the chat apply bridge (which derives the
 * target document) must agree on this spelling, and a {@code trigger -> chat} edge would close a
 * slice cycle. The mapping is pure and has no dependency of its own.</p>
 */
public final class GuardSurfaceWire {

    public static final String SURFACE_CONTEXT = "context";
    public static final String SURFACE_TOOL = "tool";
    public static final String SURFACE_SKILL = "skill";

    private GuardSurfaceWire() {
    }

    /** The surface an assembled event describes, or {@code null} for any other event type. */
    public static String surfaceOf(String wireEventType) {
        if (wireEventType == null) {
            return null;
        }
        return switch (wireEventType) {
            case "run.context.assembled" -> SURFACE_CONTEXT;
            case "tool.surface.assembled" -> SURFACE_TOOL;
            case "skill.surface.assembled" -> SURFACE_SKILL;
            default -> null;
        };
    }
}
