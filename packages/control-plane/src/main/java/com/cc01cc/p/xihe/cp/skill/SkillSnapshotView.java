package com.cc01cc.p.xihe.cp.skill;

import tools.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

public record SkillSnapshotView(
        int version,
        String status,
        String source,
        String capturedAt,
        String snapshotSource,
        int maxSkills,
        boolean truncated,
        List<String> diagnostics,
        List<Item> items) {
    public static final int VERSION = SkillCatalogSnapshotService.VERSION;
    public record Item(String skillId, String qualifiedName, String name, String description,
                       int version, String contentHash, boolean oversize, Tier tier) {
    }
    public record Tier(String subjectType, String scopeType, String definitionScopeType) {
    }
    public static SkillSnapshotView of(JsonNode snapshot) {
        if (SkillCatalogSnapshotService.isAbsent(snapshot)) {
            return null;
        }
        return new SkillSnapshotView(
                snapshot.path("version").asInt(VERSION),
                text(snapshot, "status"),
                text(snapshot, "source"),
                text(snapshot, "capturedAt"),
                text(snapshot, "snapshotSource"),
                snapshot.path("maxSkills").asInt(SkillCatalogSourceService.DEFAULT_MAX_SKILLS),
                snapshot.path("truncated").asBoolean(false),
                diagnosticsOf(snapshot.path("diagnostics")),
                itemsOf(snapshot.path("items")));
    }
    private static List<Item> itemsOf(JsonNode items) {
        if (!items.isArray()) {
            return List.of();
        }
        List<Item> projected = new ArrayList<>(items.size());
        for (JsonNode item : items) {
            projected.add(new Item(
                    text(item, "skillId"),
                    text(item, "qualifiedName"),
                    text(item, "name"),
                    text(item, "description"),
                    item.path("version").asInt(1),
                    text(item, "contentHash"),
                    item.path("oversize").asBoolean(false),
                    tierOf(item.path("tier"))));
        }
        return List.copyOf(projected);
    }
    private static Tier tierOf(JsonNode tier) {
        if (!tier.isObject()) {
            return null;
        }
        return new Tier(text(tier, "subjectType"), text(tier, "scopeType"),
                text(tier, "definitionScopeType"));
    }
    private static List<String> diagnosticsOf(JsonNode diagnostics) {
        if (!diagnostics.isArray()) {
            return List.of();
        }
        List<String> codes = new ArrayList<>(diagnostics.size());
        for (JsonNode diagnostic : diagnostics) {
            if (diagnostic.isTextual()) {
                codes.add(diagnostic.asText());
            }
        }
        return List.copyOf(codes);
    }
    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }
}
