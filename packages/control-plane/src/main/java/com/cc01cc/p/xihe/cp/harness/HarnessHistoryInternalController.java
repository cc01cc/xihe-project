package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.ChatRunReadService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.policy.AtomNames;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Run-scoped Agent read face for imported harness history.
 *
 * <p>The run row is the actor: workspace and owner come from CP, never from a
 * tool argument. Search is metadata-only ({@code contextEligible=false}); the
 * explicit read returns body text and writes a durable audit row before the
 * model receives it. Search requires {@code harness_history.search}; read requires
 * {@code harness_history.read}, both at the run's workspace scope. The
 * private/workspace-shared visibility rule still applies on top.</p>
 */
@RestController
@RequestMapping("/internal/v1/harness/runs/{runId}/history")
public class HarnessHistoryInternalController {

    private final ChatRunReadService runs;
    private final HarnessHistoryCatalogService catalog;
    private final RequesterAuthority requesterAuthority;
    private final AuditLogger audit;

    public HarnessHistoryInternalController(
            ChatRunReadService runs,
            HarnessHistoryCatalogService catalog,
            RequesterAuthority requesterAuthority,
            AuditLogger audit) {
        this.runs = runs;
        this.catalog = catalog;
        this.requesterAuthority = requesterAuthority;
        this.audit = audit;
    }

    @GetMapping("/search")
    @PolicyChecked(atom = "action:harness_history.search")
    public HarnessHistoryController.SearchResponse search(
            @PathVariable String runId,
            @RequestParam String q,
            @RequestParam(required = false) String sourceKind,
            @RequestParam(defaultValue = "20") int limit) {
        RunActor actor = actor(runId, ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH);
        if (q == null || q.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "HARNESS_HISTORY_QUERY_REQUIRED", "A search query is required");
        }
        var hits = catalog.search(
                actor.workspaceId(), actor.ownerPrincipalId(), q, sourceKind, limit);
        audit.record(runId, "harness_history_search", "search",
                "hits=" + hits.size(), actor.workspaceId().toString(),
                actor.ownerPrincipalId());
        return new HarnessHistoryController.SearchResponse(false, false, hits);
    }

    @GetMapping("/sessions/{sessionId}")
    @PolicyChecked(atom = "action:harness_history.read")
    public InternalReadResponse read(
            @PathVariable String runId,
            @PathVariable String sessionId,
            @RequestParam(defaultValue = "true") boolean includeDsh) {
        RunActor actor = actor(runId, ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ);
        UUID session = uuid(sessionId, "sessionId");
        HarnessHistoryCatalogService.SessionDetailView detail = catalog
                .detail(actor.workspaceId(), session, actor.ownerPrincipalId(), includeDsh)
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND,
                        "HARNESS_SESSION_NOT_FOUND",
                        "Imported harness session not found"));
        audit.recordDurableChange(
                actor.ownerPrincipalId(),
                actor.workspaceId().toString(),
                "harness_history_read",
                "harness_session",
                session.toString(),
                "sourceKind=" + detail.session().sourceKind()
                        + " formatVersion=" + detail.session().formatVersion()
                        + " completeness=" + detail.session().completeness()
                        + " events=" + detail.events().size());
        return new InternalReadResponse(true, true, detail);
    }

    private RunActor actor(String runId, String requiredAtom) {
        UUID id = uuid(runId, "runId");
        ChatRun run = runs.findRun(id);
        if (run == null) {
            throw new CpApiException(
                    HttpStatus.NOT_FOUND, "HARNESS_RUN_NOT_FOUND", "Run not found");
        }
        if (run.getWorkspaceId() == null || run.getWorkspaceId().isBlank()) {
            throw new CpApiException(HttpStatus.FORBIDDEN,
                    "HARNESS_WORKSPACE_REQUIRED",
                    "Imported history is workspace-scoped; this run has no workspace");
        }
        UUID workspaceId = uuid(run.getWorkspaceId(), "workspaceId");
        String owner = run.getUserId();
        if (owner == null || owner.isBlank()) {
            throw new CpApiException(HttpStatus.FORBIDDEN,
                    "HARNESS_OWNER_REQUIRED", "Run has no acting user");
        }
        boolean allowed;
        try {
            allowed = requesterAuthority.holdsActionAtom(
                    UUID.fromString(owner), requiredAtom, workspaceId);
        } catch (IllegalArgumentException error) {
            allowed = false;
        }
        if (!allowed) {
            String canonical = AtomNames.action(requiredAtom);
            Map<String, Object> missingAtom = new LinkedHashMap<>();
            missingAtom.put("actionClass", canonical);
            missingAtom.put("resource", "harness:history");
            missingAtom.put("reason", "harness_history_atom_not_held");
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Access denied: harness history requires " + canonical)
                    .withExtra(Map.of("missingAtom", missingAtom, "missingLevel", -1));
        }
        return new RunActor(workspaceId, owner);
    }

    private static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "INVALID_" + field.toUpperCase(java.util.Locale.ROOT),
                    field + " must be a UUID", error);
        }
    }

    private record RunActor(UUID workspaceId, String ownerPrincipalId) {
    }

    public record InternalReadResponse(
            boolean contextEligible,
            boolean isInjected,
            HarnessHistoryCatalogService.SessionDetailView detail) {
    }
}
