package com.cc01cc.p.xihe.cp.chat.entity;

import com.cc01cc.p.xihe.cp.persistence.entity.UuidStringConverter;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "messages")
public class Message {

    /**
     * The wake pipeline hands the woken agent its instruction through the Run's
     * user Message, which used to render in the conversation stream. {@code visibility} is the
     * explicit channel for that distinction — the alternative (marker prefixes on {@code content})
     * was rejected because every read path would have to re-parse untrusted text.
     */
    public static final String VISIBILITY_USER = "user";
    public static final String VISIBILITY_INTERNAL = "internal";

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "session_id", nullable = false, length = 36)
    @Convert(converter = UuidStringConverter.class)
    private String sessionId;

    @Column(name = "run_id", length = 36)
    @Convert(converter = UuidStringConverter.class)
    private String runId;

    /** Durable branch binding (NOT NULL). */
    @Column(name = "branch_id", nullable = false, length = 36)
    @Convert(converter = UuidStringConverter.class)
    private String branchId;


    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private MessageRole role;

    @Column(columnDefinition = "TEXT", nullable = false)
    private String content;

    @Column(name = "attachments", columnDefinition = "TEXT")
    private String attachments;

    /**
     * The reasoning text of this assistant Message, stored verbatim
     * (the Agent already redacted it through {@code StreamingSecretRedactor} before it left
     * the process). Nullable and never backfilled: a row with no reasoning record keeps NULL, and
     * the read side omits the field, exactly like {@link #toolCalls}.
     */
    @Column(name = "reasoning", columnDefinition = "TEXT")
    private String reasoning;

    /** Bounded tool-call snapshot for this assistant Message (JSONB). */
    @Column(name = "tool_calls", columnDefinition = "jsonb")
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    private String toolCalls;

    /**
     * The composer's TO / CC audience for this user Message, as JSONB
     * ({@code {"to":[...],"cc":[...]}} of participant ids). Nullable — a Message written without an
     * audience (and every internal Wake prompt) simply has no delivery record. This is the durable
     * carrier that keeps the audience out of the client's local send-state.
     */
    @Column(name = "delivery", columnDefinition = "jsonb")
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    private String delivery;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** {@code user} (default, rendered in the conversation) or {@code internal} (pipeline only). */
    @Column(name = "visibility", nullable = false, length = 16)
    private String visibility = VISIBILITY_USER;

    /**
     * Durable actor attribution — the session participant that produced this
     * Message. Assistant rows carry the Run's responder participant (resolved once at the single
     * assistant-write point); user rows stay NULL in v1 because the composer's {@code asParticipantId}
     * is a target identity (an AGENT participant), not the author. A row with no attribution keeps
     * NULL: "no attribution" renders no badge, never "unknown" (DEV-032: no UUID on wire).
     */
    @Column(name = "participant_id", columnDefinition = "uuid")
    private UUID participantId;

    public Message() {}

    public Message(String sessionId, MessageRole role, String content) {
        this.sessionId = sessionId;
        this.role = role;
        this.content = content;
    }

    @PrePersist
    protected void onCreate() {
        createdAt = Instant.now();
        if (branchId == null || branchId.isBlank()) {
            branchId = RootBranchBinder.ensureRootBranchId(sessionId);
        }
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }

    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }

    public String getBranchId() { return branchId; }
    public void setBranchId(String branchId) { this.branchId = branchId; }


    public MessageRole getRole() { return role; }
    public void setRole(MessageRole role) { this.role = role; }

    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }

    public String getAttachments() { return attachments; }
    public void setAttachments(String attachments) { this.attachments = attachments; }

    /** Reasoning text of this Message; {@code null} = no record. */
    public String getReasoning() { return reasoning; }
    public void setReasoning(String reasoning) { this.reasoning = reasoning; }

    public String getToolCalls() { return toolCalls; }
    public void setToolCalls(String toolCalls) { this.toolCalls = toolCalls; }

    public String getDelivery() { return delivery; }
    public void setDelivery(String delivery) { this.delivery = delivery; }

    /** The participant that produced this Message; {@code null} = no attribution. */
    public UUID getParticipantId() { return participantId; }
    public void setParticipantId(UUID participantId) { this.participantId = participantId; }

    public String getVisibility() { return visibility; }
    public void setVisibility(String visibility) { this.visibility = visibility; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
