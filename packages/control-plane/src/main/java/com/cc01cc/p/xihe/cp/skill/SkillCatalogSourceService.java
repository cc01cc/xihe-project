package com.cc01cc.p.xihe.cp.skill;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class SkillCatalogSourceService {
    public static final String SOURCE = "skill_bindings";
    public static final int DEFAULT_MAX_SKILLS = 40;
    public static final int MAX_SKILLS_UPPER = 200;
    public static final String SORT_BINDING = "binding";
    public static final String SORT_USAGE_RESERVED = "usage";
    public static final String STATUS_READY = "ready";
    public static final String STATUS_TRUNCATED = "truncated";
    public static final String STATUS_EMPTY = "empty";
    public static final String STATUS_FAILED = "failed";
    public static final String DIAG_EMPTY = "skill_catalog_empty";
    public static final String DIAG_MAX_SKILLS = "skill_catalog_max_skills_reached";
    public static final String DIAG_COLLISION = "skill_catalog_name_collision";
    public static final String DIAG_RESOLVE_FAILED = "skill_catalog_resolve_failed";
    private static final String SEPARATOR = " — ";
    private static final Pattern LINE_BREAK_RUN = Pattern.compile("\\R+");
    private final SkillBindingRepository bindingRepository;
    private final AgentPrincipalRepository principalRepository;
    private final WorkspaceRepository workspaceRepository;
    public SkillCatalogSourceService(SkillBindingRepository bindingRepository,
                                    AgentPrincipalRepository principalRepository,
                                    WorkspaceRepository workspaceRepository) {
        this.bindingRepository = bindingRepository;
        this.principalRepository = principalRepository;
        this.workspaceRepository = workspaceRepository;
    }
    public record Request(UUID agentPrincipalId, UUID userId, UUID workspaceId,
                          int maxSkills, boolean includeDescriptions, String sort) {
        public static Request of(UUID agentPrincipalId, UUID userId, UUID workspaceId) {
            return new Request(agentPrincipalId, userId, workspaceId, DEFAULT_MAX_SKILLS, true,
                    SORT_BINDING);
        }
    }
    public record ComponentView(String status, String source, List<String> items, boolean truncated,
                                List<String> diagnostics) {
        public Map<String, Object> toMap() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("status", status);
            view.put("source", source);
            view.put("items", items);
            view.put("truncated", truncated);
            view.put("diagnostics", diagnostics);
            return view;
        }
    }
    public record Item(UUID skillId, String qualifiedName, String name, String description,
                       int version, String contentHash, boolean oversize,
                       String subjectType, String scopeType, String definitionScopeType) {
    }
    public record Listing(String status, List<Item> items, boolean truncated,
                          List<String> diagnostics, int maxSkills, boolean includeDescriptions,
                          boolean collision) {
    }
    public ComponentView resolve(Request request) {
        if (request == null) {
            return new ComponentView(STATUS_EMPTY, SOURCE, List.of(), false, List.of(DIAG_EMPTY));
        }
        requireSupportedSort(request);
        try {
            return view(resolveListing(request));
        } catch (RuntimeException failure) {
            return new ComponentView(STATUS_FAILED, SOURCE, List.of(), false,
                    List.of(DIAG_RESOLVE_FAILED));
        }
    }
    public Listing resolveListing(Request request) {
        if (request == null) {
            return new Listing(STATUS_EMPTY, List.of(), false, List.of(DIAG_EMPTY),
                    DEFAULT_MAX_SKILLS, true, false);
        }
        requireSupportedSort(request);
        try {
            return resolveRows(request);
        } catch (RuntimeException failure) {
            return new Listing(STATUS_FAILED, List.of(), false, List.of(DIAG_RESOLVE_FAILED),
                    request.maxSkills(), request.includeDescriptions(), false);
        }
    }
    public static ComponentView view(Listing listing) {
        List<String> lines = new ArrayList<>();
        for (Item item : listing.items()) {
            String display = listing.collision() ? item.qualifiedName() : item.name();
            String description = listing.includeDescriptions()
                    ? renderableDescription(item.description())
                    : null;
            String line = description == null ? display : display + SEPARATOR + description;
            lines.add(line + skillIdSuffix(item.skillId()));
        }
        return new ComponentView(listing.status(), SOURCE, List.copyOf(lines), listing.truncated(),
                listing.diagnostics());
    }
    private static String skillIdSuffix(UUID skillId) {
        return skillId == null ? "" : " [skillId=" + skillId + "]";
    }
    private static String renderableDescription(String description) {
        if (description == null) {
            return null;
        }
        String folded = LINE_BREAK_RUN.matcher(description).replaceAll(" ").strip();
        return folded.isEmpty() ? null : folded;
    }
    public static ComponentView renderFromSnapshot(JsonNode snapshot, Request request) {
        List<Item> items = itemsFromSnapshot(snapshot);
        List<String> diagnostics = diagnosticsFromSnapshot(snapshot);
        boolean includeDescriptions = request == null || request.includeDescriptions();
        return view(new Listing(
                snapshot.path("status").asText(STATUS_EMPTY),
                items,
                snapshot.path("truncated").asBoolean(false),
                diagnostics,
                snapshot.path("maxSkills").asInt(DEFAULT_MAX_SKILLS),
                includeDescriptions,
                diagnostics.contains(DIAG_COLLISION)));
    }
    public static List<Item> itemsFromSnapshot(JsonNode snapshot) {
        List<Item> items = new ArrayList<>();
        for (JsonNode item : snapshot.path("items")) {
            items.add(new Item(
                    uuidOrNull(item.path("skillId").asText("")),
                    item.path("qualifiedName").asText(""),
                    item.path("name").asText(""),
                    item.path("description").asText(""),
                    item.path("version").asInt(1),
                    item.path("contentHash").asText(""),
                    item.path("oversize").asBoolean(false),
                    item.path("tier").path("subjectType").asText(""),
                    item.path("tier").path("scopeType").asText(""),
                    item.path("tier").path("definitionScopeType").asText("")));
        }
        return List.copyOf(items);
    }
    private static List<String> diagnosticsFromSnapshot(JsonNode snapshot) {
        List<String> diagnostics = new ArrayList<>();
        for (JsonNode diagnostic : snapshot.path("diagnostics")) {
            if (diagnostic.isTextual()) {
                diagnostics.add(diagnostic.asText());
            }
        }
        return List.copyOf(diagnostics);
    }
    public static Request requestFrom(JsonNode config, UUID agentPrincipalId, UUID userId,
                                      UUID workspaceId) {
        JsonNode source = config == null ? JsonNodeFactory.instance.objectNode() : config;
        int requested = source.path("maxSkills").asInt(DEFAULT_MAX_SKILLS);
        int maxSkills = requested < 1 ? DEFAULT_MAX_SKILLS : Math.min(requested, MAX_SKILLS_UPPER);
        boolean includeDescriptions = !source.has("includeDescriptions")
                || source.path("includeDescriptions").asBoolean(true);
        String sort = source.path("sort").asText(SORT_BINDING);
        return new Request(agentPrincipalId, userId, workspaceId, maxSkills, includeDescriptions, sort);
    }
    public static ComponentView failed(String diagnostic) {
        return new ComponentView(STATUS_FAILED, SOURCE, List.of(), false, List.of(diagnostic));
    }
    private static void requireSupportedSort(Request request) {
        String sort = request.sort() == null ? SORT_BINDING : request.sort();
        if (SORT_USAGE_RESERVED.equals(sort)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "sort 'usage' is reserved for a later milestone; use 'binding'");
        }
        if (!SORT_BINDING.equals(sort)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "sort must be 'binding'");
        }
    }
    private static UUID uuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }
    private Listing resolveRows(Request request) {
        List<Object[]> rows = bindingRepository.findResolvable(
                request.agentPrincipalId(), request.userId(), request.workspaceId());
        if (rows == null || rows.isEmpty()) {
            return new Listing(STATUS_EMPTY, List.of(), false, List.of(DIAG_EMPTY),
                    request.maxSkills(), request.includeDescriptions(), false);
        }
        Map<UUID, BindingPlusSkill> unique = new LinkedHashMap<>();
        for (Object[] row : rows) {
            SkillBinding binding = (SkillBinding) row[0];
            Skill skill = (Skill) row[1];
            unique.putIfAbsent(skill.getId(), new BindingPlusSkill(binding, skill));
        }
        List<String> diagnostics = new ArrayList<>();
        boolean collision = hasNameCollision(unique);
        if (collision) {
            diagnostics.add(DIAG_COLLISION);
        }
        Map<UUID, String> principalNames = principalNames(unique);
        Map<UUID, String> workspaceNames = workspaceNames(unique, request);
        List<Item> items = new ArrayList<>();
        List<BindingPlusSkill> ordered = new ArrayList<>(unique.values());
        boolean truncated = ordered.size() > request.maxSkills();
        int limit = Math.min(ordered.size(), Math.max(0, request.maxSkills()));
        for (int index = 0; index < limit; index++) {
            BindingPlusSkill entry = ordered.get(index);
            Skill skill = entry.skill();
            items.add(new Item(skill.getId(),
                    qualifier(entry, principalNames, workspaceNames) + skill.getName(),
                    skill.getName(), skill.getDescription(), skill.getVersion(), skill.getContentHash(),
                    skill.isOversize(), entry.binding().getSubjectType(), entry.binding().getScopeType(),
                    skill.getDefinitionScopeType()));
        }
        if (truncated) {
            diagnostics.add(DIAG_MAX_SKILLS);
        }
        if (items.isEmpty()) {
            return new Listing(STATUS_EMPTY, List.of(), false, List.of(DIAG_EMPTY),
                    request.maxSkills(), request.includeDescriptions(), collision);
        }
        return new Listing(truncated ? STATUS_TRUNCATED : STATUS_READY, List.copyOf(items), truncated,
                List.copyOf(diagnostics), request.maxSkills(), request.includeDescriptions(), collision);
    }
    private record BindingPlusSkill(SkillBinding binding, Skill skill) {}
    private static boolean hasNameCollision(Map<UUID, BindingPlusSkill> unique) {
        Set<String> seen = new LinkedHashSet<>();
        for (BindingPlusSkill entry : unique.values()) {
            if (!seen.add(entry.skill().getName())) {
                return true;
            }
        }
        return false;
    }
    private static String qualifier(BindingPlusSkill entry, Map<UUID, String> principalNames,
                                    Map<UUID, String> workspaceNames) {
        String subject = SkillBinding.SUBJECT_AGENT_PRINCIPAL.equals(entry.binding().getSubjectType())
                ? "agent:" + principalNames.getOrDefault(entry.binding().getSubjectId(), "unknown")
                : "user";
        String scope = SkillBinding.SCOPE_WORKSPACE.equals(entry.binding().getScopeType())
                ? "workspace:" + workspaceNames.getOrDefault(entry.binding().getScopeId(), "unknown")
                : "instance";
        String definition = definitionSegment(entry.skill(), workspaceNames);
        return subject + ":" + scope + ":" + definition + ":";
    }
    private static String definitionSegment(Skill skill, Map<UUID, String> workspaceNames) {
        if (Skill.DEFINITION_SCOPE_WORKSPACE.equals(skill.getDefinitionScopeType())) {
            return "ws:" + workspaceNames.getOrDefault(skill.getDefinitionScopeId(), "unknown");
        }
        if (Skill.DEFINITION_SCOPE_USER.equals(skill.getDefinitionScopeType())) {
            return "user";
        }
        return "instance";
    }
    private Map<UUID, String> principalNames(Map<UUID, BindingPlusSkill> unique) {
        Set<UUID> ids = new LinkedHashSet<>();
        for (BindingPlusSkill entry : unique.values()) {
            if (SkillBinding.SUBJECT_AGENT_PRINCIPAL.equals(entry.binding().getSubjectType())) {
                ids.add(entry.binding().getSubjectId());
            }
        }
        Map<UUID, String> names = new LinkedHashMap<>();
        for (AgentPrincipal principal : principalRepository.findAllById(ids)) {
            names.put(principal.getId(), principal.getName());
        }
        return names;
    }
    private Map<UUID, String> workspaceNames(Map<UUID, BindingPlusSkill> unique, Request request) {
        Set<UUID> ids = new LinkedHashSet<>();
        if (request.workspaceId() != null) {
            ids.add(request.workspaceId());
        }
        for (BindingPlusSkill entry : unique.values()) {
            Optional.ofNullable(entry.binding().getScopeId()).ifPresent(ids::add);
            Optional.ofNullable(entry.skill().getDefinitionScopeId()).ifPresent(ids::add);
        }
        Map<UUID, String> names = new LinkedHashMap<>();
        for (Workspace workspace : workspaceRepository.findAllById(ids)) {
            names.put(workspace.getId(), workspace.getName());
        }
        return names;
    }
}
