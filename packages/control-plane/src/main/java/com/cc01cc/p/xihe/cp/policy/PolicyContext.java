package com.cc01cc.p.xihe.cp.policy;

import java.util.List;
import java.util.Map;

public record PolicyContext(Map<String, ToolFaceRegistry.Face> extraFaces,
                            String mode,
                            PolicyLayer modeLayer,
                            String sessionMode,
                            List<String> askActionClasses,
                            PolicyLayer askLayer) {
    public static final List<String> DEFAULT_ASK_ACTION_CLASSES = List.of(
            "write", "exec", "delete",
            ToolFaceRegistry.ACTION_NETWORK,
            "CREATE_ACCOUNT", "CREATE_TEMPLATE", "MANAGE_WORKSPACE_AGENTS", "SPAWN_AGENT");
    public PolicyContext(Map<String, ToolFaceRegistry.Face> extraFaces,
                         String mode,
                         PolicyLayer modeLayer) {
        this(extraFaces, mode, modeLayer, mode, null, null);
    }
    public PolicyContext(Map<String, ToolFaceRegistry.Face> extraFaces,
                         String mode,
                         PolicyLayer modeLayer,
                         String sessionMode) {
        this(extraFaces, mode, modeLayer, sessionMode, null, null);
    }
    public static final PolicyContext EMPTY = new PolicyContext(Map.of(), null, null);
    public static PolicyContext failedClosed() {
        return failedClosed(null);
    }
    public static PolicyContext failedClosed(String sessionMode) {
        return new PolicyContext(Map.of(), null, null, sessionMode,
                List.copyOf(ToolFaceRegistry.builtinActionClasses()), PolicyLayer.INSTANCE);
    }
    public PolicyContext {
        extraFaces = Map.copyOf(extraFaces == null ? Map.of() : extraFaces);
        askActionClasses = askActionClasses == null
                ? DEFAULT_ASK_ACTION_CLASSES
                : List.copyOf(askActionClasses);
        askLayer = askLayer == null ? PolicyLayer.BUILTIN : askLayer;
    }
}
