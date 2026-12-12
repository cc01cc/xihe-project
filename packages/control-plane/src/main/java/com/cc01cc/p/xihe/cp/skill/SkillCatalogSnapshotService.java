package com.cc01cc.p.xihe.cp.skill;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class SkillCatalogSnapshotService {
    public static final int VERSION = 1;
    public static final int MAX_SNAPSHOT_BYTES = 64 * 1024;
    public static final String SNAPSHOT_SOURCE_FROZEN = "frozen";
    public static final String SNAPSHOT_SOURCE_INHERITED = "inherited";
    public static final String DIAG_TOO_LARGE = "skill_snapshot_too_large";
    public static final String DIAG_ABSENT = "snapshot_absent";
    public static final String DIAG_MULTIPLE_COMPONENTS = "skill_snapshot_multiple_components";
    private static final String COMPONENT_TYPE = "skill_catalog";
    private final SkillCatalogSourceService catalog;
    private final ObjectMapper json;
    public SkillCatalogSnapshotService(SkillCatalogSourceService catalog, ObjectMapper json) {
        this.catalog = catalog;
        this.json = json;
    }
    public JsonNode capture(JsonNode templateSnapshot, UUID agentPrincipalId, UUID userId,
                            UUID workspaceId) {
        if (agentPrincipalId == null && userId == null) {
            return null;
        }
        JsonNode components = templateSnapshot == null ? null
                : templateSnapshot.path("template").path("components");
        List<JsonNode> configs = new ArrayList<>();
        if (components != null && components.isArray()) {
            for (JsonNode component : components) {
                if (COMPONENT_TYPE.equals(component.path("type").asText())
                        && component.path("enabled").asBoolean(false)) {
                    configs.add(component.path("config"));
                }
            }
        }
        if (configs.size() > 1) {
            return failedDocument(DIAG_MULTIPLE_COMPONENTS);
        }
        try {
            SkillCatalogSourceService.Request request = configs.isEmpty()
                    ? SkillCatalogSourceService.Request.of(agentPrincipalId, userId, workspaceId)
                    : SkillCatalogSourceService.requestFrom(configs.getFirst(), agentPrincipalId, userId,
                            workspaceId);
            SkillCatalogSourceService.Listing listing = catalog.resolveListing(request);
            if (listing.items().isEmpty()) {
                return null;
            }
            return document(listing, Instant.now());
        } catch (RuntimeException resolveFailure) {
            return failedDocument(SkillCatalogSourceService.DIAG_RESOLVE_FAILED);
        }
    }
    public static JsonNode inherited(JsonNode parent) {
        if (isAbsent(parent) || !parent.isObject()) {
            return JsonNodeFactory.instance.objectNode();
        }
        ObjectNode copy = (ObjectNode) parent.deepCopy();
        copy.put("snapshotSource", SNAPSHOT_SOURCE_INHERITED);
        return copy;
    }
    public static boolean isAbsent(JsonNode snapshot) {
        return snapshot == null || !snapshot.isObject() || !snapshot.path("status").isTextual();
    }
    private JsonNode document(SkillCatalogSourceService.Listing listing, Instant capturedAt) {
        ObjectNode document = base(capturedAt, listing.status());
        document.put("maxSkills", listing.maxSkills());
        ArrayNode items = document.putArray("items");
        for (SkillCatalogSourceService.Item item : listing.items()) {
            ObjectNode entry = items.addObject();
            if (item.skillId() != null) {
                entry.put("skillId", item.skillId().toString());
            }
            entry.put("qualifiedName", item.qualifiedName());
            entry.put("name", item.name());
            entry.put("description", item.description());
            entry.put("version", item.version());
            entry.put("contentHash", item.contentHash());
            entry.put("oversize", item.oversize());
            ObjectNode tier = entry.putObject("tier");
            tier.put("subjectType", item.subjectType());
            tier.put("scopeType", item.scopeType());
            tier.put("definitionScopeType", item.definitionScopeType());
        }
        document.put("truncated", listing.truncated());
        ArrayNode diagnostics = document.putArray("diagnostics");
        listing.diagnostics().forEach(diagnostics::add);
        if (serializedSize(document) > MAX_SNAPSHOT_BYTES) {
            return failedDocument(DIAG_TOO_LARGE);
        }
        return document;
    }
    private JsonNode failedDocument(String diagnostic) {
        ObjectNode document = base(Instant.now(), SkillCatalogSourceService.STATUS_FAILED);
        document.put("maxSkills", SkillCatalogSourceService.DEFAULT_MAX_SKILLS);
        document.putArray("items");
        document.put("truncated", false);
        document.putArray("diagnostics").add(diagnostic);
        return document;
    }
    private ObjectNode base(Instant capturedAt, String status) {
        ObjectNode document = json.createObjectNode();
        document.put("version", VERSION);
        document.put("status", status);
        document.put("source", SkillCatalogSourceService.SOURCE);
        document.put("capturedAt", capturedAt.toString());
        document.put("snapshotSource", SNAPSHOT_SOURCE_FROZEN);
        return document;
    }
    private int serializedSize(ObjectNode document) {
        try {
            return json.writeValueAsBytes(document).length;
        } catch (JacksonException serializationFailure) {
            throw new IllegalStateException("Unable to measure the skills snapshot", serializationFailure);
        }
    }
}
