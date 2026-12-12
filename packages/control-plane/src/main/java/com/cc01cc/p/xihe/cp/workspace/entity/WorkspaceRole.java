package com.cc01cc.p.xihe.cp.workspace.entity;

/**
 * Workspace access roles. {@code ADMIN}/{@code MEMBER} are stored values that
 * canonicalize to EDITOR so an existing row keeps working.
 */
public enum WorkspaceRole {
    OWNER,
    EDITOR,
    ADMIN,
    MEMBER,
    VIEWER;

    /** Canonical role exposed through TenantContext / access decisions. */
    public String canonicalName() {
        return switch (this) {
            case OWNER -> "OWNER";
            case VIEWER -> "VIEWER";
            case EDITOR, ADMIN, MEMBER -> "EDITOR";
        };
    }

    public static boolean canWrite(String role) {
        return "OWNER".equals(role) || "EDITOR".equals(role) || "ADMIN".equals(role) || "MEMBER".equals(role);
    }

    public static boolean canManage(String role) {
        return "OWNER".equals(role);
    }
}
