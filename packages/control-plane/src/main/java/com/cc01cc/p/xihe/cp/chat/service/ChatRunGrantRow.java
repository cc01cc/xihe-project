package com.cc01cc.p.xihe.cp.chat.service;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/**
 * task-2207: the grant a Run was admitted with. Runtime reads this row, never the live Session —
 * an edit that lands while a Run is in flight cannot change what that Run may call.
 */
@Entity
@Table(name = "chat_run_grants")
public class ChatRunGrantRow {

    @Id
    @Column(name = "run_id", columnDefinition = "uuid")
    private UUID runId;

    @Column(name = "session_id", nullable = false, columnDefinition = "uuid")
    private UUID sessionId;

    @Column(name = "revision", nullable = false)
    private long revision;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "grant_document", nullable = false, columnDefinition = "jsonb")
    private JsonNode grantDocument;

    @Column(name = "frozen_at", nullable = false)
    private Instant frozenAt = Instant.now();

    public UUID getRunId() { return runId; }
    public void setRunId(UUID runId) { this.runId = runId; }

    public UUID getSessionId() { return sessionId; }
    public void setSessionId(UUID sessionId) { this.sessionId = sessionId; }

    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }

    public JsonNode getGrantDocument() { return grantDocument; }
    public void setGrantDocument(JsonNode grantDocument) { this.grantDocument = grantDocument; }

    public Instant getFrozenAt() { return frozenAt; }
    public void setFrozenAt(Instant frozenAt) { this.frozenAt = frozenAt; }
}
