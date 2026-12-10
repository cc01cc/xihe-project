package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.policy.ContextPolicyValidator;
import com.cc01cc.p.xihe.cp.policy.DelegationPolicyValidator;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.trigger.TriggerDeliveryStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * PrincipalSettingsSupport — split out of {@link AgentPrincipalService} (task-1266 第 1 波).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
public class PrincipalSettingsSupport {
    private final AgentPrincipalService s;

    PrincipalSettingsSupport(AgentPrincipalService s) {
        this.s = s;
    }

    public JsonNode updatePrincipalHooks(String actorUserId, UUID principalId, JsonNode hooks) {
        return applyPrincipalSettings(actorUserId, principalId,
                new AgentPrincipalService.PrincipalSettingsPatch(hooks, true, null, false, null, false)).hooks();
    }

    public AgentPrincipalService.PrincipalSettings applyPrincipalSettings(String actorUserId, UUID principalId,
                                                    AgentPrincipalService.PrincipalSettingsPatch patch) {
        return applySettings(actorUserId, principalId, patch);
    }

    AgentPrincipalService.PrincipalSettings applySettings(String actorUserId, UUID principalId,
                                            AgentPrincipalService.PrincipalSettingsPatch patch) {
        UUID actorId = s.lifecycle.parseUuid(actorUserId, "INVALID_ACTOR");
        s.lifecycle.requireUser(actorId);
        // Validate before the lookup: a malformed document must never need a row to be rejected
        // (the pre-0629 contract asserted by AgentPrincipalHooksServiceTest). D-196 keeps that order:
        // body shape is a 400 regardless of context, so this stays ahead of the scope-aware 409.
        JsonNode checkedHooks = patch.hooksPresent()
                ? HookAdvisorRegistry.validateSubscriptions(patch.hooks()) : null;
        JsonNode checkedPolicy = patch.contextPolicyPresent()
                ? ContextPolicyValidator.validate(patch.contextPolicy()) : null;
        JsonNode checkedDelegation = patch.delegationPolicyPresent()
                ? DelegationPolicyValidator.validate(patch.delegationPolicy()) : null;
        // task-974 / R35: the persona is a plain string (or an explicit null clear); the wire edge
        // already refused non-strings, and a bounded length keeps an unbounded blob off the jsonb.
        String checkedSystemPrompt = patch.systemPromptPresent()
                ? normalizeSystemPrompt(patch.systemPrompt()) : null;
        // task-413: the allow-list shape is a body-shape rule, so it is validated here (before the
        // lookup) exactly like the documents. The both-or-neither rule needs the STORED halves, so it
        // runs after the lookup on the merged pair — one rule function, no second copy.
        boolean modelIntentPresent = patch.defaultModelProviderPresent()
                || patch.defaultModelNamePresent() || patch.allowedModelsPresent();
        JsonNode checkedAllowedModels = patch.allowedModelsPresent()
                ? s.creation.normalizeModelIntent(null, null, patch.allowedModels()) : null;
        AgentPrincipal principal = s.agentPrincipalRepository.findById(principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
        if (patch.hooksPresent()) {
            requireMutableHooks(principal);
        }
        if (patch.contextPolicyPresent()) {
            requireMutableContextPolicy(principal);
        }
        if (patch.delegationPolicyPresent()) {
            requireMutableDelegationPolicy(principal);
        }
        if (modelIntentPresent) {
            requireMutableModelIntent(principal);
        }
        if (patch.systemPromptPresent()) {
            requireMutableSystemPrompt(principal);
        }
        if (patch.acceptsDelegation() != null) {
            requireMutableDelegationConsent(principal);
        }
        s.lifecycle.requireLifecycleAuthority(actorId, principal);
        if (patch.hooksPresent()) {
            principal.setHooks(checkedHooks);
        }
        if (patch.contextPolicyPresent()) {
            principal.setContextPolicy(checkedPolicy);
        }
        if (patch.delegationPolicyPresent()) {
            principal.setDelegationPolicy(checkedDelegation);
        }
        if (modelIntentPresent) {
            // Merge-then-validate: a present key replaces, an absent key keeps the stored half, an
            // explicit null clears. Only the pair rule is re-checked here (the allow-list was already
            // shape-checked above), so "change just the model name" is legal while clearing one half
            // alone is the same 400 INVALID_AGENT_PRINCIPAL create answers.
            String mergedProvider = patch.defaultModelProviderPresent()
                    ? patch.defaultModelProvider() : principal.getDefaultModelProvider();
            String mergedModel = patch.defaultModelNamePresent()
                    ? patch.defaultModelName() : principal.getDefaultModelName();
            if (patch.defaultModelProviderPresent() || patch.defaultModelNamePresent()) {
                s.creation.normalizeModelIntent(mergedProvider, mergedModel, null);
            }
            if (patch.defaultModelProviderPresent()) {
                principal.setDefaultModelProvider(blankToNull(mergedProvider));
            }
            if (patch.defaultModelNamePresent()) {
                principal.setDefaultModelName(blankToNull(mergedModel));
            }
            if (patch.allowedModelsPresent()) {
                principal.setAllowedModels(checkedAllowedModels);
            }
        }
        if (patch.systemPromptPresent()) {
            // Only ONE snapshot key changes; every other key (templateId, permissions, hooks…)
            // survives byte-for-byte because the document is copied, not rebuilt.
            principal.setTemplateSnapshot(
                    snapshotWithSystemPrompt(principal.getTemplateSnapshot(), checkedSystemPrompt));
        }
        if (patch.acceptsDelegation() != null) {
            principal.setAcceptsDelegation(patch.acceptsDelegation());
        }
        s.agentPrincipalRepository.saveAndFlush(principal);
        if (patch.hooksPresent()) {
            s.requestAdviceProjection(principalId);
            ObjectNode detail = s.objectMapper.createObjectNode();
            detail.put("hooks", checkedHooks == null ? "null" : checkedHooks.toString());
            s.auditLogger.recordDurableChange(actorId.toString(), null,
                    "agent_principal_hooks_updated", "agent_principal", principalId.toString(),
                    detail.toString());
        }
        if (patch.contextPolicyPresent()) {
            ObjectNode detail = s.objectMapper.createObjectNode();
            detail.put("contextPolicy", checkedPolicy == null ? "null" : checkedPolicy.toString());
            s.auditLogger.recordDurableChange(actorId.toString(), null,
                    "agent_principal_context_policy_updated", "agent_principal", principalId.toString(),
                    detail.toString());
        }
        if (patch.delegationPolicyPresent()) {
            ObjectNode detail = s.objectMapper.createObjectNode();
            detail.put("delegationPolicy", checkedDelegation == null ? "null" : checkedDelegation.toString());
            s.auditLogger.recordDurableChange(actorId.toString(), null,
                    "agent_principal_delegation_policy_updated", "agent_principal", principalId.toString(),
                    detail.toString());
        }
        if (modelIntentPresent) {
            ObjectNode detail = s.objectMapper.createObjectNode();
            detail.put("defaultModelProvider", principal.getDefaultModelProvider());
            detail.put("defaultModelName", principal.getDefaultModelName());
            detail.put("allowedModels", principal.getAllowedModels() == null
                    ? "null" : principal.getAllowedModels().toString());
            s.auditLogger.recordDurableChange(actorId.toString(), null,
                    "agent_principal_model_intent_updated", "agent_principal", principalId.toString(),
                    detail.toString());
        }
        if (patch.systemPromptPresent()) {
            ObjectNode detail = s.objectMapper.createObjectNode();
            // Audit carries the size and a hash, never the body: the persona may hold sensitive
            // operator copy and the audit log is a different read surface.
            detail.put("systemPromptLength",
                    checkedSystemPrompt == null ? 0 : checkedSystemPrompt.length());
            detail.put("systemPromptSha256", sha256Of(checkedSystemPrompt));
            detail.put("systemPromptCleared", checkedSystemPrompt == null);
            s.auditLogger.recordDurableChange(actorId.toString(), null,
                    "agent_principal_system_prompt_updated", "agent_principal", principalId.toString(),
                    detail.toString());
        }
        if (patch.acceptsDelegation() != null) {
            ObjectNode detail = s.objectMapper.createObjectNode();
            detail.put("acceptsDelegation", principal.isAcceptsDelegation());
            s.auditLogger.recordDurableChange(actorId.toString(), null,
                    "agent_principal_delegation_consent_updated", "agent_principal",
                    principalId.toString(), detail.toString());
        }
        return new AgentPrincipalService.PrincipalSettings(principal.getHooks(), principal.getContextPolicy(),
                principal.getDelegationPolicy(), principal.getDefaultModelProvider(),
                principal.getDefaultModelName(), principal.getAllowedModels(),
                s.lifecycle.optionalText(principal.getTemplateSnapshot(), "systemPrompt"),
                principal.isAcceptsDelegation());
    }

    static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    static String normalizeSystemPrompt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.length() > AgentPrincipalService.SYSTEM_PROMPT_MAX_LENGTH) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_AGENT_PRINCIPAL",
                    "systemPrompt must be at most " + AgentPrincipalService.SYSTEM_PROMPT_MAX_LENGTH + " characters");
        }
        return value;
    }

    ObjectNode snapshotWithSystemPrompt(JsonNode snapshot, String systemPrompt) {
        ObjectNode updated = snapshot != null && snapshot.isObject()
                ? ((ObjectNode) snapshot).deepCopy() : s.objectMapper.createObjectNode();
        if (systemPrompt == null) {
            updated.putNull("systemPrompt");
        } else {
            updated.put("systemPrompt", systemPrompt);
        }
        return updated;
    }

    void requireMutableSystemPrompt(AgentPrincipal principal) {
        if (AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "GUARD_SYSTEM_PROMPT_IMMUTABLE",
                    "A preset guard's persona is fixed; it comes from the template, not the API");
        }
    }

    static String sha256Of(String value) {
        if (value == null) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte part : digest) {
                hex.append(Character.forDigit((part >> 4) & 0xF, 16));
                hex.append(Character.forDigit(part & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is a required JVM algorithm", e);
        }
    }

    void requireMutableHooks(AgentPrincipal principal) {
        if (AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "GUARD_HOOKS_IMMUTABLE",
                    "A preset guard's hook subscriptions are fixed; they come from the template, not the API");
        }
    }

    void requireMutableContextPolicy(AgentPrincipal principal) {
        if (AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "GUARD_CONTEXT_POLICY_IMMUTABLE",
                    "A preset guard's memory policy is fixed; a guard is a system asset, "
                            + "so its context policy is not a user setting");
        }
    }

    void requireMutableDelegationPolicy(AgentPrincipal principal) {
        if (AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "GUARD_DELEGATION_POLICY_IMMUTABLE",
                    "A preset guard's delegation budget is fixed; a guard is a system asset, "
                            + "so its delegation policy is not a user setting");
        }
    }

    public JsonNode readDelegationPolicy(String principalIdValue) {
        return s.agentPrincipalRepository.findById(s.lifecycle.parseUuid(principalIdValue, "INVALID_AGENT_PRINCIPAL"))
                .map(AgentPrincipal::getDelegationPolicy)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
    }

    public String readPrincipalName(String principalIdValue) {
        return s.agentPrincipalRepository.findById(s.lifecycle.parseUuid(principalIdValue, "INVALID_AGENT_PRINCIPAL"))
                .map(AgentPrincipal::getName)
                .orElse(null);
    }

    void requireMutableModelIntent(AgentPrincipal principal) {
        if (AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "GUARD_MODEL_INTENT_IMMUTABLE",
                    "A preset guard's model intent is fixed; a guard is a system asset, "
                            + "so its judge model is not a user setting");
        }
    }

    /** task-1889: preset guards are system assets; their target-side consent is not user-editable. */
    void requireMutableDelegationConsent(AgentPrincipal principal) {
        if (AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "GUARD_DELEGATION_CONSENT_IMMUTABLE",
                    "A preset guard's target-side consent is fixed; a guard is a system asset");
        }
    }

    void requireMutableCap(AgentPrincipal principal) {
        if (com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin())) {
            throw new CpApiException(org.springframework.http.HttpStatus.FORBIDDEN, "GUARD_CAP_IMMUTABLE",
                    "A preset guard's capability is fixed; it cannot be narrowed or widened through a binding");
        }
    }

    /** Idempotent projection from hook declarations to durable advice subscriptions. */
    @Component
    public static class AdviceProjection {

        private final JdbcTemplate jdbc;
        private final AgentPrincipalRepository principals;
        private final WorkspaceAgentRepository bindings;
        private final TriggerDeliveryStore deliveries;
        private final ObjectMapper mapper;

        public AdviceProjection(JdbcTemplate jdbc, AgentPrincipalRepository principals,
                                WorkspaceAgentRepository bindings,
                                TriggerDeliveryStore deliveries, ObjectMapper mapper) {
            this.jdbc = jdbc;
            this.principals = principals;
            this.bindings = bindings;
            this.deliveries = deliveries;
            this.mapper = mapper;
        }

        @EventListener
        public void on(AgentPrincipalService.AdviceProjectionRequested event) {
            reconcile(event.principalId());
        }

        /** Visible for migration repair and targeted tests. */
        public void reconcile(UUID principalId) {
            AgentPrincipal principal = principals.findById(principalId).orElse(null);
            Set<UUID> workspaces = new HashSet<>();
            if (principal != null && principal.getDisabledAt() == null) {
                for (WorkspaceAgent binding : bindings.findByIdPrincipalId(principalId)) {
                    workspaces.add(binding.getId().getWorkspaceId());
                }
            }
            java.util.Map<String, java.util.Map<String, Boolean>> eventsByKind = principal == null
                    || principal.getDisabledAt() != null
                    ? java.util.Map.of() : advisorEvents(principal.getHooks());
            List<ExistingAdvice> existing = jdbc.query("""
                    SELECT id, workspace_id, event_type, enabled,
                           COALESCE(action_spec ->> 'advisorKind', '') AS advisor_kind
                    FROM trigger_subscriptions
                    WHERE owner_principal_kind = 'agent'
                      AND owner_principal_id = ?
                      AND handler_kind = 'advice'
                      AND action_kind = 'advise'
                    """, (rs, rowNum) -> new ExistingAdvice(
                    rs.getObject("id", UUID.class),
                    rs.getObject("workspace_id", UUID.class),
                    rs.getString("event_type"),
                    rs.getBoolean("enabled"),
                    rs.getString("advisor_kind")), principalId);
            Set<String> found = new HashSet<>();
            for (ExistingAdvice row : existing) {
                String key = row.workspaceId() + "\u0000" + row.eventType() + "\u0000"
                        + row.advisorKind();
                boolean desired = workspaces.contains(row.workspaceId())
                        && eventsByKind.getOrDefault(row.advisorKind(), java.util.Map.of())
                                .containsKey(row.eventType());
                if (desired) {
                    found.add(key);
                    // task-1912/1924: the declaration's own `enabled` decides. Absent means the
                    // historical approval auto-enable, and every assembled guard event stays
                    // disabled until the operator sets `enabled: true` on the advisor entry.
                    boolean enabled = eventsByKind.getOrDefault(row.advisorKind(), java.util.Map.of())
                            .getOrDefault(row.eventType(), Boolean.FALSE);
                    if (enabled != row.enabled()) {
                        jdbc.update("""
                                UPDATE trigger_subscriptions
                                SET enabled = ?,
                                    enabled_since = CASE WHEN ? THEN CURRENT_TIMESTAMP
                                                         ELSE enabled_since END,
                                    revision = revision + 1,
                                    updated_at = CURRENT_TIMESTAMP
                                WHERE id = ?
                                """, enabled, enabled, row.id());
                        if (!enabled) {
                            deliveries.cancelPendingForSubscription(row.id(),
                                    "advice_hook_disabled");
                        }
                    }
                } else if (row.enabled()) {
                    jdbc.update("""
                            UPDATE trigger_subscriptions
                            SET enabled = FALSE,
                                revision = revision + 1,
                                updated_at = CURRENT_TIMESTAMP
                            WHERE id = ?
                            """, row.id());
                    deliveries.cancelPendingForSubscription(row.id(), "advice_hook_removed");
                }
            }
            for (UUID workspaceId : workspaces) {
                for (java.util.Map.Entry<String, java.util.Map<String, Boolean>> entry
                        : eventsByKind.entrySet()) {
                    for (java.util.Map.Entry<String, Boolean> event : entry.getValue().entrySet()) {
                        String eventType = event.getKey();
                        String key = workspaceId + "\u0000" + eventType + "\u0000" + entry.getKey();
                        if (!found.contains(key)) {
                            insert(workspaceId, principalId, entry.getKey(), eventType,
                                    event.getValue());
                        }
                    }
                }
            }
        }

        private void insert(UUID workspaceId, UUID principalId, String kind, String eventType,
                            boolean enabled) {
            ObjectNode actionSpec = mapper.createObjectNode();
            actionSpec.put("advisorKind", kind);
            jdbc.update("""
                    INSERT INTO trigger_subscriptions (
                        id, workspace_id, owner_principal_kind, owner_principal_id, event_type,
                        filter_json, handler_kind, action_kind, action_spec, enabled, enabled_since,
                        revision, created_by_principal_kind, created_by_principal_id
                    ) VALUES (?, ?, 'agent', ?, ?, '{}'::jsonb, 'advice',
                              'advise', ?::jsonb,
                              ?,
                              CURRENT_TIMESTAMP, 0, 'agent', ?)
                    ON CONFLICT DO NOTHING
                    """, UUID.randomUUID(), workspaceId, principalId, eventType,
                    actionSpec.toString(), enabled, principalId);
        }

        private static java.util.Map<String, java.util.Map<String, Boolean>> advisorEvents(
                JsonNode hooks) {
            if (hooks == null || !hooks.isObject()) {
                return java.util.Map.of();
            }
            java.util.Map<String, java.util.Map<String, Boolean>> byKind =
                    new java.util.LinkedHashMap<>();
            for (JsonNode advisor : hooks.path("advisors")) {
                String kind = advisor.path("kind").asText("").trim();
                if (kind.isEmpty()) {
                    continue;
                }
                java.util.Map<String, Boolean> events = new java.util.LinkedHashMap<>();
                for (JsonNode action : advisor.path("on")) {
                    String eventType = action.asText("");
                    if (HookAdvisorRegistry.ALLOWED_ACTION_CLASSES.contains(eventType)) {
                        events.put(eventType,
                                HookAdvisorRegistry.isEnabled(advisor, eventType));
                    }
                }
                if (!events.isEmpty()) {
                    byKind.put(kind, java.util.Map.copyOf(events));
                }
            }
            return java.util.Map.copyOf(byKind);
        }

        private record ExistingAdvice(UUID id, UUID workspaceId, String eventType, boolean enabled,
                                      String advisorKind) {
        }
    }
}
