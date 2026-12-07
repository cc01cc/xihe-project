package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/** Human read face for imported harness history. */
@RestController
@RequestMapping("/api/v1/harness/history")
public class HarnessHistoryController {

    private final HarnessHistoryCatalogService catalog;
    private final RequesterAuthority requesterAuthority;

    public HarnessHistoryController(
            HarnessHistoryCatalogService catalog,
            RequesterAuthority requesterAuthority) {
        this.catalog = catalog;
        this.requesterAuthority = requesterAuthority;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:harness_history.search")
    public HarnessHistoryCatalogService.CatalogView browse(
            @RequestParam(required = false) String sourceKind,
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) String role,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "100") int limit) {
        requireAtom(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH);
        return catalog.browse(
                workspaceId(),
                actor(),
                new HarnessHistoryCatalogService.BrowseFilter(
                        sourceKind, project, instant(from, "from"), instant(to, "to"),
                        role, q, limit));
    }

    @GetMapping("/sessions/{sessionId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:harness_history.read")
    public HarnessHistoryCatalogService.SessionDetailView session(
            @PathVariable String sessionId,
            @RequestParam(defaultValue = "true") boolean includeDsh) {
        requireAtom(ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ);
        return catalog.detail(
                        workspaceId(), uuid(sessionId, "sessionId"), actor(), includeDsh)
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND,
                        "HARNESS_SESSION_NOT_FOUND",
                        "Imported harness session not found"));
    }

    @GetMapping("/search")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:harness_history.search")
    public SearchResponse search(
            @RequestParam String q,
            @RequestParam(required = false) String sourceKind,
            @RequestParam(defaultValue = "20") int limit) {
        requireAtom(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH);
        if (q == null || q.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "HARNESS_HISTORY_QUERY_REQUIRED", "A search query is required");
        }
        return new SearchResponse(
                false,
                false,
                catalog.search(workspaceId(), actor(), q, sourceKind, limit));
    }

    @GetMapping("/detections")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:harness_history.search")
    public HarnessHistoryCatalogService.DetectionPage detections(
            @RequestParam(required = false) String sourceKind,
            @RequestParam(defaultValue = "50") int limit) {
        requireAtom(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH);
        return catalog.detections(workspaceId(), actor(), sourceKind, limit);
    }

    private void requireAtom(String atom) {
        requesterAuthority.requireActionAtom(atom);
    }

    private static UUID workspaceId() {
        String value = TenantContext.getWorkspaceId();
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "WORKSPACE_CONTEXT_REQUIRED", "Workspace context is required");
        }
        return uuid(value, "workspaceId");
    }

    private static String actor() {
        String value = TenantContext.getUserId();
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        return value;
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

    private static Instant instant(String value, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "INVALID_" + field.toUpperCase(java.util.Locale.ROOT),
                    field + " must be an ISO-8601 instant", error);
        }
    }

    public record SearchResponse(
            boolean contextEligible,
            boolean isInjected,
            java.util.List<HarnessHistoryCatalogService.SearchHitView> hits) {
    }
}
