package com.cc01cc.p.xihe.cp.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;

/**
 * Write-path validation cluster formerly embedded in {@link ConfigService}.
 *
 * <p>Validation is pure with respect to the config tables except for the explicit reads passed
 * in by the caller (context-template defaults) and the provider-connection readiness checks.</p>
 */
@Component
public class ConfigValidator {

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EmbeddingProfileService embeddingProfiles;

    @Autowired
    private ProviderCatalogService providerCatalog;

    @Autowired
    private ProviderConnectionService providerConnectionService;

    @Autowired
    private LlmProfileCodec llmProfiles;

    @Value("${cp.llm.profile-legacy-connection-fallback:false}")
    private boolean legacyConnectionFallback;

    /**
     * PLAN-0485 round-4 item 1: the embedding domain only carries the whole
     * profile unit. A PUT must replace that layer's profile atomically — an
     * empty map clears it to inherit, anything else must be exactly the
     * complete three-field profile (no partial key writes/merges).
     */
    public void validateEmbeddingLayer(String layer, Map<String, String> entries) {
        if (entries.isEmpty()) {
            return;
        }
        Set<String> keys = entries.keySet();
        if (keys.size() != 1 || !keys.contains("profile")) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST", "Embedding config accepts only the whole profile unit");
        }
        String value = entries.get("profile");
        if (value == null || value.isBlank()) {
            return;
        }
        embeddingProfiles.parseProfile(value);
    }

    public void validateContextTemplateUpdate(String layer, Map<String, String> proposedEntries,
                                              String currentTemplates) {
        JsonNode proposedTemplates = parseJsonValue(proposedEntries.get("templates"), "templates");
        JsonNode oldTemplates = parseJsonValue(currentTemplates, "templates");
        if (!proposedTemplates.isArray() || !oldTemplates.isArray()) {
            throw new IllegalArgumentException("context-templates.templates must be an array");
        }

        Map<String, JsonNode> oldRevisions = templateRevisions(oldTemplates);
        Map<String, JsonNode> newRevisions = templateRevisions(proposedTemplates);
        Map<String, Integer> oldLatest = templateLatestVersions(oldTemplates);
        Map<String, Integer> newLatest = templateLatestVersions(proposedTemplates);
        for (Map.Entry<String, JsonNode> old : oldRevisions.entrySet()) {
            if (!old.getValue().equals(newRevisions.get(old.getKey()))) {
                throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                        "CONTEXT_TEMPLATE_REVISION_IMMUTABLE",
                        "Existing context template revisions cannot be changed or deleted");
            }
        }
        for (Map.Entry<String, Integer> latest : newLatest.entrySet()) {
            int previous = oldLatest.getOrDefault(latest.getKey(), 0);
            if (latest.getValue() > previous && latest.getValue() != previous + 1) {
                throw new IllegalArgumentException("A context template update must append exactly the next version");
            }
        }
        validateTemplateDefaults(layer, proposedEntries, proposedTemplates);
    }

    private void validateTemplateDefaults(String layer, Map<String, String> entries, JsonNode templates) {
        if ("workspace".equals(layer)
                && (entries.containsKey("defaultTemplate") || entries.containsKey("userDefault")
                || (entries.containsKey("providerModelDefaults")
                && !parseJsonValue(entries.get("providerModelDefaults"), "providerModelDefaults").isEmpty()))) {
            throw new IllegalArgumentException("Workspace context templates cannot define defaults in v1");
        }
        if ("user".equals(layer) && entries.containsKey("defaultTemplate")) {
            throw new IllegalArgumentException("defaultTemplate is reserved for the instance layer");
        }
        if ("instance".equals(layer)
                && (entries.containsKey("userDefault") || entries.containsKey("providerModelDefaults"))) {
            throw new IllegalArgumentException("Instance context templates may define only defaultTemplate");
        }
        if (entries.containsKey("userDefault")) {
            JsonNode ref = parseJsonValue(entries.get("userDefault"), "userDefault");
            if (!"user".equals(ref.path("layer").asText())) {
                throw new IllegalArgumentException("userDefault must reference a user-layer template");
            }
            requireTemplateReference(templates, ref);
        }
        if (entries.containsKey("defaultTemplate")) {
            JsonNode ref = parseJsonValue(entries.get("defaultTemplate"), "defaultTemplate");
            if (!"instance".equals(ref.path("layer").asText())) {
                throw new IllegalArgumentException("defaultTemplate must reference an instance-layer template");
            }
            requireTemplateReference(templates, ref);
        }
        if (entries.containsKey("providerModelDefaults")) {
            JsonNode defaults = parseJsonValue(entries.get("providerModelDefaults"), "providerModelDefaults");
            Set<String> providerModels = new HashSet<>();
            for (JsonNode item : defaults) {
                String pair = item.path("provider").asText().toLowerCase(Locale.ROOT)
                        + "\u0000" + item.path("model").asText().toLowerCase(Locale.ROOT);
                if (!providerModels.add(pair)) {
                    throw new IllegalArgumentException("Duplicate provider/model context template default");
                }
                JsonNode ref = objectMapper.createObjectNode()
                        .put("templateId", item.path("templateId").asText())
                        .put("version", item.path("version").asInt());
                requireTemplateReference(templates, ref);
            }
        }
    }

    private void requireTemplateReference(JsonNode templates, JsonNode ref) {
        String id = ref.path("templateId").asText();
        int version = ref.path("version").asInt();
        for (JsonNode template : templates) {
            if (id.equalsIgnoreCase(template.path("id").asText())
                    && version == template.path("version").asInt()) {
                return;
            }
        }
        throw new IllegalArgumentException("Context template default references a missing revision");
    }

    private JsonNode parseJsonValue(String value, String key) {
        if (value == null) {
            return objectMapper.createArrayNode();
        }
        try {
            return objectMapper.readTree(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("context-templates." + key + " must be valid JSON", e);
        }
    }

    private Map<String, JsonNode> templateRevisions(JsonNode templates) {
        Map<String, JsonNode> result = new HashMap<>();
        for (JsonNode template : templates) {
            String id = template.path("id").asText().toLowerCase(Locale.ROOT);
            int version = template.path("version").asInt();
            if (result.putIfAbsent(id + ":" + version, template) != null) {
                throw new IllegalArgumentException("Duplicate context template id/version");
            }
        }
        return result;
    }

    private Map<String, Integer> templateLatestVersions(JsonNode templates) {
        Map<String, Integer> result = new HashMap<>();
        for (JsonNode template : templates) {
            result.merge(template.path("id").asText().toLowerCase(Locale.ROOT),
                    template.path("version").asInt(), Math::max);
        }
        return result;
    }

    /**
     * Returns the message that must become a {@link ConfigService.ConfigAccessException}, or
     * {@code null}. Workspace-default and unknown-layer violations keep throwing their original
     * exception types directly.
     */
    public String validateLayerScope(String layer, String domain, Map<String, String> entries,
                                     UUID userId, UUID workspaceId) {
        switch (layer) {
            case "instance" -> {
                // ADMIN-only; enforced by the controller.
                // PLAN-0364 决策 #9（supersede PLAN-0337 选项①）：取消 instance 层的
                // workspace-only 拒绝——approval-policy 在 instance 层可写默认，审计来源层
                // 由 DbPolicyContextProvider 按 effective(...).source 回填。
                return null;
            }
            case "user", "workspace" -> {
                // PLAN-0343 decision #11 / DEV-017 §2: the layer×domain gate reads the declaration
                // table (ConfigPolicy delegates to ConfigKeyRegistry). Key-level violations keep
                // their dedicated 400 validators (imageProfile, provider profile, template schema)
                // so the contracted status codes do not drift into a generic 403.
                if (ConfigPolicy.isInstanceOnlyDomain(domain)) {
                    return "Domain is instance-only and cannot be written at layer " + layer + ": " + domain;
                }
                if ("user".equals(layer)) {
                    if (userId == null) {
                        return "User scope requires a user_id";
                    }
                    if (!ConfigPolicy.isUserWritableDomain(domain)) {
                        return "Domain is not writable at the user layer: " + domain;
                    }
                } else {
                    if (workspaceId == null) {
                        return "Workspace scope requires a workspace_id";
                    }
                    if (!ConfigPolicy.isWorkspaceWritableDomain(domain)
                            && !ConfigPolicy.allowsTemplateOnlyWrite(layer, domain, entries)) {
                        return "Domain is not writable at the workspace layer: " + domain;
                    }
                }
                return null;
            }
            case "workspace-default" -> {
                // D-928 / PLAN-0766 (task-183) + T2.4: exactly the four WORKSPACE_WRITABLE ∩
                // UI_DOMAINS behavior domains, with its own 400 code (task-158 contract)
                // instead of the generic 403 mapping; context-templates is excluded
                // (service-only, no generic read face).
                if (!ConfigPolicy.isWorkspaceDefaultWritableDomain(domain)
                        && !ConfigPolicy.allowsTemplateOnlyWrite(layer, domain, entries)) {
                    throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                            "DOMAIN_NOT_WORKSPACE_WRITABLE",
                            "Domain is not writable at the workspace-default layer: " + domain);
                }
                return null;
            }
            default -> throw new IllegalArgumentException("Unknown config layer: " + layer);
        }
    }

    public String validateInstructionsScope(String layer, String domain, Map<String, String> entries) {
        Set<String> instanceOnly = ConfigKeyRegistry.current().instanceOnlyKeys(domain);
        if (instanceOnly.isEmpty() || "instance".equals(layer)) {
            return null;
        }
        for (String key : instanceOnly) {
            if (entries.containsKey(key)) {
                return "Key is instance-only and cannot be written at layer " + layer + ": " + key;
            }
        }
        return null;
    }

    public void rejectProviderSecrets(String domain, Map<String, String> entries,
                                      Function<String, RuntimeException> ownershipFailure) {
        boolean containsSecret = entries.keySet().stream().anyMatch(ConfigPolicy::isProviderSecretKey);
        if (containsSecret) {
            throw ownershipFailure.apply(
                "Provider credentials are stored in provider_connections, not in config layers");
        }
    }

    /**
     * PLAN-0504: the model-config default identity is one whole profile unit
     * (decision #2/#4 — legacy provider/base-URL keys are retired, no compat
     * reads). A present profile must parse completely; its providerId must be
     * in the CP provider catalog (PLAN-0503 single-source accept set) and
     * user/workspace layers additionally require a ready connection visible at
     * that layer (decision #11: instance writes skip the connection check —
     * the consumer scope resolves the connection at run time).
     */
    public List<String> validateProviderProfile(String layer, Map<String, String> entries,
                                                UUID userId, UUID workspaceId) {
        List<String> errors = new ArrayList<>();
        String raw = entries.get("profile");
        if (raw != null && !raw.isBlank()) {
            LlmProfileCodec.LlmProfile profile = llmProfiles.parse(raw);
            if (profile != null) {
                Set<String> supported = providerCatalog.providerIds();
                if (!supported.contains(profile.providerId())) {
                    errors.add("profile.providerId is unsupported: " + profile.providerId());
                } else if (requiresReadyConnection(layer)
                        && !hasReadyProfileConnection(profile, layer, userId, workspaceId)) {
                    // PLAN-0307 T2.24 (review P1-5): provider readiness is grounded
                    // in provider_connections, not config keys (decision #21/#37).
                    errors.add("No ready provider connection for profile: "
                        + profile.providerId() + "/" + profile.connectionKey());
                }
            }
        }
        String imageRaw = entries.get("imageProfile");
        if (imageRaw != null && !imageRaw.isBlank()) {
            // PLAN-0523 decision #7/#14: imageProfile is the instance-layer global
            // default; user/workspace writes are rejected. Like the instance-layer
            // profile (decision #11), connection readiness is resolved at run time.
            if (requiresReadyConnection(layer)) {
                errors.add("imageProfile is instance-layer only");
            } else {
                LlmProfileCodec.LlmProfile imageProfile = llmProfiles.parseUnit(imageRaw, "imageProfile");
                if (imageProfile != null
                        && !providerCatalog.providerIds().contains(imageProfile.providerId())) {
                    errors.add("imageProfile.providerId is unsupported: " + imageProfile.providerId());
                }
            }
        }
        return errors;
    }

    private static boolean requiresReadyConnection(String layer) {
        return "user".equals(layer) || "workspace".equals(layer) || "workspace-default".equals(layer);
    }

    /**
     * PLAN-0552: strict mode resolves the ready connection only inside the
     * profile's own layer owner. Workspace profiles never borrow user
     * connections, user profiles never borrow workspace connections, and
     * instance profiles are validated at run time (no layer connection).
     * The transition switch restores the legacy workspace->user fallback.
     */
    private boolean hasReadyProfileConnection(LlmProfileCodec.LlmProfile profile, String layer,
                                              UUID userId, UUID workspaceId) {
        if (legacyConnectionFallback) {
            return legacyReadyProfileConnection(profile, userId, workspaceId);
        }
        // D-922 / task-152: the layer's own connection first, INSTANCE only as the last fallback.
        if ("workspace".equals(layer)) {
            return workspaceId != null && providerConnectionService.findReadyForProfileScope(
                    "workspace", userId == null ? null : userId.toString(), workspaceId.toString(),
                    profile.providerId(), profile.connectionKey()).isPresent();
        }
        // PLAN-0766: a workspace-default profile resolves like a workspace profile (owner = the
        // current WORKSPACE connection); INSTANCE stays the only fallback.
        if ("workspace-default".equals(layer)) {
            return workspaceId != null && providerConnectionService.findReadyForProfileScope(
                    "workspace-default", userId == null ? null : userId.toString(), workspaceId.toString(),
                    profile.providerId(), profile.connectionKey()).isPresent();
        }
        if ("user".equals(layer)) {
            return userId != null && providerConnectionService.findReadyForProfileScope(
                    "user", userId.toString(), workspaceId == null ? null : workspaceId.toString(),
                    profile.providerId(), profile.connectionKey()).isPresent();
        }
        return false;
    }

    /** Legacy (PLAN-0307) workspace-first then user fallback; rollback only. */
    private boolean legacyReadyProfileConnection(LlmProfileCodec.LlmProfile profile, UUID userId,
                                                 UUID workspaceId) {
        if (workspaceId != null && providerConnectionService.findReadyByKey(
                ProviderConnection.OWNER_WORKSPACE, workspaceId.toString(),
                profile.providerId(), profile.connectionKey()).isPresent()) {
            return true;
        }
        return userId != null && providerConnectionService.findReadyByKey(
                ProviderConnection.OWNER_USER, userId.toString(),
                profile.providerId(), profile.connectionKey()).isPresent();
    }

    /**
     * D-1438 (task-48), task-1477: {@code agent-config.defaultParticipants} — the default-member
     * template for a <b>new</b> session. Both creation paths consume it:
     *
     * <ul>
     *   <li>a workspace-less session seeds it directly through {@code WorkspacelessDefaultRoster};</li>
     *   <li>a workspace-bound session resolves it with that workspace through
     *       {@code WorkspaceSessionDefaultRoster}, intersects it with the workspace admission set,
     *       then snapshots the surviving rows.</li>
     * </ul>
     *
     * <p>Workspace membership is the <b>admission set</b>, not the source of defaults: the source is
     * this config key, while membership decides which configured HUMAN/AGENT principals may enter
     * a workspace-bound snapshot. The two concepts are deliberately not interchangeable.</p>
     *
     * <p>Since task-1537 the declared {@code type}/{@code constraint} (and the shape recorded in
     * {@code config-schemas/agent-config.json} as structure documentation) covers the per-entry
     * fields; the rules that apply only to <em>some</em> entry kinds are enforced here, on the same
     * write path as {@link #validateByDeclaration}:</p>
     *
     * <ul>
     *   <li>an {@code AGENT} entry is accepted at <b>every layer that can carry the domain</b>
     *       (task-932, D-1438 superseded). What is written here is a <b>default template</b>, not a
     *       global assignment: a set is never read through at decision time, it is <b>materialized</b>
     *       into the object being created — {@code WorkspaceService} copies it into that workspace's
     *       own {@code workspace_agents} rows; the workspace-less and workspace-bound session paths
     *       copy it into the session's own participant rows. These snapshots are the local source of
     *       truth afterwards (each can be removed or extended on that one object), and a later edit
     *       to the upper layer never rewrites an existing workspace or session. The old "one agent
     *       would be named for every user" objection assumed a read-through default; under
     *       materialization it does not hold. The principal still has to exist and be enabled when
     *       the copy is taken — that is checked by the creation path (skipped with a WARN), not here;</li>
     *   <li>a {@code HUMAN} entry may not default to {@code to}: TO accepts AGENT participants
     *       only (400 INVALID_REQUEST — PLAN-0665 Q3 / D-1438), so that default could never be
     *       honoured. {@code cc} / {@code mention_only} stay legal.</li>
     * </ul>
     *
     * <p>A stale or disabled principal is deliberately <b>not</b> rejected here: the creation path
     * skips it with a WARN — a default must never block creating a session or a workspace.</p>
     */
    public void validateDefaultParticipants(String layer, Map<String, String> entries) {
        String raw = entries.get("defaultParticipants");
        if (raw == null || raw.isBlank()) {
            return;
        }
        JsonNode parsed;
        try {
            parsed = objectMapper.readTree(raw);
        } catch (JsonProcessingException invalidJson) {
            throw new IllegalArgumentException("defaultParticipants must be a JSON array", invalidJson);
        }
        if (!parsed.isArray()) {
            throw new IllegalArgumentException("defaultParticipants must be a JSON array");
        }
        for (JsonNode entry : parsed) {
            String kind = entry.path("principalKind").asText("");
            String principalId = entry.path("principalId").asText("");
            if (com.cc01cc.p.xihe.cp.entity.SessionParticipant.KIND_HUMAN.equals(kind)
                    && defaultsToTo(entry)) {
                throw new IllegalArgumentException(
                        "a HUMAN defaultParticipant cannot default to 'to' (a HUMAN target is a "
                                + "notification, never a responder, so defaulting every message to it "
                                + "would only fan out noise; D-1438, task-65 kept this domain "
                                + "prohibition); use 'cc' or 'mention_only': " + principalId);
            }
        }
    }

    /** task-1537 item 3: see {@link ConfigThresholdOrder}. */
    public void validateThresholdOrder(Map<String, String> entries) {
        ConfigThresholdOrder.validate(objectMapper, entries);
    }

    private static boolean defaultsToTo(JsonNode entry) {
        JsonNode delivery = entry.path("deliveryDefaults");
        if (!delivery.isArray()) {
            return false;
        }
        for (JsonNode item : delivery) {
            if ("to".equals(item.asText())) {
                return true;
            }
        }
        return false;
    }

    /**
     * task-1537 item 3: {@code softThresholdPct} must stay below {@code hardThresholdPct}. Neither
     * the seven-column declaration table nor a single-key constraint can express a cross-key
     * relation, so this rule lives here and runs on the write path for {@code model-config}.
     *
     * <p>Checked both in the shared {@code defaults} block and in every per-model override
     * ({@code models.<model>}), because that is where the pair is actually consumed. The pair is
     * only compared when both members are present: {@code hardThresholdPct} has no declared
     * default, and a write that sets only one side must not be rejected for the other's absence.
    private static boolean defaultsToTo(JsonNode entry) {
        JsonNode delivery = entry.path("deliveryDefaults");
        if (!delivery.isArray()) {
            return false;
        }
        for (JsonNode item : delivery) {
            if ("to".equals(item.asText())) {
                return true;
            }
        }
        return false;
    }

    /**
     * task-1537 item 1: the write path validates {@code type} + {@code constraint} from the
     * {@code config_keys} declaration table only. {@code config-schemas/*.json} is no longer read
     * here — it remains the structure/example source for UI codegen, and having both validate
     * would be two sources of truth (D-1953).
     */
    public List<String> validateByDeclaration(String domain, Map<String, String> entries) {
        if (!ConfigPolicy.DOMAINS.contains(domain)) {
            return List.of("Unsupported domain: " + domain);
        }
        return ConfigKeyRegistry.current().validateEntries(domain, entries);
    }
}
