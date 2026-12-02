package com.cc01cc.p.xihe.cp.collab;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.CollabDecision;
import com.cc01cc.p.xihe.cp.service.DecisionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * task-1653: one server-side read model for collaboration refs.
 *
 * <p>Incoming refs are resolved one target at a time by {@link RefVisibility}. The response omits
 * both missing targets and targets the caller may not read; it never returns an "exists but
 * forbidden" distinction. Reverse links are found from the four authoritative tables with one
 * bounded query, then every source is resolved through the same visibility gate.</p>
 *
 * <p>The class does not publish trigger events. Automation remains owned by the task-1693
 * Event -> Subscription -> Handler -> Action contract.</p>
 */
@Service
public class RefResolver {

    private static final int MAX_REFS = 100;
    private static final int MAX_BACKLINKS = 50;

    private final RefVisibility visibility;
    private final DecisionService decisions;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public RefResolver(RefVisibility visibility,
                       DecisionService decisions,
                       NamedParameterJdbcTemplate jdbc,
                       ObjectMapper objectMapper) {
        this.visibility = visibility;
        this.decisions = decisions;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public record ResolveRequest(List<RefVisibility.RefKey> refs, Boolean includeBacklinks) {
    }

    public record Backlink(String type, String id, String title, String href) {
    }

    public record ResolvedRef(String type, String id, String title, String subtitle,
                              String status, String visibility, boolean masked, String href,
                              List<Backlink> backlinks) {
    }

    public record DecisionContext(UUID id, String title, String summary, String projectKey,
                                  String status, String visibility, Instant decidedAt,
                                  String href, List<ResolvedRef> links) {
    }

    @Transactional(readOnly = true)
    public List<ResolvedRef> resolveForHuman(UUID userId, UUID workspaceId,
                                             List<RefVisibility.RefKey> refs,
                                             boolean includeBacklinks) {
        return resolveForActor(visibility.human(userId, workspaceId), workspaceId,
                refs, includeBacklinks);
    }

    /** Internal Agent read path; callers must supply the bound principal, never a guessed owner. */
    @Transactional(readOnly = true)
    public List<ResolvedRef> resolveForAgent(UUID principalId, UUID workspaceId,
                                             List<RefVisibility.RefKey> refs,
                                             boolean includeBacklinks) {
        return resolveForActor(visibility.agent(principalId, workspaceId), workspaceId,
                refs, includeBacklinks);
    }

    @Transactional(readOnly = true)
    public List<DecisionContext> decisionContextForHuman(UUID userId, UUID workspaceId,
                                                         String projectKey) {
        return decisionContext(visibility.human(userId, workspaceId), workspaceId, projectKey);
    }

    /** Agent context is limited to effective decisions visible through the owner's human read. */
    @Transactional(readOnly = true)
    public List<DecisionContext> decisionContextForAgent(UUID principalId, UUID workspaceId,
                                                         String projectKey) {
        return decisionContext(visibility.agent(principalId, workspaceId), workspaceId,
                projectKey);
    }

    private List<ResolvedRef> resolveForActor(RefVisibility.Actor actor, UUID workspaceId,
                                              List<RefVisibility.RefKey> refs,
                                              boolean includeBacklinks) {
        List<RefVisibility.RefKey> normalized = normalize(refs);
        List<ResolvedRef> resolved = new ArrayList<>();
        for (RefVisibility.RefKey ref : normalized) {
            visibility.resolve(actor, workspaceId, ref).ifPresent(target -> {
                List<Backlink> links = includeBacklinks
                        ? backlinks(actor, workspaceId, target)
                        : List.of();
                resolved.add(toResolved(workspaceId, target, links));
            });
        }
        return List.copyOf(resolved);
    }

    private List<DecisionContext> decisionContext(RefVisibility.Actor actor, UUID workspaceId,
                                                  String projectKey) {
        String project = projectKey == null || projectKey.isBlank() ? null : projectKey.trim();
        List<DecisionService.DecisionView> rows = decisions.list(
                actor.workspaceUserId(), workspaceId, null).stream()
                .filter(row -> CollabDecision.STATUS_EFFECTIVE.equals(row.status()))
                .filter(row -> project == null || project.equals(row.projectKey()))
                .toList();

        LinkedHashSet<RefVisibility.RefKey> refs = new LinkedHashSet<>();
        for (DecisionService.DecisionView row : rows) {
            for (DecisionService.RefView ref : row.refs()) {
                if (visibility.allowsEdge("decision", ref.type())) {
                    refs.add(new RefVisibility.RefKey(ref.type(), ref.id()));
                }
            }
        }
        Map<String, ResolvedRef> resolved = new LinkedHashMap<>();
        for (ResolvedRef ref : resolveForActor(actor, workspaceId,
                new ArrayList<>(refs), false)) {
            resolved.put(key(ref.type(), ref.id()), ref);
        }

        List<DecisionContext> context = new ArrayList<>();
        for (DecisionService.DecisionView row : rows) {
            List<ResolvedRef> links = row.refs().stream()
                    .map(ref -> resolved.get(key(ref.type(), ref.id())))
                    .filter(ref -> ref != null)
                    .toList();
            context.add(new DecisionContext(row.id(), row.title(), row.summary(),
                    row.projectKey(), row.status(), row.visibility(), row.decidedAt(),
                    href("decision", workspaceId, row.id().toString()), links));
        }
        return List.copyOf(context);
    }

    private List<Backlink> backlinks(RefVisibility.Actor actor, UUID workspaceId,
                                     RefVisibility.Target target) {
        String typed = refJson("type", target.type(), target.id().toString());
        String legacy = refJson("kind", target.type(), target.id().toString());
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("workspaceId", workspaceId)
                .addValue("typed", typed)
                .addValue("legacy", legacy);
        String sql = """
                SELECT source_type, source_id
                FROM (
                    SELECT 'task' AS source_type, t.id AS source_id, t.updated_at AS touched_at
                    FROM workspace_tasks t
                    WHERE t.workspace_id = :workspaceId
                      AND (t.refs @> CAST(:typed AS jsonb)
                           OR t.refs @> CAST(:legacy AS jsonb))
                    UNION ALL
                    SELECT 'calendar', c.id, c.updated_at
                    FROM calendar_events c
                    WHERE c.workspace_id = :workspaceId
                      AND (c.refs @> CAST(:typed AS jsonb)
                           OR c.refs @> CAST(:legacy AS jsonb))
                    UNION ALL
                    SELECT 'announcement', a.id, a.created_at
                    FROM announcements a
                    WHERE (a.workspace_id = :workspaceId
                           OR (a.workspace_id IS NULL AND a.visibility = 'instance'))
                      AND (a.refs @> CAST(:typed AS jsonb)
                           OR a.refs @> CAST(:legacy AS jsonb))
                    UNION ALL
                    SELECT 'decision', d.id, d.updated_at
                    FROM collab_decisions d
                    WHERE d.workspace_id = :workspaceId
                      AND (d.refs @> CAST(:typed AS jsonb)
                           OR d.refs @> CAST(:legacy AS jsonb))
                ) AS edges
                ORDER BY touched_at DESC, source_type, source_id
                LIMIT %d
                """.formatted(MAX_BACKLINKS);
        List<RefVisibility.RefKey> candidates = jdbc.query(sql, params,
                (rs, rowNum) -> new RefVisibility.RefKey(
                        rs.getString("source_type"),
                        rs.getObject("source_id", UUID.class).toString()));
        List<Backlink> links = new ArrayList<>();
        for (RefVisibility.RefKey candidate : candidates) {
            if (candidate.type().equals(target.type())
                    && candidate.id().equals(target.id().toString())) {
                continue;
            }
            if (!visibility.allowsEdge(candidate.type(), target.type())) {
                continue;
            }
            visibility.resolve(actor, workspaceId, candidate).ifPresent(source ->
                    links.add(new Backlink(source.type(), source.id().toString(),
                            source.title(), href(source.type(), workspaceId,
                            source.id().toString()))));
        }
        return List.copyOf(links);
    }

    private List<RefVisibility.RefKey> normalize(List<RefVisibility.RefKey> refs) {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        if (refs.size() > MAX_REFS) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "TOO_MANY_REFS",
                    "at most " + MAX_REFS + " refs are allowed");
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        List<RefVisibility.RefKey> normalized = new ArrayList<>();
        for (RefVisibility.RefKey ref : refs) {
            if (ref == null || ref.type() == null || ref.id() == null
                    || ref.type().isBlank() || ref.id().isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REF",
                        "Each ref requires type and id");
            }
            String type = ref.type().trim();
            String id = ref.id().trim();
            if (!visibility.supports(type)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_REF_TYPE",
                        "type must be task|calendar|announcement|decision");
            }
            if (id.length() > 200) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REF",
                        "ref id is too long");
            }
            if (seen.add(type + ":" + id)) {
                normalized.add(new RefVisibility.RefKey(type, id));
            }
        }
        return List.copyOf(normalized);
    }

    private ResolvedRef toResolved(UUID workspaceId, RefVisibility.Target target,
                                   List<Backlink> backlinks) {
        return new ResolvedRef(target.type(), target.id().toString(), target.title(),
                target.subtitle(), target.status(), target.visibility(), target.masked(),
                href(target.type(), workspaceId, target.id().toString()), backlinks);
    }

    private String refJson(String typeKey, String type, String id) {
        ArrayNode array = objectMapper.createArrayNode();
        array.addObject().put(typeKey, type).put("id", id);
        return array.toString();
    }

    private static String href(String type, UUID workspaceId, String id) {
        String workspace = workspaceId.toString();
        return switch (type) {
            case "task" -> "/workspace/" + workspace + "/tasks?taskId=" + id;
            case "calendar" -> "/calendar?workspaceId=" + workspace + "&eventId=" + id;
            case "announcement" ->
                    "/notifications?section=announcements&announcementId=" + id;
            case "decision" ->
                    "/workspace/" + workspace + "/decisions?decisionId=" + id;
            default -> "";
        };
    }

    private static String key(String type, String id) {
        return type + ":" + id;
    }

    @RestController
    @RequestMapping("/api/v1/workspaces/{workspaceId}/refs")
    public static class RefController {

        private final RefResolver resolver;

        public RefController(RefResolver resolver) {
            this.resolver = resolver;
        }

        @PostMapping("/resolve")
        @PreAuthorize("isAuthenticated()")
        @PolicyChecked(atom = "action:read")
        public List<ResolvedRef> resolve(@PathVariable UUID workspaceId,
                                         @RequestBody ResolveRequest request) {
            if (request == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Request body is required");
            }
            return resolver.resolveForHuman(actor(), workspaceId, request.refs(),
                    Boolean.TRUE.equals(request.includeBacklinks()));
        }

        @GetMapping("/decision-context")
        @PreAuthorize("isAuthenticated()")
        @PolicyChecked(atom = "action:read")
        public List<DecisionContext> decisionContext(
                @PathVariable UUID workspaceId,
                @RequestParam(value = "projectKey", required = false) String projectKey) {
            return resolver.decisionContextForHuman(actor(), workspaceId, projectKey);
        }

        private static UUID actor() {
            String userId = TenantContext.getUserId();
            if (userId == null || userId.isBlank()) {
                throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                        "Authentication required");
            }
            try {
                return UUID.fromString(userId);
            } catch (IllegalArgumentException failure) {
                throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                        "Authentication required");
            }
        }
    }
}
