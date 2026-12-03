package com.cc01cc.p.xihe.cp.credentials;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.util.CredentialTokenFormat;
import com.cc01cc.p.xihe.cp.util.RunLeaseStatusPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;

/**
 * Substitutes run-scoped credential variables at the CP MCP {@code tools/call}
 * boundary.
 *
 * <p>Only a token that is present in the current run's non-redeemed lease map
 * and whose credential still has an exact {@code credential_use} decision is
 * replaced. Unknown, expired, cross-run or unauthorized tokens are left
 * unchanged; this is not an error path for the model.</p>
 */
@Component
public class CredentialTokenSubstitutionService {

    private static final Set<String> CONTROL_FIELDS = Set.of(
            "path", "file_path", "filepath", "url", "uri", "rootid", "root_id",
            "cwd", "method", "tool", "toolname", "expectedhash");

    private final CredentialLeaseService leases;
    private final PolicyEngine policy;
    private final RunLeaseStatusPort runs;
    private final AuditLogger audit;
    private final ObjectMapper objectMapper;
    private final EgressDlpPolicy dlp;
    private final EgressDlpPolicy.BindingResolver bindings;
    private final boolean dlpBindingLookupEnabled;

    @Autowired
    public CredentialTokenSubstitutionService(CredentialLeaseService leases,
            PolicyEngine policy,
            RunLeaseStatusPort runs,
            AuditLogger audit,
            ObjectMapper objectMapper,
            EgressDlpPolicy dlp,
            EgressDlpPolicy.BindingResolver bindings,
            @Value("${cp.egress.dlp.binding-lookup-enabled:true}") boolean dlpBindingLookupEnabled) {
        this.leases = leases;
        this.policy = policy;
        this.runs = runs;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.dlp = dlp == null ? EgressDlpPolicy.observeByDefault() : dlp;
        this.bindings = bindings == null ? EgressDlpPolicy.BindingResolver.EMPTY : bindings;
        this.dlpBindingLookupEnabled = dlpBindingLookupEnabled;
    }

    CredentialTokenSubstitutionService(CredentialLeaseService leases, PolicyEngine policy,
            RunLeaseStatusPort runs, AuditLogger audit, ObjectMapper objectMapper,
            EgressDlpPolicy dlp) {
        this(leases, policy, runs, audit, objectMapper, dlp,
                EgressDlpPolicy.BindingResolver.EMPTY, true);
    }

    /** Identity and correlation facts for one tool call. */
    public record Context(
            String userId,
            String runId,
            String principalId,
            String sessionId,
            String workspaceId,
            String toolCallId) {
    }

    /** The rewritten body plus non-secret audit counters. */
    public record Result(
            String body,
            boolean changed,
            int replacements,
            Map<String, Integer> fields) {
    }

    public Result substitute(String toolName, String body, Context context) {
        if (body == null || toolName == null || context == null
                || blank(context.runId()) || blank(context.principalId())
                || blank(context.sessionId()) || blank(context.workspaceId())
                || !CredentialTokenFormat.containsToken(body)) {
            return unchanged(body);
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (Exception e) {
            return unchanged(body);
        }
        if (root == null || !root.isObject()
                || !"tools/call".equals(root.path("method").asText())
                || !containsToken(root.path("params").path("arguments"))) {
            return unchanged(body);
        }
        if (!isActiveRun(context)) {
            return unchanged(body);
        }

        PolicyContext policyContext;
        try {
            policyContext = policy.loadContext(
                    context.userId(), context.workspaceId(), context.sessionId());
        } catch (Exception e) {
            return unchanged(body);
        }
        if (policyContext == null) {
            return unchanged(body);
        }

        JsonNode arguments = root.path("params").path("arguments");
        if (!arguments.isObject()) {
            return unchanged(body);
        }
        Work work = new Work(context, policyContext, toolName, (ObjectNode) arguments);
        substituteArguments(toolName, (ObjectNode) arguments, work);

        audit(work, toolName);
        if (work.dlpViolation != null && work.dlpViolation.blocked()) {
            throw new CpApiException(HttpStatus.FORBIDDEN,
                    "EGRESS_CREDENTIAL_TARGET_UNBOUND",
                    "Credential use is denied for an unbound or mismatched outbound target");
        }
        if (work.replacements == 0) {
            return unchanged(body);
        }
        return new Result(root.toString(), true, work.replacements,
                Map.copyOf(work.totalFields));
    }

    private void substituteArguments(String toolName, ObjectNode arguments, Work work) {
        switch (toolName) {
            case "write_file" -> substituteField(arguments, "content", "content", work);
            case "execute_command" -> {
                substituteField(arguments, "command", "command", work);
                substituteField(arguments, "args", "args", work);
            }
            case "edit_file" -> substituteField(arguments, "new_string", "new_string", work);
            case "apply_patch" -> substitutePatchHunks(arguments, work);
            default -> walk(arguments, null, null, work);
        }
    }

    private void substituteField(ObjectNode arguments, String field, String auditField, Work work) {
        if (arguments.has(field)) {
            arguments.set(field, walk(arguments.get(field), field, auditField, work));
        }
    }

    private void substitutePatchHunks(ObjectNode arguments, Work work) {
        JsonNode patches = arguments.get("patches");
        if (patches == null || !patches.isArray()) {
            return;
        }
        for (JsonNode patch : patches) {
            if (!patch.isObject()) {
                continue;
            }
            JsonNode hunks = patch.get("hunks");
            if (hunks == null || !hunks.isArray()) {
                continue;
            }
            for (JsonNode hunk : hunks) {
                if (hunk.isObject() && hunk.has("after")) {
                    ((ObjectNode) hunk).set("after",
                            walk(hunk.get("after"), "after", "after", work));
                }
            }
        }
    }

    private JsonNode walk(JsonNode node, String fieldName, String auditField, Work work) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isTextual()) {
            return replaceText(node, auditField == null ? fieldName : auditField, work);
        }
        if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                array.set(i, walk(array.get(i), fieldName,
                        auditField == null ? fieldName : auditField, work));
            }
            return array;
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String childName : names) {
                if (isControlField(childName)) {
                    continue;
                }
                String childAudit = auditField == null ? childName : auditField;
                object.set(childName, isHeaderMap(childName)
                        ? walkHeaderValues(object.get(childName), childAudit, work)
                        : walk(object.get(childName), childName, childAudit, work));
            }
        }
        return node;
    }

    private JsonNode walkHeaderValues(JsonNode node, String auditField, Work work) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                object.set(name, walkHeaderValues(object.get(name), auditField, work));
            }
            return object;
        }
        if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                array.set(i, walkHeaderValues(array.get(i), auditField, work));
            }
            return array;
        }
        if (node.isTextual()) {
            return replaceText(node, auditField, work);
        }
        return node;
    }

    private JsonNode replaceText(JsonNode node, String field, Work work) {
        String text = node.asText();
        Matcher matcher = CredentialTokenFormat.matcher(text);
        if (!matcher.find()) {
            return node;
        }
        matcher.reset();
        StringBuilder result = new StringBuilder(text.length());
        int offset = 0;
        while (matcher.find()) {
            result.append(text, offset, matcher.start());
            String token = matcher.group();
            Resolution resolution = work.resolution(token);
            if (resolution.resolved() == null) {
                result.append(token);
                if (resolution.reason() != null) {
                    work.denied.put(resolution.credentialId(), resolution.reason());
                }
            } else {
                result.append(resolution.resolved().secretValue());
                work.observeDlp(resolution.credentialId(), field);
                work.replacements++;
                String auditField = field == null || field.isBlank() ? "arguments" : field;
                work.totalFields.merge(auditField, 1, Integer::sum);
                work.byCredentialField
                        .computeIfAbsent(resolution.credentialId(), ignored -> new LinkedHashMap<>())
                        .merge(auditField, 1, Integer::sum);
            }
            offset = matcher.end();
        }
        result.append(text, offset, text.length());
        return TextNode.valueOf(result.toString());
    }

    private boolean isActiveRun(Context context) {
        if (runs == null) {
            return true;
        }
        try {
            RunLeaseStatusPort.RunLeaseStatus run =
                    runs.findRunStatus(UUID.fromString(context.runId())).orElse(null);
            return run != null
                    && runs.isActiveStatus(run.status())
                    && equals(run.sessionId(), context.sessionId())
                    && equals(run.workspaceId(), context.workspaceId())
                    && equals(run.userId(), context.userId());
        } catch (Exception e) {
            return false;
        }
    }

    private void audit(Work work, String toolName) {
        String toolCallId = work.context.toolCallId();
        for (Map.Entry<String, Map<String, Integer>> entry : work.byCredentialField.entrySet()) {
            for (Map.Entry<String, Integer> field : entry.getValue().entrySet()) {
                audit.record(work.context.sessionId(), toolName,
                        "credential_token_substituted",
                        "runId=" + value(work.context.runId())
                                + " toolCallId=" + value(toolCallId)
                                + " credentialId=" + entry.getKey()
                                + " field=" + field.getKey()
                                + " count=" + field.getValue()
                                + " result=replaced");
            }
        }
        for (Map.Entry<String, String> denied : work.denied.entrySet()) {
            audit.record(work.context.sessionId(), toolName,
                    "credential_token_substitution_denied",
                    "runId=" + value(work.context.runId())
                            + " toolCallId=" + value(toolCallId)
                            + " credentialId=" + denied.getKey()
                            + " result=denied reason=" + denied.getValue());
        }
        if (work.dlpAudit != null) {
            audit.record(work.context.sessionId(), toolName,
                    "egress_dlp_credential_target",
                    work.dlpAudit);
        }
    }

    private static String value(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean equals(String left, String right) {
        return left != null && left.equals(right);
    }

    private static boolean isControlField(String field) {
        return field != null && CONTROL_FIELDS.contains(field.toLowerCase(java.util.Locale.ROOT));
    }

    private static String dlpTargetHost(ObjectNode arguments) {
        if (arguments == null) {
            return "";
        }
        for (String field : List.of("url", "uri", "targetUrl", "target_url", "endpoint", "baseUrl")) {
            JsonNode value = arguments.get(field);
            if (value != null && value.isTextual()) {
                String host = EgressDlpPolicy.hostFromUrl(value.asText());
                if (!host.isBlank()) {
                    return host;
                }
            }
        }
        return "";
    }

    private static boolean isHeaderMap(String field) {
        return field != null && ("headers".equalsIgnoreCase(field) || "header".equalsIgnoreCase(field));
    }

    private static boolean containsToken(JsonNode node) {
        if (node == null || node.isNull()) {
            return false;
        }
        if (node.isTextual()) {
            return CredentialTokenFormat.containsToken(node.asText());
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                if (containsToken(child)) {
                    return true;
                }
            }
            return false;
        }
        if (node.isObject()) {
            boolean[] found = {false};
            node.fields().forEachRemaining(entry -> {
                if (!found[0]) {
                    found[0] = containsToken(entry.getValue());
                }
            });
            return found[0];
        }
        return false;
    }

    private static Result unchanged(String body) {
        return new Result(body, false, 0, Map.of());
    }

    private final class Work {
        private final Context context;
        private final PolicyContext policyContext;
        private final String toolName;
        private final ObjectNode arguments;
        private final Map<String, Resolution> resolutions = new LinkedHashMap<>();
        private final Map<String, Integer> totalFields = new LinkedHashMap<>();
        private final Map<String, Map<String, Integer>> byCredentialField =
                new LinkedHashMap<>();
        private final Map<String, String> denied = new LinkedHashMap<>();
        private EgressDlpPolicy.Decision dlpViolation;
        private String dlpAudit;
        private int replacements;

        private Work(Context context, PolicyContext policyContext,
                String toolName, ObjectNode arguments) {
            this.context = context;
            this.policyContext = policyContext;
            this.toolName = toolName;
            this.arguments = arguments;
        }

        private Resolution resolution(String token) {
            return resolutions.computeIfAbsent(token, this::resolve);
        }

        private Resolution resolve(String token) {
            var resolved = leases.resolveVariableToken(token, context.principalId(),
                    context.sessionId(), context.runId(), context.workspaceId());
            if (resolved.isEmpty()) {
                return new Resolution(null, null, null);
            }
            CredentialLeaseService.ResolvedVariable value = resolved.get();
            boolean allowed;
            try {
                allowed = policy.allowsResourceForRun(
                        policyContext,
                        ToolFaceRegistry.ACTION_CREDENTIAL_USE,
                        ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX + value.credentialId(),
                        context.sessionId(), context.userId(), context.workspaceId(),
                        context.runId(), context.principalId());
            } catch (Exception e) {
                allowed = false;
            }
            if (!allowed) {
                return new Resolution(null, value.credentialId(), "credential_use_denied");
            }
            return new Resolution(value, value.credentialId(), null);
        }

        private void observeDlp(String credentialId, String field) {
            if (dlpAudit != null || credentialId == null) {
                return;
            }
            String target = dlpTargetHost(arguments);
            if (target.isBlank()) {
                return;
            }
            EgressDlpPolicy.BindingFacts facts = dlpBindingLookupEnabled
                    ? bindings.find(credentialId).orElse(null) : null;
            EgressDlpPolicy.Decision decision =
                    dlp.evaluate(target, facts, credentialId, toolName);
            String auditDetail = "runId=" + value(context.runId())
                    + " toolCallId=" + value(context.toolCallId())
                    + " credentialId=" + credentialId
                    + " field=" + value(field)
                    + " targetHost=" + value(decision.targetHost())
                    + " bound=" + decision.credentialTargetBound()
                    + " reason=" + decision.reason()
                    + " mode=" + decision.mode().name().toLowerCase(java.util.Locale.ROOT)
                    + " outcome=" + decision.outcome().name().toLowerCase(java.util.Locale.ROOT);
            if (decision.blocked()) {
                dlpViolation = decision;
            }
            dlpAudit = auditDetail;
        }
    }

    private record Resolution(
            CredentialLeaseService.ResolvedVariable resolved,
            String credentialId,
            String reason) {
    }
}
