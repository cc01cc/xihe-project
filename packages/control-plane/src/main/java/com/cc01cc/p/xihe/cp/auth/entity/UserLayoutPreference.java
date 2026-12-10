package com.cc01cc.p.xihe.cp.auth.entity;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1867: durable layout preferences for one user at global or workspace scope.
 *
 * <p>Only widths, ordering, pinned panel views, and the one-time layout hint live here.
 * Browser-tab view state (open tabs, active tab, collapsed state) stays in sessionStorage
 * and is never persisted across tabs.</p>
 */
@Entity
@Table(name = "user_layout_preferences")
public class UserLayoutPreference {

    public static final String SCOPE_GLOBAL = "global";
    public static final String SCOPE_WORKSPACE = "workspace";
    public static final int CURRENT_SCHEMA_VERSION = 1;

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "user_id", nullable = false, columnDefinition = "uuid")
    private UUID userId;

    @Column(name = "scope_kind", nullable = false, length = 16)
    private String scopeKind;

    @Column(name = "workspace_id", columnDefinition = "uuid")
    private UUID workspaceId;

    @Column(name = "nav_width")
    private Integer navWidth;

    @Column(name = "tree_width")
    private Integer treeWidth;

    @Column(name = "dock_width")
    private Integer dockWidth;

    @Column(name = "org_tree_width")
    private Integer orgTreeWidth;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "session_order", nullable = false, columnDefinition = "jsonb")
    private JsonNode sessionOrder = JsonNodeFactory.instance.arrayNode();

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "pinned_panel_views", nullable = false, columnDefinition = "jsonb")
    private JsonNode pinnedPanelViews = JsonNodeFactory.instance.arrayNode();

    @Column(name = "main_floor_hint_shown", nullable = false)
    private boolean mainFloorHintShown;

    @Column(name = "schema_version", nullable = false)
    private int schemaVersion = CURRENT_SCHEMA_VERSION;

    @Column(nullable = false)
    private long revision = 1L;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected UserLayoutPreference() {}

    public static UserLayoutPreference create(UUID userId, String scopeKind, UUID workspaceId) {
        UserLayoutPreference row = new UserLayoutPreference();
        row.id = UUID.randomUUID();
        row.userId = userId;
        row.scopeKind = scopeKind;
        row.workspaceId = workspaceId;
        row.schemaVersion = CURRENT_SCHEMA_VERSION;
        row.revision = 1L;
        Instant now = Instant.now();
        row.createdAt = now;
        row.updatedAt = now;
        row.sessionOrder = JsonNodeFactory.instance.arrayNode();
        row.pinnedPanelViews = JsonNodeFactory.instance.arrayNode();
        return row;
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (sessionOrder == null) {
            sessionOrder = JsonNodeFactory.instance.arrayNode();
        }
        if (pinnedPanelViews == null) {
            pinnedPanelViews = JsonNodeFactory.instance.arrayNode();
        }
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }

    public String getScopeKind() { return scopeKind; }
    public void setScopeKind(String scopeKind) { this.scopeKind = scopeKind; }

    public UUID getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }

    public Integer getNavWidth() { return navWidth; }
    public void setNavWidth(Integer navWidth) { this.navWidth = navWidth; }

    public Integer getTreeWidth() { return treeWidth; }
    public void setTreeWidth(Integer treeWidth) { this.treeWidth = treeWidth; }

    public Integer getDockWidth() { return dockWidth; }
    public void setDockWidth(Integer dockWidth) { this.dockWidth = dockWidth; }

    public Integer getOrgTreeWidth() { return orgTreeWidth; }
    public void setOrgTreeWidth(Integer orgTreeWidth) { this.orgTreeWidth = orgTreeWidth; }

    public JsonNode getSessionOrder() { return sessionOrder; }
    public void setSessionOrder(JsonNode sessionOrder) { this.sessionOrder = sessionOrder; }

    public JsonNode getPinnedPanelViews() { return pinnedPanelViews; }
    public void setPinnedPanelViews(JsonNode pinnedPanelViews) { this.pinnedPanelViews = pinnedPanelViews; }

    public boolean isMainFloorHintShown() { return mainFloorHintShown; }
    public void setMainFloorHintShown(boolean mainFloorHintShown) {
        this.mainFloorHintShown = mainFloorHintShown;
    }

    public int getSchemaVersion() { return schemaVersion; }
    public void setSchemaVersion(int schemaVersion) { this.schemaVersion = schemaVersion; }

    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
