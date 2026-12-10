package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.CollabDecision;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.workspace.repository.CollabDecisionRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * task-1652: product decision records. A new row is always proposed; only a human workspace
 * administrator may make it effective or void it. `superseded` is derived from an effective
 * row's `replaces[]`; the replaced row is never modified.
 */
@Service
public class DecisionService {
    private static final Logger logger = LoggerFactory.getLogger(DecisionService.class);
    private static final Set<String> REF_TYPES = Set.of(
            "task", "session", "run", "calendar", "announcement", "commit", "file");
    private static final Set<String> SCREENS = Set.of("pending", "unfulfilled", "review");
    private static final int MAX_LIST_ITEMS = 50;
    private static final int MAX_ITEM_LENGTH = 2_000;
    private final CollabDecisionRepository repository;
    private final WorkspaceService workspaceService;
    private final GrantPresetBindingRepository bindingRepository;
    private final AuthzContext authzContext;
    private final ObjectMapper objectMapper;

    public DecisionService(CollabDecisionRepository repository,
                           WorkspaceService workspaceService,
                           GrantPresetBindingRepository bindingRepository,
                           AuthzContext authzContext,
                           ObjectMapper objectMapper) {
        this.repository = repository;
        this.workspaceService = workspaceService;
        this.bindingRepository = bindingRepository;
        this.authzContext = authzContext;
        this.objectMapper = objectMapper;
    }

    public record RefView(String type, String id) {
    }
    public record DecisionView(UUID id, UUID workspaceId, String projectKey, String title,
            String summary, String status, String visibility, UUID decidedBy, String decidedByType,
            Instant decidedAt, List<String> replaces, Instant revisitWhen, Instant deferUntil,
            List<RefView> refs, List<String> evidence, List<String> optionsConsidered,
            UUID createdBy, String createdByType, Instant createdAt, Instant updatedAt,
            String voidReason, boolean unfulfilled, boolean reviewDue) {
    }
    public record CreateCommand(String projectKey, String title, String summary, String visibility,
                                List<String> replaces, Instant revisitWhen, Instant deferUntil,
                                List<RefView> refs, List<String> evidence,
                                List<String> optionsConsidered) {
    }
    @Transactional(readOnly = true)
    public List<DecisionView> list(UUID userId, UUID workspaceId, String screen) {
        requireWorkspaceAccess(userId, CollabDecision.ACTOR_HUMAN, workspaceId);
        if (screen != null && !screen.isBlank() && !SCREENS.contains(screen)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_DECISION_SCREEN",
                    "screen must be pending|unfulfilled|review");
        }
        List<CollabDecision> rows = visibleRows(userId, workspaceId);
        Set<UUID> replacedIds = replacedIds(rows);
        Instant now = Instant.now();
        return rows.stream()
                .map(row -> view(row, replacedIds, now))
                .filter(view -> screen == null || screen.isBlank() || matchesScreen(view, screen))
                .toList();
    }
    @Transactional(readOnly = true)
    public DecisionView get(UUID userId, UUID workspaceId, UUID decisionId) {
        requireWorkspaceAccess(userId, CollabDecision.ACTOR_HUMAN, workspaceId);
        CollabDecision row = requireVisible(userId, workspaceId, decisionId);
        return view(row, replacedIds(visibleRows(userId, workspaceId)), Instant.now());
    }
    @Transactional
    public DecisionView create(UUID actorId, String actorType, UUID workspaceId,
                               CreateCommand command) {
        requireWorkspaceAccess(actorId, actorType, workspaceId);
        requireActorType(actorType);
        String visibility = command.visibility();
        if (!CollabDecision.VISIBILITY_PRIVATE.equals(visibility)
                && !CollabDecision.VISIBILITY_WORKSPACE.equals(visibility)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_DECISION_VISIBILITY",
                    "visibility must be private|workspace");
        }
        if (command.title() == null || command.title().isBlank()
                || command.title().trim().length() > 200) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_DECISION_TITLE",
                    "title must be 1..200 characters");
        }
        if (command.summary() == null || command.summary().isBlank()
                || command.summary().length() > 20_000) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_DECISION_SUMMARY",
                    "summary must be 1..20000 characters");
        }
        String projectKey = command.projectKey() == null ? null : command.projectKey().trim();
        if (projectKey != null && (projectKey.isEmpty() || projectKey.length() > 80)) {
            projectKey = projectKey.isEmpty() ? null : projectKey;
            if (projectKey != null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_PROJECT_KEY",
                        "projectKey must be at most 80 characters");
            }
        }
        List<String> replaces = normalizeReplaces(command.replaces());
        validateReplaceTargets(actorId, workspaceId, replaces);
        List<RefView> refs = normalizeRefs(command.refs());
        List<String> evidence = normalizeTextList(command.evidence(), "evidence");
        List<String> options = normalizeTextList(command.optionsConsidered(), "optionsConsidered");

        CollabDecision row = new CollabDecision();
        row.setWorkspaceId(workspaceId);
        row.setProjectKey(projectKey);
        row.setTitle(command.title().trim());
        row.setSummary(command.summary());
        row.setStatus(CollabDecision.STATUS_PROPOSED);
        row.setVisibility(visibility);
        row.setReplaces(writeJson(replaces));
        row.setRevisitWhen(command.revisitWhen());
        row.setDeferUntil(command.deferUntil());
        row.setRefs(writeJson(refs));
        row.setEvidence(writeJson(evidence));
        row.setOptionsConsidered(writeJson(options));
        row.setCreatedBy(actorId);
        row.setCreatedByType(actorType);
        repository.save(row);
        return view(row, Set.of(), Instant.now());
    }
    @Transactional
    public DecisionView effective(UUID actorId, String actorType, UUID workspaceId,
                                  UUID decisionId) {
        requireWorkspaceAccess(actorId, actorType, workspaceId);
        if (!CollabDecision.ACTOR_HUMAN.equals(actorType)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "DECISION_AGENT_CANNOT_EFFECT",
                    "Agents may propose decisions but may not make them effective");
        }
        requireWorkspaceAdmin(actorId, workspaceId);
        CollabDecision row = requireVisible(actorId, workspaceId, decisionId);
        if (!CollabDecision.STATUS_PROPOSED.equals(row.getStatus())) {
            throw new CpApiException(HttpStatus.CONFLICT, "DECISION_NOT_PROPOSED",
                    "Only a proposed decision can become effective");
        }
        List<String> replaces = parseStrings(row.getReplaces());
        validateReplaceTargets(actorId, workspaceId, replaces);
        row.setStatus(CollabDecision.STATUS_EFFECTIVE);
        row.setDecidedBy(actorId);
        row.setDecidedByType(CollabDecision.ACTOR_HUMAN);
        row.setDecidedAt(Instant.now());
        repository.save(row);
        return view(row, replacedIds(visibleRows(actorId, workspaceId)), Instant.now());
    }
    @Transactional
    public DecisionView voided(UUID actorId, String actorType, UUID workspaceId,
                               UUID decisionId, String reason) {
        requireWorkspaceAccess(actorId, actorType, workspaceId);
        if (!CollabDecision.ACTOR_HUMAN.equals(actorType)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "DECISION_AGENT_CANNOT_VOID",
                    "Agents may propose decisions but may not void them");
        }
        requireWorkspaceAdmin(actorId, workspaceId);
        CollabDecision row = requireVisible(actorId, workspaceId, decisionId);
        if (!CollabDecision.STATUS_EFFECTIVE.equals(row.getStatus())) {
            throw new CpApiException(HttpStatus.CONFLICT, "DECISION_NOT_EFFECTIVE",
                    "Only an effective decision can be voided");
        }
        String normalizedReason = reason == null ? null : reason.trim();
        if (normalizedReason != null && normalizedReason.length() > 2_000) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_VOID_REASON",
                    "void reason must be at most 2000 characters");
        }
        row.setStatus(CollabDecision.STATUS_VOIDED);
        row.setDecidedBy(actorId);
        row.setDecidedByType(CollabDecision.ACTOR_HUMAN);
        row.setDecidedAt(Instant.now());
        row.setVoidReason(normalizedReason == null || normalizedReason.isEmpty()
                ? null : normalizedReason);
        repository.save(row);
        return view(row, replacedIds(visibleRows(actorId, workspaceId)), Instant.now());
    }
    @Transactional(readOnly = true)
    public List<DecisionView> byRef(UUID userId, UUID workspaceId, String type, String refId) {
        requireWorkspaceAccess(userId, CollabDecision.ACTOR_HUMAN, workspaceId);
        if (type == null || !REF_TYPES.contains(type) || refId == null || refId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REF",
                    "type and refId are required; type must be a supported reference type");
        }
        List<CollabDecision> rows = visibleRows(userId, workspaceId);
        Set<UUID> replacedIds = replacedIds(rows);
        Instant now = Instant.now();
        return rows.stream()
                .filter(row -> parseRefs(row.getRefs()).stream()
                        .anyMatch(ref -> type.equals(ref.type()) && refId.equals(ref.id())))
                .map(row -> view(row, replacedIds, now))
                .toList();
    }
    @Transactional(readOnly = true)
    public String export(UUID userId, UUID workspaceId) {
        requireWorkspaceAccess(userId, CollabDecision.ACTOR_HUMAN, workspaceId);
        List<CollabDecision> rows = visibleRows(userId, workspaceId);
        Set<UUID> replacedIds = replacedIds(rows);
        Instant now = Instant.now();
        List<DecisionView> views = rows.stream()
                .map(row -> view(row, replacedIds, now))
                .sorted(Comparator.comparing(view -> view.id().toString()))
                .toList();

        ObjectNode root = objectMapper.createObjectNode();
        root.put("schema", 1);
        root.put("workspaceId", workspaceId.toString());
        ArrayNode items = root.putArray("decisions");
        for (DecisionView view : views) {
            ObjectNode node = items.addObject();
            put(node, "id", view.id());
            put(node, "projectKey", view.projectKey());
            put(node, "title", view.title());
            put(node, "summary", view.summary());
            put(node, "status", view.status());
            put(node, "visibility", view.visibility());
            put(node, "decidedBy", view.decidedBy());
            put(node, "decidedByType", view.decidedByType());
            put(node, "decidedAt", view.decidedAt());
            ArrayNode replaces = node.putArray("replaces");
            view.replaces().stream().sorted().forEach(replaces::add);
            put(node, "revisitWhen", view.revisitWhen());
            put(node, "deferUntil", view.deferUntil());
            ArrayNode refs = node.putArray("refs");
            view.refs().stream()
                    .sorted(Comparator.comparing(RefView::type).thenComparing(RefView::id))
                    .forEach(ref -> {
                        ObjectNode refNode = refs.addObject();
                        put(refNode, "type", ref.type());
                        put(refNode, "id", ref.id());
                    });
            ArrayNode evidence = node.putArray("evidence");
            view.evidence().forEach(evidence::add);
            ArrayNode options = node.putArray("optionsConsidered");
            view.optionsConsidered().forEach(options::add);
            put(node, "createdBy", view.createdBy());
            put(node, "createdByType", view.createdByType());
            put(node, "createdAt", view.createdAt());
            put(node, "updatedAt", view.updatedAt());
            put(node, "voidReason", view.voidReason());
            node.put("unfulfilled", view.unfulfilled());
            node.put("reviewDue", view.reviewDue());
        }
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot serialize decision export", failure);
        }
    }
    private List<CollabDecision> visibleRows(UUID userId, UUID workspaceId) {
        return repository.findByWorkspaceIdOrderByCreatedAtDescIdDesc(workspaceId).stream()
                .filter(row -> visible(row, userId))
                .toList();
    }
    private boolean visible(CollabDecision row, UUID userId) {
        if (CollabDecision.VISIBILITY_PRIVATE.equals(row.getVisibility())) {
            return userId.equals(row.getCreatedBy());
        }
        return true;
    }
    private CollabDecision requireVisible(UUID userId, UUID workspaceId, UUID decisionId) {
        CollabDecision row = repository.findByIdAndWorkspaceId(decisionId, workspaceId)
                .orElseThrow(DecisionService::notFound);
        if (!visible(row, userId)) {
            throw notFound();
        }
        return row;
    }
    private Set<UUID> replacedIds(List<CollabDecision> rows) {
        Set<UUID> ids = new HashSet<>();
        for (CollabDecision row : rows) {
            if (!CollabDecision.STATUS_EFFECTIVE.equals(row.getStatus())) {
                continue;
            }
            for (String raw : parseStrings(row.getReplaces())) {
                try {
                    ids.add(UUID.fromString(raw));
                } catch (IllegalArgumentException ignored) {
                    logger.warn("[DECISION] invalid_replaces_id decisionId={}", row.getId());
                }
            }
        }
        return ids;
    }
    private DecisionView view(CollabDecision row, Set<UUID> replacedIds, Instant now) {
        String status = CollabDecision.STATUS_EFFECTIVE.equals(row.getStatus())
                && replacedIds.contains(row.getId())
                ? CollabDecision.STATUS_SUPERSEDED : row.getStatus();
        List<RefView> refs = parseRefs(row.getRefs());
        boolean unfulfilled = CollabDecision.STATUS_EFFECTIVE.equals(status)
                && refs.stream().noneMatch(ref -> "task".equals(ref.type()));
        boolean reviewDue = CollabDecision.STATUS_EFFECTIVE.equals(status)
                && ((row.getRevisitWhen() != null && !row.getRevisitWhen().isAfter(now))
                || (row.getDeferUntil() != null && !row.getDeferUntil().isAfter(now)));
        return new DecisionView(row.getId(), row.getWorkspaceId(), row.getProjectKey(),
                row.getTitle(), row.getSummary(), status, row.getVisibility(), row.getDecidedBy(),
                row.getDecidedByType(), row.getDecidedAt(), parseStrings(row.getReplaces()),
                row.getRevisitWhen(), row.getDeferUntil(), refs,
                parseStrings(row.getEvidence()), parseStrings(row.getOptionsConsidered()),
                row.getCreatedBy(), row.getCreatedByType(), row.getCreatedAt(),
                row.getUpdatedAt(), row.getVoidReason(), unfulfilled, reviewDue);
    }
    private void validateReplaceTargets(UUID userId, UUID workspaceId, List<String> replaces) {
        for (String raw : replaces) {
            UUID targetId;
            try {
                targetId = UUID.fromString(raw);
            } catch (IllegalArgumentException failure) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REPLACE_TARGET",
                        "replaces must contain decision UUIDs");
            }
            CollabDecision target = repository.findByIdAndWorkspaceId(targetId, workspaceId)
                    .orElseThrow(() -> new CpApiException(HttpStatus.BAD_REQUEST,
                            "INVALID_REPLACE_TARGET", "replaces names an unknown decision"));
            if (!visible(target, userId)
                    || !CollabDecision.STATUS_EFFECTIVE.equals(target.getStatus())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REPLACE_TARGET",
                        "replaces may name only effective decisions visible to the author");
            }
        }
    }
    private List<String> normalizeReplaces(List<String> replaces) {
        if (replaces == null || replaces.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (String raw : replaces) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String value = raw.trim();
            try {
                ids.add(UUID.fromString(value).toString());
            } catch (IllegalArgumentException failure) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REPLACE_TARGET",
                        "replaces must contain decision UUIDs");
            }
        }
        return List.copyOf(ids);
    }
    private List<RefView> normalizeRefs(List<RefView> refs) {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        List<RefView> normalized = new ArrayList<>();
        for (RefView ref : refs) {
            if (ref == null || ref.type() == null || ref.id() == null
                    || !REF_TYPES.contains(ref.type()) || ref.id().isBlank()
                    || ref.id().length() > 200) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REF",
                        "refs must use task|session|run|calendar|announcement|commit|file");
            }
            String key = ref.type() + ":" + ref.id();
            if (seen.add(key)) {
                normalized.add(new RefView(ref.type(), ref.id().trim()));
            }
        }
        return List.copyOf(normalized);
    }
    private List<String> normalizeTextList(List<String> values, String field) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        if (values.size() > MAX_LIST_ITEMS) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_" + field.toUpperCase(),
                    field + " may contain at most " + MAX_LIST_ITEMS + " items");
        }
        List<String> normalized = new ArrayList<>();
        for (String raw : values) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String value = raw.trim();
            if (value.length() > MAX_ITEM_LENGTH) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_" + field.toUpperCase(),
                        field + " items must be at most " + MAX_ITEM_LENGTH + " characters");
            }
            normalized.add(value);
        }
        return List.copyOf(normalized);
    }
    private List<String> parseStrings(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() { });
        } catch (Exception failure) {
            throw dataInvalid(failure);
        }
    }
    private List<RefView> parseRefs(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<RefView>>() { });
        } catch (Exception failure) {
            throw dataInvalid(failure);
        }
    }
    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot serialize decision payload", failure);
        }
    }
    private boolean matchesScreen(DecisionView view, String screen) {
        return switch (screen) {
            case "pending" -> CollabDecision.STATUS_PROPOSED.equals(view.status());
            case "unfulfilled" -> CollabDecision.STATUS_EFFECTIVE.equals(view.status())
                    && view.unfulfilled();
            case "review" -> CollabDecision.STATUS_EFFECTIVE.equals(view.status())
                    && view.reviewDue();
            default -> true;
        };
    }
    private void requireWorkspaceAdmin(UUID actorId, UUID workspaceId) {
        if (!authzContext.canWorkspaceAdmin(actorId, workspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "DECISION_EFFECTIVE_FORBIDDEN",
                    "Only a human workspace administrator may change decision state");
        }
    }
    private void requireWorkspaceAccess(UUID actorId, String actorType, UUID workspaceId) {
        if (workspaceId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKSPACE_REQUIRED",
                    "workspaceId is required");
        }
        if (CollabDecision.ACTOR_HUMAN.equals(actorType)) {
            workspaceService.requireAccessibleWorkspace(workspaceId.toString(), actorId.toString());
            return;
        }
        if (!CollabDecision.ACTOR_AGENT.equals(actorType)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ACTOR_TYPE",
                    "actorType must be human|agent");
        }
        workspaceService.requireActiveWorkspace(workspaceId.toString());
        if (!bindingRepository.existsBySubjectTypeAndSubjectIdAndScopeTypeAndScopeId(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, actorId, "workspace", workspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "DECISION_WORKSPACE_FORBIDDEN",
                    "Agent principal is not bound to this workspace");
        }
    }
    private static void requireActorType(String actorType) {
        if (!CollabDecision.ACTOR_HUMAN.equals(actorType)
                && !CollabDecision.ACTOR_AGENT.equals(actorType)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ACTOR_TYPE",
                    "actorType must be human|agent");
        }
    }
    private static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "DECISION_NOT_FOUND",
                "Decision not found");
    }
    private static CpApiException dataInvalid(Exception failure) {
        logger.warn("[DECISION] stored_payload_invalid reason={}",
                failure.getClass().getSimpleName());
        return new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "DECISION_DATA_INVALID",
                "Stored decision payload is invalid");
    }
    private static void put(ObjectNode node, String key, Object value) {
        if (value == null) {
            node.putNull(key);
        } else {
            node.put(key, value.toString());
        }
    }
}
