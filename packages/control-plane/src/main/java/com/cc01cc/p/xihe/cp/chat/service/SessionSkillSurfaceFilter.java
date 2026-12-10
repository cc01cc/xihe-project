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

/**
 * task-2207: the Skill half of the Session grant, applied to what the model is shown.
 *
 * <p>The frozen listing stays the read source (D28-39); this is a pure filter over it, so no
 * binding is re-resolved here and a mid-Run change cannot appear. When no grant narrows Skills the
 * filter is a no-op.</p>
 */
@Component
public class SessionSkillSurfaceFilter {

    public static final String DIAG_SESSION_GRANT_NARROWED = "session_grant_narrowed";

    private final SessionGrantService grants;

    public SessionSkillSurfaceFilter(SessionGrantService grants) {
        this.grants = grants;
    }

    /** The allowed ids for this Run, or {@code null} when no grant row narrows the listing. */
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
