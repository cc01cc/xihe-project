package com.cc01cc.p.xihe.cp.mcp;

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
 * task-1493 / tool-and-mcp-design §7: one entry of the instance-level MCP registry.
 *
 * <p>This is NOT the workspace-scoped carrier ({@code mcp_remote_servers} /
 * {@code mcp_stdio_servers}): design §3 makes the instance the only registration point, so the row
 * has no {@code workspace_id}. Workspaces inherit the enabled subset by default and keep their own
 * close-list (phase 2); nothing here changes the existing workspace execution path yet.</p>
 *
 * <p>{@code credentialId} references the existing {@code credentials} row (never a second secret
 * store). {@code credentialScope} is written as {@code instance} in the MVP but the column already
 * admits {@code workspace}/{@code user}, so the future layered resolution
 * (instance -&gt; workspace -&gt; user) needs no migration of this table.</p>
 */
@Entity
@Table(name = "mcp_instance_servers")
public class InstanceMcpServer {

    public static final String TRANSPORT_HTTP = "http";
    public static final String TRANSPORT_SSE = "sse";
    public static final String TRANSPORT_STDIO = "stdio";

    public static final String SCOPE_INSTANCE = "instance";
    public static final String SCOPE_WORKSPACE = "workspace";
    public static final String SCOPE_USER = "user";

    @Id
    @Column(columnDefinition = "uuid")
    private UUID id;

    @Column(nullable = false, length = 255)
    private String name;

    @Column(nullable = false, length = 16)
    private String transport = TRANSPORT_HTTP;

    /** Remote endpoint (http/sse) or the stdio command line. Wire field name is {@code url}. */
    @Column(length = 512)
    private String endpoint;

    @Column(nullable = false)
    private boolean enabled = true;

    /** NULL = every tool the server exposes is allowed; empty array is normalised to NULL. */
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "tool_allowlist", columnDefinition = "text array")
    private String[] toolAllowlist;

    @Column(name = "credential_id", columnDefinition = "uuid")
    private UUID credentialId;

    @Column(name = "credential_scope", nullable = false, length = 16)
    private String credentialScope = SCOPE_INSTANCE;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public InstanceMcpServer() {}

    public InstanceMcpServer(String name, String transport, String endpoint) {
        this.name = name;
        this.transport = transport;
        this.endpoint = endpoint;
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        Instant now = Instant.now();
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getTransport() { return transport; }
    public void setTransport(String transport) { this.transport = transport; }

    public String getEndpoint() { return endpoint; }
    public void setEndpoint(String endpoint) { this.endpoint = endpoint; }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String[] getToolAllowlist() { return toolAllowlist; }
    public void setToolAllowlist(String[] toolAllowlist) { this.toolAllowlist = toolAllowlist; }

    public UUID getCredentialId() { return credentialId; }
    public void setCredentialId(UUID credentialId) { this.credentialId = credentialId; }

    public String getCredentialScope() { return credentialScope; }
    public void setCredentialScope(String credentialScope) { this.credentialScope = credentialScope; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
