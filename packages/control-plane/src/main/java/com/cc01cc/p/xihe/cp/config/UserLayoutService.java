package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.entity.UserLayoutPreference;
import com.cc01cc.p.xihe.cp.auth.repository.UserLayoutPreferenceRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * task-1867: durable user layout preferences.
 *
 * <p>The row is a single source of truth for a user's widths, standalone session ordering,
 * pinned panel views and the one-time main-floor hint. It deliberately carries no open/active
 * tab state: that is per browser tab (task-1868).</p>
 */
@Service
public class UserLayoutService {

    /** One user preference row; {@code revision=0} means "the default layout, no row yet". */
    public record LayoutView(
            String scope,
            String workspaceId,
            Integer navWidth,
            Integer treeWidth,
            Integer dockWidth,
            Integer orgTreeWidth,
            List<String> sessionOrder,
            List<String> pinnedPanelViews,
            boolean mainFloorHintShown,
            int schemaVersion,
            long revision) {}

    /** Only changed fields are non-null. {@code expectedRevision} is mandatory for a write. */
    public record LayoutPatch(
            Long expectedRevision,
            Integer navWidth,
            Integer treeWidth,
            Integer dockWidth,
            Integer orgTreeWidth,
            List<String> sessionOrder,
            List<String> pinnedPanelViews,
            Boolean mainFloorHintShown) {}

    private final UserLayoutPreferenceRepository repository;
    private final WorkspaceService workspaces;

    public UserLayoutService(UserLayoutPreferenceRepository repository, WorkspaceService workspaces) {
        this.repository = repository;
        this.workspaces = workspaces;
    }

    @Transactional(readOnly = true)
    public LayoutView getGlobal(UUID userId) {
        return repository.findGlobal(userId)
                .map(this::toView)
                .orElseGet(() -> defaultView(UserLayoutPreference.SCOPE_GLOBAL, null));
    }

    @Transactional(readOnly = true)
    public LayoutView getWorkspace(UUID userId, UUID workspaceId) {
        requireAccessibleWorkspace(workspaceId, userId);
        return repository.findWorkspace(userId, workspaceId)
                .map(this::toView)
                .orElseGet(() -> defaultView(UserLayoutPreference.SCOPE_WORKSPACE, workspaceId));
    }

    @Transactional
    public LayoutView patchGlobal(UUID userId, LayoutPatch patch) {
        UserLayoutPreference existing = repository.findGlobal(userId).orElse(null);
        return apply(existing, userId, UserLayoutPreference.SCOPE_GLOBAL, null, patch);
    }

    @Transactional
    public LayoutView patchWorkspace(UUID userId, UUID workspaceId, LayoutPatch patch) {
        requireAccessibleWorkspace(workspaceId, userId);
        UserLayoutPreference existing = repository.findWorkspace(userId, workspaceId).orElse(null);
        return apply(existing, userId, UserLayoutPreference.SCOPE_WORKSPACE, workspaceId, patch);
    }

    private LayoutView apply(UserLayoutPreference existing, UUID userId,
                             String scope, UUID workspaceId, LayoutPatch patch) {
        if (patch == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request body is required");
        }
        if (patch.expectedRevision() == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "expectedRevision is required");
        }
        boolean exists = existing != null;
        long storedRevision = exists ? existing.getRevision() : 0L;
        if (patch.expectedRevision() != storedRevision) {
            throw conflict(storedRevision);
        }

        Integer navWidth = patch.navWidth() != null ? nonNegative(patch.navWidth(), "navWidth")
                : exists ? existing.getNavWidth() : null;
        Integer treeWidth = patch.treeWidth() != null ? nonNegative(patch.treeWidth(), "treeWidth")
                : exists ? existing.getTreeWidth() : null;
        Integer dockWidth = patch.dockWidth() != null ? nonNegative(patch.dockWidth(), "dockWidth")
                : exists ? existing.getDockWidth() : null;
        Integer orgTreeWidth =
                patch.orgTreeWidth() != null ? nonNegative(patch.orgTreeWidth(), "orgTreeWidth")
                        : exists ? existing.getOrgTreeWidth() : null;
        JsonNode sessionOrder = patch.sessionOrder() != null
                ? toJsonArray(patch.sessionOrder(), "sessionOrder")
                : exists ? existing.getSessionOrder() : JsonNodeFactory.instance.arrayNode();
        JsonNode pinnedPanelViews = patch.pinnedPanelViews() != null
                ? toJsonArray(patch.pinnedPanelViews(), "pinnedPanelViews")
                : exists ? existing.getPinnedPanelViews() : JsonNodeFactory.instance.arrayNode();
        boolean hint = patch.mainFloorHintShown() != null
                ? patch.mainFloorHintShown() : exists && existing.isMainFloorHintShown();

        if (!exists) {
            UserLayoutPreference row = UserLayoutPreference.create(userId, scope, workspaceId);
            row.setNavWidth(navWidth);
            row.setTreeWidth(treeWidth);
            row.setDockWidth(dockWidth);
            row.setOrgTreeWidth(orgTreeWidth);
            row.setSessionOrder(sessionOrder);
            row.setPinnedPanelViews(pinnedPanelViews);
            row.setMainFloorHintShown(hint);
            return toView(repository.saveAndFlush(row));
        }
        int changed = repository.casUpdate(existing.getId(), patch.expectedRevision(),
                navWidth, treeWidth, dockWidth, orgTreeWidth,
                sessionOrder, pinnedPanelViews, hint,
                UserLayoutPreference.CURRENT_SCHEMA_VERSION, Instant.now());
        if (changed == 0) {
            throw conflict(repository.findById(existing.getId())
                    .map(UserLayoutPreference::getRevision).orElse(storedRevision));
        }
        return repository.findById(existing.getId()).map(this::toView).orElseThrow();
    }

    private void requireAccessibleWorkspace(UUID workspaceId, UUID userId) {
        workspaces.requireAccessibleWorkspace(workspaceId.toString(), userId.toString());
    }

    private static Integer nonNegative(Integer value, String field) {
        if (value < 0) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " must be >= 0");
        }
        return value;
    }

    private static JsonNode toJsonArray(List<String> values, String field) {
        List<String> sanitized = new ArrayList<>();
        for (String value : values == null ? List.<String>of() : values) {
            if (value == null || value.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        field + " entries must be non-blank strings");
            }
            if (!sanitized.contains(value)) {
                sanitized.add(value);
            }
        }
        return JsonNodeFactory.instance.arrayNode().addAll(
                sanitized.stream().map(JsonNodeFactory.instance::textNode).toList());
    }

    private static CpApiException conflict(long currentRevision) {
        return new CpApiException(HttpStatus.CONFLICT, "LAYOUT_REVISION_CONFLICT",
                "Layout revision is stale; current revision is " + currentRevision)
                .withExtra(java.util.Map.of("currentRevision", currentRevision));
    }

    private LayoutView toView(UserLayoutPreference row) {
        return new LayoutView(
                row.getScopeKind(),
                row.getWorkspaceId() == null ? null : row.getWorkspaceId().toString(),
                row.getNavWidth(),
                row.getTreeWidth(),
                row.getDockWidth(),
                row.getOrgTreeWidth(),
                strings(row.getSessionOrder()),
                strings(row.getPinnedPanelViews()),
                row.isMainFloorHintShown(),
                row.getSchemaVersion(),
                row.getRevision());
    }

    private static List<String> strings(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        node.forEach(item -> {
            if (item.isTextual()) {
                out.add(item.asText());
            }
        });
        return out;
    }

    private static LayoutView defaultView(String scope, UUID workspaceId) {
        return new LayoutView(scope, workspaceId == null ? null : workspaceId.toString(),
                null, null, null, null, List.of(), List.of(), false,
                UserLayoutPreference.CURRENT_SCHEMA_VERSION, 0L);
    }
}
