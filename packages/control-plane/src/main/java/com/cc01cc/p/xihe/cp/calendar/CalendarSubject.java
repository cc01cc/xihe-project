package com.cc01cc.p.xihe.cp.calendar;

import tools.jackson.databind.JsonNode;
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

@Entity
@Table(name = "calendars")
public class CalendarSubject {
    public static final String OWNER_HUMAN = "human";
    public static final String OWNER_AGENT = "agent";
    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_ARCHIVED = "archived";
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;
    @Column(name = "owner_principal_kind", nullable = false, length = 16)
    private String ownerPrincipalKind;
    @Column(name = "owner_principal_id", nullable = false, columnDefinition = "uuid")
    private UUID ownerPrincipalId;
    @Column(name = "workspace_id", columnDefinition = "uuid")
    private UUID workspaceId;
    @Column(nullable = false, length = 200)
    private String name;
    @Column(nullable = false, length = 64)
    private String timezone;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "visibility_default", nullable = false, columnDefinition = "jsonb")
    private JsonNode visibilityDefault;
    @Column(nullable = false, length = 16)
    private String status = STATUS_ACTIVE;
    @Column(name = "is_default", nullable = false)
    private boolean defaultCalendar;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    protected CalendarSubject() {
    }
    public static CalendarSubject create() {
        CalendarSubject row = new CalendarSubject();
        row.id = UUID.randomUUID();
        Instant now = Instant.now();
        row.createdAt = now;
        row.updatedAt = now;
        return row;
    }
    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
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
    public record CalendarView(UUID id, String ownerPrincipalKind, UUID ownerPrincipalId,
            UUID workspaceId, String name, String timezone,
            CalendarVisibility.Settings visibilityDefault,
            CalendarVisibility.Settings effectiveVisibility,
            String accessGroup, boolean detailsVisible, boolean writeEvents,
            boolean manageCalendar, boolean cancelEvents, boolean defaultCalendar,
            String status, Instant createdAt, Instant updatedAt) { }
    public CalendarView toView(CalendarVisibility.Settings effectiveVisibility,
            String accessGroup, boolean detailsVisible, boolean writeEvents,
            boolean manageCalendar, boolean cancelEvents,
            CalendarVisibility.Settings visibilityDefaultView) {
        return new CalendarView(id, ownerPrincipalKind, ownerPrincipalId, workspaceId, name,
                timezone, visibilityDefaultView, effectiveVisibility, accessGroup,
                detailsVisible, writeEvents, manageCalendar, cancelEvents, defaultCalendar,
                status, createdAt, updatedAt);
    }
    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public String getOwnerPrincipalKind() { return ownerPrincipalKind; }
    public void setOwnerPrincipalKind(String ownerPrincipalKind) {
        this.ownerPrincipalKind = ownerPrincipalKind;
    }
    public UUID getOwnerPrincipalId() { return ownerPrincipalId; }
    public void setOwnerPrincipalId(UUID ownerPrincipalId) {
        this.ownerPrincipalId = ownerPrincipalId;
    }
    public UUID getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getTimezone() { return timezone; }
    public void setTimezone(String timezone) { this.timezone = timezone; }
    public JsonNode getVisibilityDefault() { return visibilityDefault; }
    public void setVisibilityDefault(JsonNode visibilityDefault) {
        this.visibilityDefault = visibilityDefault == null
                ? null : visibilityDefault.deepCopy();
    }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public boolean isDefaultCalendar() { return defaultCalendar; }
    public void setDefaultCalendar(boolean defaultCalendar) {
        this.defaultCalendar = defaultCalendar;
    }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
