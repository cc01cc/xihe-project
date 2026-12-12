package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.UUID;

public final class PrincipalGrantActionCatalog {
    public static final String SOURCE_DIRECT = "direct";
    public static final String READ_STATE_READ = "read";
    private static final String WILDCARD = "*";
    private static final List<String> MANAGEABLE_ACTION_CLASSES = List.of(
            ToolFaceRegistry.ACTION_CREATE_ACCOUNT,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS);
    private PrincipalGrantActionCatalog() {}
    public static List<String> manageableActionClasses() {
        return MANAGEABLE_ACTION_CLASSES;
    }
    public static boolean manageable(String actionClass) {
        return MANAGEABLE_ACTION_CLASSES.contains(actionClass);
    }
    public static GrantIntersectionEvaluator.PermissionAtom requireManageable(String actionClass,
            String resource) {
        if (actionClass == null || actionClass.isBlank()) {
            throw invalidAtom("actionClass is required");
        }
        if (!ToolFaceRegistry.builtinActionClasses().contains(actionClass)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "UNKNOWN_ACTION_CLASS",
                    "Unknown actionClass");
        }
        if (!manageable(actionClass)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "UNMANAGEABLE_ACTION_CLASS",
                    "This actionClass cannot be granted through this surface");
        }
        return new GrantIntersectionEvaluator.PermissionAtom(actionClass,
                canonicalResource(actionClass, resource));
    }
    private static String canonicalResource(String actionClass, String resource) {
        String trimmed = resource == null ? "" : resource.trim();
        if (ToolFaceRegistry.ACTION_CREATE_ACCOUNT.equals(actionClass)) {
            if (trimmed.isEmpty() || WILDCARD.equals(trimmed)) {
                return WILDCARD;
            }
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_GRANT_RESOURCE",
                    "CREATE_ACCOUNT is instance wide and only accepts resource '*'");
        }
        if (trimmed.isEmpty() || WILDCARD.equals(trimmed)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_GRANT_RESOURCE",
                    "MANAGE_WORKSPACE_AGENTS requires a concrete workspace UUID, not '*'");
        }
        try {
            UUID workspaceId = UUID.fromString(trimmed);
            if (!workspaceId.toString().equalsIgnoreCase(trimmed)) {
                throw invalidWorkspaceResource();
            }
            return workspaceId.toString();
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_GRANT_RESOURCE",
                    "MANAGE_WORKSPACE_AGENTS resource must be a workspace UUID", e);
        }
    }
    private static CpApiException invalidWorkspaceResource() {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_GRANT_RESOURCE",
                "MANAGE_WORKSPACE_AGENTS resource must be a workspace UUID");
    }
    private static CpApiException invalidAtom(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
