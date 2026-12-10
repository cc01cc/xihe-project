package com.cc01cc.p.xihe.cp.workspace.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1651: a durable collaboration announcement. The row is a content object, never an
 * {@code inbox} notice: inbox rows are derived session-terminal pointers, while an announcement is
 * addressed by {@code GET /api/v1/announcements} and carries its body in the database.
 *
 * <p>The four channels are a closed vocabulary ({@code broadcast/discussion/system/incident}).
 * Visibility ({@code private/workspace/instance}) and notification intent
 * ({@code none/digest/immediate}) are independent columns on purpose: "everyone may read" does not
 * imply "everyone must be pushed".</p>
 */
@Entity
@Table(name = "announcements")
public class Announcement {

    public static final String CHANNEL_BROADCAST = "broadcast";
    public static final String CHANNEL_DISCUSSION = "discussion";
    public static final String CHANNEL_SYSTEM = "system";
    public static final String CHANNEL_INCIDENT = "incident";

    public static final String VISIBILITY_PRIVATE = "private";
    public static final String VISIBILITY_WORKSPACE = "workspace";
    public static final String VISIBILITY_INSTANCE = "instance";

    public static final String NOTIFY_NONE = "none";
    public static final String NOTIFY_DIGEST = "digest";
    public static final String NOTIFY_IMMEDIATE = "immediate";

    public static final String AUTHOR_HUMAN = "human";
    public static final String AUTHOR_AGENT = "agent";

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    /** Null only for an instance-visible announcement. */
    @Column(name = "workspace_id", columnDefinition = "uuid")
    private UUID workspaceId;

    @Column(name = "channel", nullable = false, length = 16)
    private String channel;

    @Column(name = "title", nullable = false, length = 200)
    private String title;

    @Column(name = "body", nullable = false, columnDefinition = "text")
    private String body;

    @Column(name = "visibility", nullable = false, length = 16)
    private String visibility;

    @Column(name = "notify_mode", nullable = false, length = 16)
    private String notify;

    @Column(name = "author_id", nullable = false, columnDefinition = "uuid")
    private UUID authorId;

    @Column(name = "author_type", nullable = false, length = 16)
    private String authorType;

    /** JSON array of principal strings ({@code <uuid>} = user, {@code agent:<uuid>} = agent). */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "mentions", nullable = false, columnDefinition = "jsonb")
    private String mentions = "[]";

    /** JSON array of {@code {"type","id"}} references; never a task state copy. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "refs", nullable = false, columnDefinition = "jsonb")
    private String refs = "[]";

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public Announcement() {
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public UUID getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }

    public String getChannel() { return channel; }
    public void setChannel(String channel) { this.channel = channel; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getBody() { return body; }
    public void setBody(String body) { this.body = body; }

    public String getVisibility() { return visibility; }
    public void setVisibility(String visibility) { this.visibility = visibility; }

    public String getNotify() { return notify; }
    public void setNotify(String notify) { this.notify = notify; }

    public UUID getAuthorId() { return authorId; }
    public void setAuthorId(UUID authorId) { this.authorId = authorId; }

    public String getAuthorType() { return authorType; }
    public void setAuthorType(String authorType) { this.authorType = authorType; }

    public String getMentions() { return mentions; }
    public void setMentions(String mentions) { this.mentions = mentions; }

    public String getRefs() { return refs; }
    public void setRefs(String refs) { this.refs = refs; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
