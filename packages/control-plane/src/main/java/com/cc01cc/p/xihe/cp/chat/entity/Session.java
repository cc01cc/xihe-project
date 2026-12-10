package com.cc01cc.p.xihe.cp.chat.entity;

import com.cc01cc.p.xihe.cp.persistence.entity.UuidStringConverter;

import tools.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "sessions")
public class Session {

    public static final String KIND_SPAWN = "spawn";
    public static final String KIND_FORK = "fork";
    /** D-1982: per-run minimal root set (read roots stay read; unneeded roots are dropped). */
    public static final String ISOLATION_SCOPED = "scoped";
    /** D-1982: today's behaviour — the whole workspace is granted at write. */
    public static final String ISOLATION_WORKSPACE = "workspace";

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "workspace_id", nullable = true, length = 36)
    @Convert(converter = UuidStringConverter.class)
    private String workspaceId;

    /**
     * task-2088: optional Session override of the Workspace default working root. {@code null}
     * means "inherit the Workspace default at each Run admission".
     */
    @Column(name = "working_root_id", columnDefinition = "uuid")
    private UUID workingRootId;

    @Column(name = "user_id", nullable = false, length = 36)
    @Convert(converter = UuidStringConverter.class)
    private String userId;

    @Column(name = "context_template_layer", length = 16)
    private String contextTemplateLayer;

    @Column(name = "context_template_id", columnDefinition = "uuid")
    private UUID contextTemplateId;

    @Column(name = "context_template_version")
    private Integer contextTemplateVersion;

    /**
     * PLAN-0646 MVP (D-671): the conversation thread this Session belongs to. Nullable on purpose —
     * existing Sessions keep today's behaviour (V1/V6); thread-scoped sessions are attached through
     * {@code POST /api/v1/conversation-threads/{id}/sessions}.
     */
    @Column(name = "conversation_thread_id", columnDefinition = "uuid")
    private UUID conversationThreadId;

    @Column(length = 255)
    private String title;

    @Column(name = "model_provider", length = 50)
    private String modelProvider;

    @Column(name = "model_name", length = 100)
    private String modelName;

    @Column(name = "provider_connection_id", length = 36)
    @Convert(converter = UuidStringConverter.class)
    private String providerConnectionId;

    @Column(name = "connection_revision")
    private Long connectionRevision;

    @Column(name = "spawned_from_session_id", columnDefinition = "uuid")
    private UUID spawnedFromSessionId;

    @Column(name = "spawned_from_run_id", columnDefinition = "uuid")
    private UUID spawnedFromRunId;

    @Column(name = "spawned_at")
    private Instant spawnedAt;

    @Column(name = "kind", length = 16)
    private String kind;

    /**
     * Explicit session-scoped approval mode. {@code null} inherits the workspace
     * {@code approval-policy.mode}; only {@code manual} / {@code auto} may be stored (V24 CHECK).
     * It is independent of member permission atoms and has no permission-tier derivation.
     */
    @Column(name = "approval_mode", length = 16)
    private String approvalMode;

    /**
     * D-1982 (V232): the MXC isolation mode this Session's <b>next</b> Run freezes. Existing rows
     * default to {@code workspace}; a change here never rewrites an in-flight Run's snapshot.
     */
    @Column(name = "isolation_mode", nullable = false, length = 16)
    private String isolationMode = ISOLATION_WORKSPACE;

    @Column(nullable = false)
    private boolean archived;

    /**
     * PLAN-0409 design #22 durable delete-intent barrier (V47): set inside the
     * short locking precheck of Session DELETE, blocks fork claims and mutation
     * guards until the row is physically removed. Irreversible, no undo.
     */
    @Column(name = "delete_requested_at")
    private Instant deleteRequestedAt;

    /**
     * DEV-017 §3: the frozen session configuration document written at creation. Session reads
     * return this column; they never re-resolve the upper layers.
     *
     * <p>NOT NULL from V208: every Session creation path writes one, and task-1521 derives the run
     * freeze from this column, so a NULL here would become a special case on the run side.</p>
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "config_snapshot", nullable = false, columnDefinition = "jsonb")
    private JsonNode configSnapshot;


    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public Session() {}

    public Session(String workspaceId, String userId, String title) {
        this.workspaceId = workspaceId;
        this.userId = userId;
        this.title = title;
    }

    @PrePersist
    protected void onCreate() {
        createdAt = Instant.now();
        updatedAt = Instant.now();
    }

    /**
     * PLAN-0410 spec §7: the Session root Branch must exist in the same CP
     * transaction as the Session row — one hook covers every Session creation
     * entry (create/import/upload/Agent spawn).
     */
    @PostPersist
    protected void onCreated() {
        if (id != null) {
            RootBranchBinder.ensureRootBranchId(id.toString());
        }
    }


    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public String getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }

    public UUID getWorkingRootId() { return workingRootId; }
    public void setWorkingRootId(UUID workingRootId) { this.workingRootId = workingRootId; }

    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }

    public String getContextTemplateLayer() { return contextTemplateLayer; }
    public void setContextTemplateLayer(String contextTemplateLayer) { this.contextTemplateLayer = contextTemplateLayer; }
    public UUID getContextTemplateId() { return contextTemplateId; }
    public void setContextTemplateId(UUID contextTemplateId) { this.contextTemplateId = contextTemplateId; }
    public Integer getContextTemplateVersion() { return contextTemplateVersion; }
    public void setContextTemplateVersion(Integer contextTemplateVersion) { this.contextTemplateVersion = contextTemplateVersion; }

    public UUID getConversationThreadId() { return conversationThreadId; }
    public void setConversationThreadId(UUID conversationThreadId) { this.conversationThreadId = conversationThreadId; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getModelProvider() { return modelProvider; }
    public void setModelProvider(String modelProvider) { this.modelProvider = modelProvider; }

    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }

    public String getProviderConnectionId() { return providerConnectionId; }
    public void setProviderConnectionId(String providerConnectionId) { this.providerConnectionId = providerConnectionId; }

    public Long getConnectionRevision() { return connectionRevision; }
    public void setConnectionRevision(Long connectionRevision) { this.connectionRevision = connectionRevision; }

    public UUID getSpawnedFromSessionId() { return spawnedFromSessionId; }
    public void setSpawnedFromSessionId(UUID spawnedFromSessionId) { this.spawnedFromSessionId = spawnedFromSessionId; }

    public UUID getSpawnedFromRunId() { return spawnedFromRunId; }
    public void setSpawnedFromRunId(UUID spawnedFromRunId) { this.spawnedFromRunId = spawnedFromRunId; }

    public Instant getSpawnedAt() { return spawnedAt; }
    public void setSpawnedAt(Instant spawnedAt) { this.spawnedAt = spawnedAt; }
    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }

    public String getApprovalMode() { return approvalMode; }
    public void setApprovalMode(String approvalMode) { this.approvalMode = approvalMode; }

    public String getIsolationMode() { return isolationMode; }
    public void setIsolationMode(String isolationMode) { this.isolationMode = isolationMode; }

    public boolean isArchived() { return archived; }
    public void setArchived(boolean archived) { this.archived = archived; }

    public JsonNode getConfigSnapshot() { return configSnapshot; }
    public void setConfigSnapshot(JsonNode configSnapshot) { this.configSnapshot = configSnapshot; }

    public Instant getDeleteRequestedAt() { return deleteRequestedAt; }
    public void setDeleteRequestedAt(Instant deleteRequestedAt) { this.deleteRequestedAt = deleteRequestedAt; }


    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }

}

