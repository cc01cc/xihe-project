package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.skill.SkillCatalogSourceService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
public class SessionSkillSurfaceFilter {
    public static final String DIAG_SESSION_GRANT_NARROWED = "session_grant_narrowed";
    private final SessionGrantService grants;
    public SessionSkillSurfaceFilter(SessionGrantService grants) {
        this.grants = grants;
    }
    public Set<UUID> allowed(String runId, String sessionId) {
        return grants.allowedSkillIds(runId, sessionId).orElse(null);
    }
    public JsonNode narrowSnapshot(JsonNode snapshot, Set<UUID> allowed) {
        if (allowed == null || !(snapshot instanceof ObjectNode object)) {
            return snapshot;
        }
        ObjectNode copy = object.deepCopy();
        JsonNode items = copy.get("items");
        if (items instanceof ArrayNode array) {
            ArrayNode kept = JsonNodeFactory.instance.arrayNode();
            for (JsonNode item : array) {
                UUID id = SessionGrantJson.uuidOrNull(item.path("skillId").asText(""));
                if (id != null && allowed.contains(id)) {
                    kept.add(item);
                }
            }
            copy.set("items", kept);
            if (kept.size() < array.size()) {
                copy.withArray("diagnostics").add(DIAG_SESSION_GRANT_NARROWED);
            }
        }
        return copy;
    }
    public Map<String, Object> narrowView(SkillCatalogSourceService.Listing listing,
                                          Set<UUID> allowed) {
        if (allowed == null) {
            return SkillCatalogSourceService.view(listing).toMap();
        }
        List<SkillCatalogSourceService.Item> kept = new ArrayList<>();
        for (SkillCatalogSourceService.Item item : listing.items()) {
            if (item.skillId() != null && allowed.contains(item.skillId())) {
                kept.add(item);
            }
        }
        if (kept.size() == listing.items().size()) {
            return SkillCatalogSourceService.view(listing).toMap();
        }
        List<String> diagnostics = new ArrayList<>(listing.diagnostics());
        diagnostics.add(DIAG_SESSION_GRANT_NARROWED);
        return SkillCatalogSourceService.view(new SkillCatalogSourceService.Listing(
                kept.isEmpty() ? SkillCatalogSourceService.STATUS_EMPTY : listing.status(),
                List.copyOf(kept), listing.truncated(), List.copyOf(diagnostics),
                listing.maxSkills(), listing.includeDescriptions(), listing.collision())).toMap();
    }
}
