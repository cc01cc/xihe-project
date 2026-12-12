package com.cc01cc.p.xihe.cp.policy;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;

@Component
public class PolicyEngine {
    private final AuditLogger audit;
    private final PolicyContextProvider contextProvider;
    private final GrantAuthorizationService grantAuthorizationService;
    private final ToolFaceRegistry builtinRegistry;
    private final HardGuard hardGuard;
    public PolicyEngine(AuditLogger audit, PolicyContextProvider contextProvider) {
        this(audit, contextProvider, null);
    }
    @Autowired
    public PolicyEngine(AuditLogger audit, PolicyContextProvider contextProvider,
                        GrantAuthorizationService grantAuthorizationService) {
        this.audit = audit;
        this.contextProvider = contextProvider;
        this.grantAuthorizationService = grantAuthorizationService;
        this.builtinRegistry = new ToolFaceRegistry();
        this.hardGuard = new HardGuard();
    }
    private FsResourceKeys fsResourceKeys;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFsResourceKeys(FsResourceKeys producer) {
        this.fsResourceKeys = producer;
    }
    private List<String> declarationResources(String toolName, String workspaceId,
                                              List<String> resources) {
        if (fsResourceKeys == null || resources == null || resources.isEmpty()) {
            return resources;
        }
        boolean relativeAllowed = HardGuard.workspaceFileTools().contains(toolName);
        return resources.stream()
                .map(resource -> declarationResource(workspaceId, resource, relativeAllowed))
                .toList();
    }
    private String declarationResource(String workspaceId, String resource, boolean relativeAllowed) {
        String declaration = fsResourceKeys.declarationKeyFor(workspaceId, resource);
        if (declaration == null && relativeAllowed) {
            declaration = fsResourceKeys.declarationKeyForRelative(workspaceId, resource);
        }
        return declaration == null ? resource : declaration;
    }
    public boolean allowsByGrant(PolicyContext context, String toolName, String body, String sessionId,
                                 String userId, String workspaceId, boolean userPrincipalOnly) {
        return allowsByGrant(context, toolName, body, sessionId, userId, workspaceId,
                userPrincipalOnly, List.of());
    }
    public boolean allowsByGrant(PolicyContext context, String toolName, String body, String sessionId,
                                 String userId, String workspaceId, boolean userPrincipalOnly,
                                 List<String> additionalResources) {
        return allowsByGrant(context, toolName, body, sessionId, userId, workspaceId,
                userPrincipalOnly, additionalResources, List.of());
    }
    public boolean allowsByGrant(PolicyContext context, String toolName, String body, String sessionId,
                                 String userId, String workspaceId, boolean userPrincipalOnly,
                                 List<String> additionalResources,
                                 List<String> additionalActionClasses) {
        return allowsByGrant(context, toolName, body, sessionId, userId, workspaceId, userPrincipalOnly,
                additionalResources, additionalActionClasses, null, null, null);
    }
    public boolean allowsByGrant(PolicyContext context, String toolName, String body, String sessionId,
                                 String userId, String workspaceId, boolean userPrincipalOnly,
                                 List<String> additionalResources,
                                 List<String> additionalActionClasses,
                                 String runId, String responderPrincipalId,
                                 String responderParticipantId) {
        if (grantAuthorizationService == null || context == null || toolName == null || toolName.isBlank()) {
            return false;
        }
        ToolFaceRegistry registry = context.extraFaces().isEmpty()
                ? builtinRegistry
                : new ToolFaceRegistry(context.extraFaces());
        ToolFaceRegistry.Face face = registry.faceOf(toolName);
        PolicyRequest request = new PolicyRequest(toolName,
                mergeActionClasses(registry.actionClassesOf(toolName), additionalActionClasses),
                mergeResources(
                        declarationResources(toolName, workspaceId, PolicyResourceExtractor.extract(body)),
                        additionalResources),
                face.shape(), userId, workspaceId, sessionId,
                responderPrincipalId, responderParticipantId);
        var hardDeny = hardGuard.checkWorkspaceResources(toolName, request.resources())
                .or(() -> hardGuard.check(request));
        if (hardDeny.isPresent()) {
            audit.record(sessionId, toolName, "policy_hard_deny",
                    hardDeny.get().kind() + ":" + hardDeny.get().reason());
            return false;
        }
        return userPrincipalOnly
                ? grantAuthorizationService.allowsUserOnly(request)
                : grantAuthorizationService.allows(request, runId);
    }
    public boolean allowsResource(PolicyContext context, String actionClass, String resource,
                                  String sessionId, String userId, String workspaceId,
                                  boolean userPrincipalOnly) {
        if (grantAuthorizationService == null || context == null
                || actionClass == null || actionClass.isBlank()
                || resource == null || resource.isBlank()) {
            return false;
        }
        PolicyRequest request = new PolicyRequest("tools/list", List.of(actionClass),
                List.of(resource), ToolShape.STRUCTURED, userId, workspaceId, sessionId, null, null);
        var hardDeny = hardGuard.checkWorkspaceResources(request.tool(), request.resources())
                .or(() -> hardGuard.check(request));
        if (hardDeny.isPresent()) {
            audit.record(sessionId, request.tool(), "policy_hard_deny",
                    hardDeny.get().kind() + ":" + hardDeny.get().reason());
            return false;
        }
        return userPrincipalOnly
                ? grantAuthorizationService.allowsUserOnly(request)
                : grantAuthorizationService.allows(request);
    }
    public boolean allowsResourceForRun(PolicyContext context, String actionClass, String resource,
                                        String sessionId, String userId, String workspaceId,
                                        String runId, String responderPrincipalId) {
        if (grantAuthorizationService == null || context == null
                || actionClass == null || actionClass.isBlank()
                || resource == null || resource.isBlank()
                || runId == null || runId.isBlank()
                || responderPrincipalId == null || responderPrincipalId.isBlank()) {
            return false;
        }
        PolicyRequest request = new PolicyRequest("tools/call", List.of(actionClass),
                List.of(resource), ToolShape.STRUCTURED, userId, workspaceId, sessionId,
                responderPrincipalId, null);
        var hardDeny = hardGuard.checkWorkspaceResources(request.tool(), request.resources())
                .or(() -> hardGuard.check(request));
        if (hardDeny.isPresent()) {
            audit.record(sessionId, request.tool(), "policy_hard_deny",
                    hardDeny.get().kind() + ":" + hardDeny.get().reason());
            return false;
        }
        return grantAuthorizationService.allows(request, runId);
    }
    private static List<String> mergeResources(List<String> extracted, List<String> additional) {
        if (additional == null || additional.isEmpty()) {
            return extracted;
        }
        LinkedHashSet<String> merged = new LinkedHashSet<>(extracted);
        merged.addAll(additional);
        return List.copyOf(merged);
    }
    private static List<String> mergeActionClasses(List<String> declared, List<String> additional) {
        if (additional == null || additional.isEmpty()) {
            return declared;
        }
        LinkedHashSet<String> merged = new LinkedHashSet<>(declared);
        merged.addAll(additional);
        return List.copyOf(merged);
    }
    public boolean hasCurrentAgentToolCall(String userId, String workspaceId, String sessionId,
                                           String runId, String toolCallId,
                                           String toolName) {
        return grantAuthorizationService != null
                && grantAuthorizationService.hasCurrentAgentToolCall(
                        userId, workspaceId, sessionId, runId, toolCallId, toolName);
    }
    public static class PolicyDecision {
        private final PolicyResult result;
        private final String reason;
        public enum PolicyResult { ALLOW, DENY, REQUIRE_APPROVAL }
        public PolicyDecision(PolicyResult result, String reason) {
            this.result = result;
            this.reason = reason;
        }
        public PolicyResult getResult() { return result; }
        public String getReason() { return reason; }
        public static PolicyDecision allow() {
            return new PolicyDecision(PolicyResult.ALLOW, "auto_allow");
        }
        public static PolicyDecision requireApproval(String reason) {
            return new PolicyDecision(PolicyResult.REQUIRE_APPROVAL, reason);
        }
        public static PolicyDecision deny(String reason) {
            return new PolicyDecision(PolicyResult.DENY, reason);
        }
    }
    private static final Set<String> AUTO_ALLOW_TOOLS = Set.of(
        "read_file", "read_file_range", "list_directory", "glob", "grep",
        "get_file_info", "watch_directory", "extract_pdf_text",
        "read_command_output", "list_background_processes",
        "get_background_process"
    );
    private static final Set<String> REQUIRE_APPROVAL_TOOLS = Set.of(
        "write_file", "edit_file", "delete_file",
        "delete_directory", "move_file", "copy_file", "mkdir",
        "execute_command", "start_background_process", "cancel_background_process",
        "apply_patch", "web_fetch"
    );
    static Set<String> autoAllowTools() {
        return AUTO_ALLOW_TOOLS;
    }
    static Set<String> requireApprovalTools() {
        return REQUIRE_APPROVAL_TOOLS;
    }
    private PolicyVerdict approvalVerdict(ToolFaceRegistry.Face face, PolicyContext context,
                                          String effectiveMode, PolicyLayer modeLayer,
                                          List<String> resources) {
        PolicyLayer source = context.askLayer();
        if (!context.askActionClasses().contains(face.actionClass())) {
            return PolicyVerdict.of(PolicyEffect.ALLOW, null, source, effectiveMode,
                    "action class not on the approval ask list");
        }
        if (LayeredPolicyResolver.MODE_AUTO.equals(effectiveMode)) {
            PolicyLayer bypassLayer = modeLayer == null ? PolicyLayer.BUILTIN : modeLayer;
            return PolicyVerdict.of(PolicyEffect.ASK, null, source, effectiveMode,
                    "action class on the approval ask list", resources)
                    .allowedByMode(LayeredPolicyResolver.MODE_AUTO + "@" + bypassLayer);
        }
        return PolicyVerdict.of(PolicyEffect.ASK, null, source, effectiveMode,
                "action class on the approval ask list", resources);
    }
    public String actionClassOf(String toolName, String userId, String workspaceId) {
        return faceOf(toolName, userId, workspaceId).actionClass();
    }
    public ToolFaceRegistry.Face faceOf(String toolName, String userId, String workspaceId) {
        return faceOf(loadContext(userId, workspaceId, null), toolName);
    }
    public ToolFaceRegistry.Face faceOf(PolicyContext context, String toolName) {
        ToolFaceRegistry registry = context.extraFaces().isEmpty()
                ? builtinRegistry
                : new ToolFaceRegistry(context.extraFaces());
        return registry.faceOf(toolName);
    }
    public PolicyVerdict evaluateVerdict(String toolName, String body, String sessionId, String mode,
                                         String userId, String workspaceId) {
        return evaluateVerdict(contextProvider.load(userId, workspaceId, sessionId),
                toolName, body, sessionId, mode, userId, workspaceId);
    }
    public PolicyVerdict evaluateVerdict(PolicyContext context, String toolName, String body,
                                         String sessionId, String mode) {
        return evaluateVerdict(context, toolName, body, sessionId, mode, null, null);
    }
    public PolicyContext loadContext(String userId, String workspaceId, String sessionId) {
        return contextProvider.load(userId, workspaceId, sessionId);
    }
    public PolicyVerdict evaluateVerdict(PolicyContext context, String toolName, String body,
                                         String sessionId, String mode, String userId, String workspaceId) {
        return evaluateVerdict(context, toolName, body, sessionId, mode, userId, workspaceId,
                List.of());
    }
    public PolicyVerdict evaluateVerdict(PolicyContext context, String toolName, String body,
                                         String sessionId, String mode, String userId,
                                         String workspaceId, List<String> additionalResources) {
        return evaluateVerdict(context, toolName, body, sessionId, mode, userId, workspaceId,
                additionalResources, null, null, null);
    }
    public PolicyVerdict evaluateVerdict(PolicyContext context, String toolName, String body,
                                         String sessionId, String mode, String userId,
                                         String workspaceId, List<String> additionalResources,
                                         String runId, String responderPrincipalId,
                                         String responderParticipantId) {
        if (toolName == null || toolName.isBlank()) {
            audit.record(sessionId, toolName, "policy_check", "deny_empty_tool");
            return PolicyVerdict.of(PolicyEffect.DENY, null, PolicyLayer.BUILTIN, mode, "tool name is required");
        }
        ToolFaceRegistry registry = context.extraFaces().isEmpty()
                ? builtinRegistry
                : new ToolFaceRegistry(context.extraFaces());
        ToolFaceRegistry.Face face = registry.faceOf(toolName);
        PolicyRequest request = new PolicyRequest(toolName, registry.actionClassesOf(toolName),
                mergeResources(
                        declarationResources(toolName, workspaceId, PolicyResourceExtractor.extract(body)),
                        additionalResources),
                face.shape(), userId, workspaceId, sessionId,
                responderPrincipalId, responderParticipantId);
        var hardDeny = hardGuard.check(request);
        if (hardDeny.isPresent()) {
            audit.record(sessionId, toolName, "policy_hard_deny", hardDeny.get().kind() + ":" + hardDeny.get().reason());
            return PolicyVerdict.of(PolicyEffect.DENY, null, PolicyLayer.BUILTIN, mode,
                    "hard guard: " + hardDeny.get().reason());
        }
        String effectiveMode = mode != null ? mode : context.mode();
        if (effectiveMode == null) {
            effectiveMode = LayeredPolicyResolver.MODE_MANUAL;
        }
        PolicyLayer modeLayer = mode != null ? PolicyLayer.BUILTIN
                : (context.modeLayer() == null ? PolicyLayer.BUILTIN : context.modeLayer());
        if (PolicyLayer.UNCLASSIFIED_ACTION.equals(face.actionClass())) {
            PolicyVerdict verdict = PolicyVerdict.of(PolicyEffect.ASK, null, PolicyLayer.BUILTIN,
                    effectiveMode, "unclassified tool requires explicit classification: " + toolName);
            audit.record(sessionId, toolName, "policy_check", "require_approval");
            audit.record(sessionId, toolName, "policy_verdict",
                    verdict.effect() + ":" + verdict.sourceLayer() + ":-");
            return verdict;
        }
        PolicyVerdict verdict = approvalVerdict(face, context, effectiveMode, modeLayer,
                request.resources());
        if (ToolFaceRegistry.isBrowserTool(toolName) && verdict.effect() != PolicyEffect.DENY) {
            verdict = PolicyVerdict.of(PolicyEffect.ASK, null, PolicyLayer.BUILTIN, effectiveMode,
                    "browser control always requires approval", request.resources());
        }
        if (verdict.effect() == PolicyEffect.ALLOW
                && ToolFaceRegistry.isMutationActionClass(face.actionClass())
                && ToolFaceRegistry.mutatesProtectedFile(request.resources())) {
            verdict = PolicyVerdict.of(PolicyEffect.ASK, null, PolicyLayer.BUILTIN, effectiveMode,
                    "protected file requires approval: " + ToolFaceRegistry.PROTECTED_WRITE_FILENAMES,
                    request.resources());
        }
        String legacyDetail = verdict.effect() == PolicyEffect.ALLOW ? "auto_allow" : "require_approval";
        audit.record(sessionId, toolName, "policy_check", legacyDetail);
        audit.record(sessionId, toolName, "policy_verdict",
                verdict.effect() + ":" + verdict.sourceLayer() + ":" + (verdict.matchedRule() == null ? "-" : verdict.matchedRule()));
        if (verdict.allowedBy() != null) {
            audit.record(sessionId, toolName, "policy_allowed_by_mode", verdict.allowedBy());
        }
        return verdict;
    }
}
