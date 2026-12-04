package com.cc01cc.p.xihe.cp.calendar;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * task-1650: one calendar occurrence, either a planned event or an actual occurrence.
 *
 * <p>The three policy axes stay independent columns by design: availability answers "does this
 * block time", disturbance answers "how may this event interrupt", and agent questions answer
 * "may an Agent ask during this event". They are not a single availability string.</p>
 *
 * <p>An actual row is never inferred from a run, job, file event, or acceptance. Once an actual
 * exists, its {@code actualSource} records provenance rather than admission: a human-authored row
 * without a {@code linkedRunId} stays {@code human_confirmed}, a linked actual stays
 * {@code linked_run}, an Agent observation without a {@code linkedRunId} stays
 * {@code agent_reported}, and a CP-owned system fact stays {@code system_observed}. All four are
 * readable actuals; only {@code human_confirmed} carries
 * {@code confirmedByUserId}/{@code confirmedAt}, because only that source asserts human presence.</p>
 *
 * <p>This entity intentionally does not publish reminders or trigger automation. A stable
 * {@code occurrenceKey} is stored so task-1693 can deduplicate reminders and cancel/re-arm the
 * previous occurrence when this row is rescheduled or cancelled.</p>
 */
@Entity
@Table(name = "calendar_events",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_calendar_events_occurrence",
                columnNames = {"owner_user_id", "occurrence_key"}))
public class CalendarEvent {

    public record ParticipantRef(String type, String id, String label) { }
    public record EventRef(String type, String id) { }
    public record EventInput(String view, String title, String description, Instant startsAt,
            Instant endsAt, String timezone, String availability, String disturbance,
            String agentQuestionPolicy, String visibility, String occurrenceKey,
            UUID scheduledTaskId, UUID linkedRunId, List<ParticipantRef> participants,
            List<EventRef> refs, String conclusion, boolean preparationEnabled,
            UUID calendarId, CalendarVisibility.Override visibilityOverride) { }

    public record EventView(UUID id, UUID workspaceId, UUID ownerUserId, String creatorType,
            UUID createdByUserId, UUID createdByAgentPrincipalId, String view, String status,
            String title, String description, Instant startsAt, Instant endsAt, String timezone,
            String availability, String disturbance, String agentQuestionPolicy,
            String visibility, String occurrenceKey, List<ParticipantRef> participants,
            List<EventRef> refs, UUID scheduledTaskId, UUID linkedRunId, String conclusion,
            String actualSource, UUID confirmedByUserId, Instant confirmedAt,
            boolean preparationEnabled, long revision, Instant createdAt, Instant updatedAt,
            UUID calendarId, boolean masked, String maskedReason,
            CalendarVisibility.Settings effectiveVisibility) { }
    public record BusyBlock(UUID ownerUserId, Instant startsAt, Instant endsAt,
            String availability, boolean masked) { }
    public record BusyView(UUID workspaceId, Instant from, Instant to,
            List<BusyBlock> blocks) { }

    public static final String VIEW_SCHEDULE = "schedule";
    public static final String VIEW_ACTUAL = "actual";

    public static final String STATUS_PROPOSED = "proposed";
    public static final String STATUS_ACCEPTED = "accepted";
    public static final String STATUS_DECLINED = "declined";
    public static final String STATUS_CANCELLED = "cancelled";
    public static final String STATUS_CONFIRMED = "confirmed";

    public static final String AVAILABILITY_FREE = "free";
    public static final String AVAILABILITY_BUSY = "busy";
    public static final String AVAILABILITY_TENTATIVE = "tentative";

    public static final String DISTURBANCE_SILENT = "silent";
    public static final String DISTURBANCE_ASYNC = "async";
    public static final String DISTURBANCE_URGENT = "urgent";
    public static final String DISTURBANCE_LIVE = "live";

    public static final String AGENT_QUESTIONS_ALLOWED = "allowed";
    public static final String AGENT_QUESTIONS_ASYNC_ONLY = "async_only";
    public static final String AGENT_QUESTIONS_BLOCKED = "blocked";

    public static final String VISIBILITY_PRIVATE = "private";
    public static final String VISIBILITY_WORKSPACE = "workspace";

    public static final String CREATOR_HUMAN = "human";
    public static final String CREATOR_AGENT = "agent";

    public static final String ACTUAL_SOURCE_HUMAN_CONFIRMED = "human_confirmed";
    public static final String ACTUAL_SOURCE_AGENT_REPORTED = "agent_reported";
    public static final String ACTUAL_SOURCE_LINKED_RUN = "linked_run";
    public static final String ACTUAL_SOURCE_SYSTEM_OBSERVED = "system_observed";

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    /** Null is a personal calendar entry; a value only adds a workspace sharing/filter scope. */
    @Column(name = "workspace_id", columnDefinition = "uuid")
    private UUID workspaceId;

    /** task-1856: the identity-bearing calendar this occurrence belongs to. */
    @Column(name = "calendar_id", nullable = false, columnDefinition = "uuid")
    private UUID calendarId;

    /** Calendar time belongs to a human, even when an Agent proposed the occurrence. */
    @Column(name = "owner_user_id", nullable = false, columnDefinition = "uuid")
    private UUID ownerUserId;

    @Column(name = "creator_type", nullable = false, length = 16)
    private String creatorType;

    @Column(name = "created_by_user_id", columnDefinition = "uuid")
    private UUID createdByUserId;

    @Column(name = "created_by_agent_principal_id", columnDefinition = "uuid")
    private UUID createdByAgentPrincipalId;

    @Column(name = "view_kind", nullable = false, length = 16)
    private String viewKind;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(name = "starts_at", nullable = false)
    private Instant startsAt;

    @Column(name = "ends_at", nullable = false)
    private Instant endsAt;

    @Column(nullable = false, length = 64)
    private String timezone;

    @Column(nullable = false, length = 16)
    private String availability;

    @Column(nullable = false, length = 16)
    private String disturbance;

    @Column(name = "agent_question_policy", nullable = false, length = 16)
    private String agentQuestionPolicy;

    @Column(nullable = false, length = 16)
    private String visibility;

    /** Event-level visibility may only narrow the calendar default. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "visibility_override", columnDefinition = "jsonb")
    private JsonNode visibilityOverride;

    @Column(name = "occurrence_key", nullable = false, length = 200)
    private String occurrenceKey;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private JsonNode participants = JsonNodeFactory.instance.arrayNode();

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private JsonNode refs = JsonNodeFactory.instance.arrayNode();

    @Column(name = "scheduled_task_id", columnDefinition = "uuid")
    private UUID scheduledTaskId;

    @Column(name = "linked_run_id", columnDefinition = "uuid")
    private UUID linkedRunId;

    @Column(columnDefinition = "TEXT")
    private String conclusion;

    @Column(name = "actual_source", length = 24)
    private String actualSource;

    @Column(name = "confirmed_by_user_id", columnDefinition = "uuid")
    private UUID confirmedByUserId;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    @Column(name = "preparation_enabled", nullable = false)
    private boolean preparationEnabled;

    @Column(nullable = false)
    private long revision;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected CalendarEvent() {
    }

    public static CalendarEvent create() {
        CalendarEvent row = new CalendarEvent();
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
        if (participants == null) {
            participants = JsonNodeFactory.instance.arrayNode();
        }
        if (refs == null) {
            refs = JsonNodeFactory.instance.arrayNode();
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
    public UUID getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }
    public UUID getCalendarId() { return calendarId; }
    public void setCalendarId(UUID calendarId) { this.calendarId = calendarId; }
    public UUID getOwnerUserId() { return ownerUserId; }
    public void setOwnerUserId(UUID ownerUserId) { this.ownerUserId = ownerUserId; }
    public String getCreatorType() { return creatorType; }
    public void setCreatorType(String creatorType) { this.creatorType = creatorType; }
    public UUID getCreatedByUserId() { return createdByUserId; }
    public void setCreatedByUserId(UUID createdByUserId) { this.createdByUserId = createdByUserId; }
    public UUID getCreatedByAgentPrincipalId() { return createdByAgentPrincipalId; }
    public void setCreatedByAgentPrincipalId(UUID createdByAgentPrincipalId) {
        this.createdByAgentPrincipalId = createdByAgentPrincipalId;
    }
    public String getViewKind() { return viewKind; }
    public void setViewKind(String viewKind) { this.viewKind = viewKind; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public Instant getStartsAt() { return startsAt; }
    public void setStartsAt(Instant startsAt) { this.startsAt = startsAt; }
    public Instant getEndsAt() { return endsAt; }
    public void setEndsAt(Instant endsAt) { this.endsAt = endsAt; }
    public String getTimezone() { return timezone; }
    public void setTimezone(String timezone) { this.timezone = timezone; }
    public String getAvailability() { return availability; }
    public void setAvailability(String availability) { this.availability = availability; }
    public String getDisturbance() { return disturbance; }
    public void setDisturbance(String disturbance) { this.disturbance = disturbance; }
    public String getAgentQuestionPolicy() { return agentQuestionPolicy; }
    public void setAgentQuestionPolicy(String agentQuestionPolicy) {
        this.agentQuestionPolicy = agentQuestionPolicy;
    }
    public String getVisibility() { return visibility; }
    public void setVisibility(String visibility) { this.visibility = visibility; }
    public JsonNode getVisibilityOverride() { return visibilityOverride; }
    public void setVisibilityOverride(JsonNode visibilityOverride) {
        this.visibilityOverride = visibilityOverride == null
                ? null : visibilityOverride.deepCopy();
    }
    public String getOccurrenceKey() { return occurrenceKey; }
    public void setOccurrenceKey(String occurrenceKey) { this.occurrenceKey = occurrenceKey; }
    public JsonNode getParticipants() { return participants; }
    public void setParticipants(JsonNode participants) {
        this.participants = participants == null
                ? JsonNodeFactory.instance.arrayNode() : participants.deepCopy();
    }
    public JsonNode getRefs() { return refs; }
    public void setRefs(JsonNode refs) {
        this.refs = refs == null ? JsonNodeFactory.instance.arrayNode() : refs.deepCopy();
    }
    public UUID getScheduledTaskId() { return scheduledTaskId; }
    public void setScheduledTaskId(UUID scheduledTaskId) { this.scheduledTaskId = scheduledTaskId; }
    public UUID getLinkedRunId() { return linkedRunId; }
    public void setLinkedRunId(UUID linkedRunId) { this.linkedRunId = linkedRunId; }
    public String getConclusion() { return conclusion; }
    public void setConclusion(String conclusion) { this.conclusion = conclusion; }
    public String getActualSource() { return actualSource; }
    public void setActualSource(String actualSource) { this.actualSource = actualSource; }
    public UUID getConfirmedByUserId() { return confirmedByUserId; }
    public void setConfirmedByUserId(UUID confirmedByUserId) {
        this.confirmedByUserId = confirmedByUserId;
    }
    public Instant getConfirmedAt() { return confirmedAt; }
    public void setConfirmedAt(Instant confirmedAt) { this.confirmedAt = confirmedAt; }
    public boolean isPreparationEnabled() { return preparationEnabled; }
    public void setPreparationEnabled(boolean preparationEnabled) {
        this.preparationEnabled = preparationEnabled;
    }
    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public EventView toView(List<ParticipantRef> participantRows, List<EventRef> refRows,
            boolean masked, String maskedReason,
            CalendarVisibility.Settings effectiveVisibility) {
        if (masked) {
            return new EventView(id, workspaceId, ownerUserId, creatorType, createdByUserId,
                    createdByAgentPrincipalId, viewKind, status, null, null, startsAt,
                    endsAt, timezone, availability, disturbance, agentQuestionPolicy,
                    visibility, occurrenceKey, List.of(), List.of(), null, null,
                    null, actualSource, null, null,
                    false, revision, createdAt, updatedAt, calendarId, true,
                    maskedReason, effectiveVisibility);
        }
        return new EventView(id, workspaceId, ownerUserId, creatorType, createdByUserId,
                createdByAgentPrincipalId, viewKind, status, title, description, startsAt,
                endsAt, timezone, availability, disturbance, agentQuestionPolicy, visibility,
                occurrenceKey, participantRows, refRows, scheduledTaskId, linkedRunId,
                conclusion, actualSource, confirmedByUserId, confirmedAt,
                preparationEnabled, revision, createdAt, updatedAt, calendarId, false,
                null, effectiveVisibility);
    }

    /** Field-level projection: hidden fields are null/empty, but the row is not a busy block. */
    public EventView toProjectedView(String projectedTitle, String projectedDescription,
            List<ParticipantRef> projectedParticipants, List<EventRef> projectedRefs,
            String projectedConclusion, CalendarVisibility.Settings effectiveVisibility) {
        return new EventView(id, workspaceId, ownerUserId, creatorType, createdByUserId,
                createdByAgentPrincipalId, viewKind, status, projectedTitle,
                projectedDescription, startsAt, endsAt, timezone, availability,
                disturbance, agentQuestionPolicy, visibility, occurrenceKey,
                projectedParticipants, projectedRefs, scheduledTaskId, linkedRunId,
                projectedConclusion, actualSource, confirmedByUserId, confirmedAt,
                preparationEnabled, revision, createdAt, updatedAt, calendarId, false,
                null, effectiveVisibility);
    }
}
