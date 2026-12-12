package com.cc01cc.p.xihe.cp.event;

public final class GuardSurfaceWire {
    public static final String SURFACE_CONTEXT = "context";
    public static final String SURFACE_TOOL = "tool";
    public static final String SURFACE_SKILL = "skill";
    private GuardSurfaceWire() {
    }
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
