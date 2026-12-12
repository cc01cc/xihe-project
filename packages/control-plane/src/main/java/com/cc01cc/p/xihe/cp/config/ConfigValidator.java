package com.cc01cc.p.xihe.cp.config;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;

/**
 * Write-path validation for config values, layer scopes and provider profiles.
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

    /**
     * The embedding domain only carries the whole profile unit. A PUT must replace that layer's
     * profile atomically — an empty map clears it to inherit, anything else must be exactly the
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

    /**
     * Returns the message that must become a {@link ConfigService.ConfigAccessException}, or
     * {@code null}. Workspace-default and unknown-layer violations keep throwing their original
     * exception types directly.
     */
    public String validateLayerScope(String layer, String domain, Map<String, String> entries,
                                     UUID userId, UUID workspaceId) {
        switch (layer) {
            case "instance" -> {
                // ADMIN-only; enforced by the controller. The instance layer has no
                // workspace-only rejection: approval-policy may set its default there, and the
                // audit source layer is backfilled by DbPolicyContextProvider from
                // effective(...).source.
                return null;
            }
            case "user", "workspace" -> {
                // The layer×domain gate reads the declaration table (ConfigPolicy delegates to
                // ConfigKeyRegistry). Key-level violations keep their dedicated 400 validators
                // (imageProfile, provider profile, template schema) so the contracted status codes
                // do not drift into a generic 403.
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
                // Exactly the behavior domains writable at workspace-default, with its own 400 code
                // instead of the generic 403 mapping; context-templates is excluded (service-only,
                // no generic read face).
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
     * The model-config default identity is one whole profile unit. A present profile must parse
     * completely; its providerId must be in the CP provider catalog (the single accept set), and
     * user/workspace layers additionally require a ready connection visible at that layer. Instance
     * writes skip the connection check — the consumer scope resolves the connection at run time.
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
                    // Provider readiness is grounded in provider_connections, not config keys.
                    errors.add("No ready provider connection for profile: "
                        + profile.providerId() + "/" + profile.connectionKey());
                }
            }
        }
        String imageRaw = entries.get("imageProfile");
        if (imageRaw != null && !imageRaw.isBlank()) {
            // imageProfile is the instance-layer global default; user/workspace writes are
            // rejected. As with the instance-layer profile, connection readiness is resolved at
            // run time.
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
     * Strict mode resolves the ready connection only inside the profile's own layer owner. Workspace
     * profiles never borrow user connections, user profiles never borrow workspace connections, and
     * instance profiles are validated at run time (no layer connection).
     */
    private boolean hasReadyProfileConnection(LlmProfileCodec.LlmProfile profile, String layer,
                                              UUID userId, UUID workspaceId) {
        // The layer's own connection first, INSTANCE only as the last fallback.
        if ("workspace".equals(layer)) {
            return workspaceId != null && providerConnectionService.findReadyForProfileScope(
                    "workspace", userId == null ? null : userId.toString(), workspaceId.toString(),
                    profile.providerId(), profile.connectionKey()).isPresent();
        }
        // A workspace-default profile resolves like a workspace profile (owner = the current
        // WORKSPACE connection); INSTANCE stays the only fallback.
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

    /**
     * {@code agent-config.defaultParticipants} — the default-member template for a <b>new</b>
     * session. Both creation paths consume it:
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
     * <p>The declared {@code type}/{@code constraint} (and the shape recorded in
     * {@code config-schemas/agent-config.json} as structure documentation) covers the per-entry
     * fields; the rules that apply only to <em>some</em> entry kinds are enforced here, on the same
     * write path as {@link #validateByDeclaration}:</p>
     *
     * <ul>
     *   <li>an {@code AGENT} entry is accepted at <b>every layer that can carry the domain</b>.
     *       What is written here is a <b>default template</b>, not a
     *       global assignment: a set is never read through at decision time, it is <b>materialized</b>
     *       into the object being created — {@code WorkspaceService} copies it into that workspace's
     *       own {@code workspace_agents} rows; the workspace-less and workspace-bound session paths
     *       copy it into the session's own participant rows. These snapshots are the local source of
     *       truth afterwards (each can be removed or extended on that one object), and a later edit
     *       to the upper layer never rewrites an existing workspace or session. A read-through
     *       default would name one agent for every user; materialization is why that does not
     *       happen. The principal still has to exist and be enabled when
     *       the copy is taken — that is checked by the creation path (skipped with a WARN), not here;</li>
     *   <li>a {@code HUMAN} entry may not default to {@code to}: TO accepts AGENT participants
     *       only (400 INVALID_REQUEST), so that default could never be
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
        } catch (JacksonException invalidJson) {
            throw new IllegalArgumentException("defaultParticipants must be a JSON array", invalidJson);
        }
        if (!parsed.isArray()) {
            throw new IllegalArgumentException("defaultParticipants must be a JSON array");
        }
        for (JsonNode entry : parsed) {
            String kind = entry.path("principalKind").asText("");
            String principalId = entry.path("principalId").asText("");
            if (com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant.KIND_HUMAN.equals(kind)
                    && defaultsToTo(entry)) {
                throw new IllegalArgumentException(
                        "a HUMAN defaultParticipant cannot default to 'to' (a HUMAN target is a "
                                + "notification, never a responder, so defaulting every message to it "
                                + "would only fan out noise; D-1438, task-65 kept this domain "
                                + "prohibition); use 'cc' or 'mention_only': " + principalId);
            }
        }
    }

    /**
     * {@code softThresholdPct} must stay below {@code hardThresholdPct}. Neither the declaration
     * table nor a single-key constraint can express a cross-key relation, so the rule lives in
     * {@link ConfigThresholdOrder} and runs on the write path for {@code model-config}.
     *
     * <p>Checked both in the shared {@code defaults} block and in every per-model override
     * ({@code models.<model>}), because that is where the pair is actually consumed. The pair is
     * only compared when both members are present: {@code hardThresholdPct} has no declared
     * default, and a write that sets only one side must not be rejected for the other's absence.
     */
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
     * The write path validates {@code type} + {@code constraint} from the
     * {@code config_keys} declaration table only. {@code config-schemas/*.json} is not read here —
     * it remains the structure/example source for UI codegen, and having both validate would be two
     * sources of truth.
     */
    public List<String> validateByDeclaration(String domain, Map<String, String> entries) {
        if (!ConfigPolicy.DOMAINS.contains(domain)) {
            return List.of("Unsupported domain: " + domain);
        }
        List<String> errors = new ArrayList<>(
                ConfigKeyRegistry.current().validateEntries(domain, entries));
        if (CompanionValidator.EGRESS_DOMAIN.equals(domain) && errors.isEmpty()) {
            String egressError = CompanionValidator.validateEgress(entries);
            if (egressError != null) {
                errors.add(egressError);
            }
        }
        return errors;
    }
}
