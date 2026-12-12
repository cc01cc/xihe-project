package com.cc01cc.p.xihe.cp.config;

import org.springframework.http.HttpStatus;
import java.util.Set;
import java.util.UUID;

public final class TenantContext {
    private static final ThreadLocal<String> currentUserId = new ThreadLocal<>();
    private static final ThreadLocal<String> currentWorkspaceId = new ThreadLocal<>();
    private static final ThreadLocal<String> currentWorkspacePath = new ThreadLocal<>();
    private static final ThreadLocal<Set<String>> CURRENT_CAPABILITIES = new ThreadLocal<>();
    private static final ThreadLocal<String> currentWorkspaceRole = new ThreadLocal<>();
    private static final ThreadLocal<String> currentWorkspaceSource = new ThreadLocal<>();
    public static void setUserId(String userId) {
        currentUserId.set(userId);
    }
    public static String getUserId() {
        return currentUserId.get();
    }
    public static void setCapabilities(Set<String> capabilities) {
        CURRENT_CAPABILITIES.set(capabilities == null ? Set.of() : Set.copyOf(capabilities));
    }
    public static Set<String> getCapabilities() {
        Set<String> capabilities = CURRENT_CAPABILITIES.get();
        return capabilities == null ? Set.of() : capabilities;
    }
    public static boolean hasCapability(String capability) {
        return capability != null && getCapabilities().contains(capability);
    }
    public static void setWorkspaceId(String workspaceId) {
        currentWorkspaceId.set(workspaceId);
    }
    public static String getWorkspaceId() {
        return currentWorkspaceId.get();
    }
    public static void setWorkspacePath(String path) {
        currentWorkspacePath.set(path);
    }
    public static String getWorkspacePath() {
        return currentWorkspacePath.get();
    }
    public static void setWorkspaceRole(String role) {
        currentWorkspaceRole.set(role);
    }
    public static String getWorkspaceRole() {
        return currentWorkspaceRole.get();
    }
    public static void setWorkspaceSource(String source) {
        currentWorkspaceSource.set(source);
    }
    public static String getWorkspaceSource() {
        return currentWorkspaceSource.get();
    }
    public static void clear() {
        currentUserId.remove();
        currentWorkspaceId.remove();
        currentWorkspacePath.remove();
        CURRENT_CAPABILITIES.remove();
        currentWorkspaceRole.remove();
        currentWorkspaceSource.remove();
    }
    public static String normalizeWorkspaceId(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim()).toString();
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_WORKSPACE_ID",
                    "X-Workspace-Id must be a UUID");
        }
    }
    public static void requireWorkspaceMatches(String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        String normalized;
        try {
            normalized = UUID.fromString(value.trim()).toString();
        } catch (IllegalArgumentException e) {
            return;
        }
        if (!normalized.equalsIgnoreCase(currentWorkspaceId.get())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                    "Workspace access denied");
        }
    }
    private TenantContext() {}
}
