package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.Announcement;
import com.cc01cc.p.xihe.cp.event.UserChannelSseManager;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.workspace.repository.AnnouncementRepository;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * task-1651: announcements, per-user channel subscriptions, read receipts and the user-channel
 * hint fan-out.
 *
 * <p>The body is always read from this table. The SSE port receives identifiers only
 * ({@code announcementId + channelId + state}); it never receives title, body or counts, and it
 * makes no replay promise. Notification intent on the announcement and the reader's subscription
 * are independent predicates: both must allow an immediate hint.</p>
 */
@Service
public class AnnouncementService {
    private static final Logger logger = LoggerFactory.getLogger(AnnouncementService.class);
    private static final Set<String> CHANNELS = Set.of(
            Announcement.CHANNEL_BROADCAST,
            Announcement.CHANNEL_DISCUSSION,
            Announcement.CHANNEL_SYSTEM,
            Announcement.CHANNEL_INCIDENT);

    private static final Set<String> VISIBILITIES = Set.of(
            Announcement.VISIBILITY_PRIVATE,
            Announcement.VISIBILITY_WORKSPACE,
            Announcement.VISIBILITY_INSTANCE);

    private static final Set<String> NOTIFY_MODES = Set.of(
            Announcement.NOTIFY_NONE,
            Announcement.NOTIFY_DIGEST,
            Announcement.NOTIFY_IMMEDIATE);

    private static final Set<String> SUBSCRIPTIONS = Set.of("all", "mentions", "digest", "none");
    private static final Set<String> REF_TYPES = Set.of(
            "task", "session", "run", "calendar", "announcement", "commit", "file");
    private static final int MAX_LIMIT = 100;
    private static final int DEFAULT_LIMIT = 50;

    private final AnnouncementRepository repository;
    private final WorkspaceService workspaceService;
    private final RequesterAuthority requesterAuthority;
    private final AuthzContext authzContext;
    private final UserChannelSseManager userChannel;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final ObjectMapper objectMapper;

    public AnnouncementService(AnnouncementRepository repository,
                               WorkspaceService workspaceService,
                               RequesterAuthority requesterAuthority,
                               AuthzContext authzContext,
                               UserChannelSseManager userChannel,
                               JdbcTemplate jdbc,
                               NamedParameterJdbcTemplate namedJdbc,
                               ObjectMapper objectMapper) {
        this.repository = repository;
        this.workspaceService = workspaceService;
        this.requesterAuthority = requesterAuthority;
        this.authzContext = authzContext;
        this.userChannel = userChannel;
        this.jdbc = jdbc;
        this.namedJdbc = namedJdbc;
        this.objectMapper = objectMapper;
    }

    public record RefView(String type, String id) {
    }
    public record AnnouncementView(UUID id, UUID workspaceId, String channel, String title,
                                   String body, String visibility,
                                   @JsonProperty("notify") String notifyMode, UUID authorId,
                                   String authorType, List<String> mentions, List<RefView> refs,
                                   Instant createdAt, boolean read) {
    }

    public record SubscriptionView(String channel, String subscription) {
    }

    @Transactional(readOnly = true)
    public List<AnnouncementView> list(UUID userId, String channel, Integer limit) {
        requireUser(userId);
        String normalizedChannel = blankToNull(channel);
        if (normalizedChannel != null && !CHANNELS.contains(normalizedChannel)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ANNOUNCEMENT_CHANNEL",
                    "Unknown announcement channel");
        }
        int boundedLimit = limit == null ? DEFAULT_LIMIT : Math.max(1, Math.min(MAX_LIMIT, limit));
        List<Announcement> rows = repository.findVisibleTo(
                userId, userId.toString(), normalizedChannel, boundedLimit);
        Set<UUID> readIds = readIds(userId, rows.stream().map(Announcement::getId).toList());
        return rows.stream().map(row -> view(row, readIds.contains(row.getId()))).toList();
    }

    @Transactional(readOnly = true)
    public AnnouncementView get(UUID userId, UUID announcementId) {
        requireUser(userId);
        Announcement row = requireVisible(userId, announcementId);
        return view(row, readIds(userId, List.of(row.getId())).contains(row.getId()));
    }

    @Transactional
    public AnnouncementView publish(UUID actorId, String actorType, UUID workspaceId,
                                    String channel, String title, String body, String visibility,
                                    String notify, List<String> mentions, List<RefView> refs) {
        requireUser(actorId);
        requireActorType(actorType);
        requireChannel(channel);
        requireVisibility(visibility);
        requireNotify(notify);
        if (Announcement.CHANNEL_SYSTEM.equals(channel)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "SYSTEM_CHANNEL_INTERNAL_ONLY",
                    "The system channel is reserved for internal service publishers");
        }
        if (title == null || title.isBlank() || title.trim().length() > 200) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ANNOUNCEMENT_TITLE",
                    "title must be 1..200 characters");
        }
        if (body == null || body.isBlank() || body.length() > 20_000) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ANNOUNCEMENT_BODY",
                    "body must be 1..20000 characters");
        }
        if (!Announcement.VISIBILITY_INSTANCE.equals(visibility) && workspaceId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKSPACE_REQUIRED",
                    "workspaceId is required for private or workspace announcements");
        }
        if (workspaceId != null) {
            workspaceService.requireAccessibleWorkspace(workspaceId.toString(), actorId.toString());
        }
        requirePublishAuthority(actorId, workspaceId, channel, visibility);

        Announcement row = new Announcement();
        row.setWorkspaceId(workspaceId);
        row.setChannel(channel);
        row.setTitle(title.trim());
        row.setBody(body);
        row.setVisibility(visibility);
        row.setNotify(notify);
        row.setAuthorId(actorId);
        row.setAuthorType(actorType);
        row.setMentions(writeJson(normalizeMentions(mentions)));
        row.setRefs(writeJson(normalizeRefs(refs)));
        repository.save(row);

        Announcement saved = row;
        afterCommit(() -> fanOut(saved));
        return view(row, false);
    }

    @Transactional(readOnly = true)
    public List<SubscriptionView> subscriptions(UUID userId) {
        requireUser(userId);
        Map<String, String> stored = new LinkedHashMap<>();
        jdbc.query("SELECT channel, subscription FROM announcement_subscriptions WHERE user_id = ?",
                result -> {
                    stored.put(result.getString("channel"), result.getString("subscription"));
                },
                userId);
        List<SubscriptionView> rows = new ArrayList<>();
        for (String channel : List.of(Announcement.CHANNEL_BROADCAST,
                Announcement.CHANNEL_DISCUSSION, Announcement.CHANNEL_SYSTEM,
                Announcement.CHANNEL_INCIDENT)) {
            rows.add(new SubscriptionView(channel, stored.getOrDefault(channel, "mentions")));
        }
        return rows;
    }

    @Transactional
    public SubscriptionView updateSubscription(UUID userId, String channel, String subscription) {
        requireUser(userId);
        requireChannel(channel);
        if (subscription == null || !SUBSCRIPTIONS.contains(subscription)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_SUBSCRIPTION",
                    "subscription must be all|mentions|digest|none");
        }
        jdbc.update("""
                INSERT INTO announcement_subscriptions (user_id, channel, subscription, updated_at)
                VALUES (?, ?, ?, NOW())
                ON CONFLICT (user_id, channel)
                DO UPDATE SET subscription = EXCLUDED.subscription, updated_at = NOW()
                """, userId, channel, subscription);
        return new SubscriptionView(channel, subscription);
    }

    @Transactional
    public void markRead(UUID userId, UUID announcementId) {
        requireUser(userId);
        requireVisible(userId, announcementId);
        jdbc.update("""
                INSERT INTO announcement_reads (announcement_id, user_id, read_at)
                VALUES (?, ?, NOW())
                ON CONFLICT (announcement_id, user_id) DO NOTHING
                """, announcementId, userId);
    }

    private void requirePublishAuthority(UUID actorId, UUID workspaceId, String channel,
                                         String visibility) {
        if (Announcement.VISIBILITY_INSTANCE.equals(visibility)) {
            boolean allowed = authzContext.isInstanceAdmin(actorId)
                    || requesterAuthority.holdsActionAtom(
                    actorId, ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT, null);
            if (!allowed) {
                throw publishForbidden();
            }
            return;
        }
        boolean workspaceAdmin = workspaceId != null
                && authzContext.canWorkspaceAdmin(actorId, workspaceId);
        boolean workspaceWrite = workspaceId != null
                && requesterAuthority.holdsActionAtom(
                actorId, ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT, workspaceId);
        if (Announcement.CHANNEL_BROADCAST.equals(channel)
                || Announcement.CHANNEL_INCIDENT.equals(channel)) {
            if (!workspaceAdmin && !workspaceWrite) {
                throw publishForbidden();
            }
        }
    }

    private void fanOut(Announcement row) {
        if (!Announcement.NOTIFY_IMMEDIATE.equals(row.getNotify())) {
            return;
        }
        try {
            List<UUID> recipients = recipients(row);
            Set<String> mentioned = new LinkedHashSet<>(parseStrings(row.getMentions()));
            for (UUID recipient : recipients) {
                if (recipient.equals(row.getAuthorId())) {
                    continue;
                }
                String subscription = subscriptionOf(recipient, row.getChannel());
                if ("none".equals(subscription) || "digest".equals(subscription)) {
                    continue;
                }
                if ("mentions".equals(subscription) && !mentioned.contains(recipient.toString())) {
                    continue;
                }
                userChannel.announcementChanged(recipient.toString(), row.getId().toString(),
                        row.getChannel(), "published");
            }
        } catch (RuntimeException failure) {
            logger.warn("[ANNOUNCEMENT] fanout_failed announcementId={} reason={}",
                    row.getId(), failure.getClass().getSimpleName());
        }
    }

    private List<UUID> recipients(Announcement row) {
        if (Announcement.VISIBILITY_PRIVATE.equals(row.getVisibility())) {
            LinkedHashSet<UUID> ids = new LinkedHashSet<>();
            if (row.getAuthorId() != null) {
                ids.add(row.getAuthorId());
            }
            for (String mention : parseStrings(row.getMentions())) {
                UUID userId = userIdFromMention(mention);
                if (userId != null) {
                    ids.add(userId);
                }
            }
            return List.copyOf(ids);
        }
        if (Announcement.VISIBILITY_INSTANCE.equals(row.getVisibility())) {
            return jdbc.query("""
                    SELECT id FROM users
                    WHERE status = 'ACTIVE' AND deleted_at IS NULL
                    """, (result, index) -> result.getObject("id", UUID.class));
        }
        if (row.getWorkspaceId() == null) {
            return List.of();
        }
        return jdbc.query("""
                SELECT DISTINCT subject_id
                FROM grant_preset_bindings
                WHERE subject_type = 'user'
                  AND scope_type = 'workspace'
                  AND scope_id = ?
                """, (result, index) -> result.getObject("subject_id", UUID.class),
                row.getWorkspaceId());
    }

    private String subscriptionOf(UUID userId, String channel) {
        List<String> values = jdbc.query(
                "SELECT subscription FROM announcement_subscriptions WHERE user_id = ? AND channel = ?",
                (result, index) -> result.getString("subscription"), userId, channel);
        return values.isEmpty() ? "mentions" : values.get(0);
    }

    private Set<UUID> readIds(UUID userId, List<UUID> announcementIds) {
        if (announcementIds.isEmpty()) {
            return Set.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("ids", announcementIds);
        List<UUID> ids = namedJdbc.query("""
                SELECT announcement_id
                FROM announcement_reads
                WHERE user_id = :userId AND announcement_id IN (:ids)
                """, params, (result, index) -> result.getObject("announcement_id", UUID.class));
        return Set.copyOf(ids);
    }

    private Announcement requireVisible(UUID userId, UUID announcementId) {
        return repository.findVisibleById(announcementId, userId, userId.toString())
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "ANNOUNCEMENT_NOT_FOUND", "Announcement not found"));
    }

    private AnnouncementView view(Announcement row, boolean read) {
        return new AnnouncementView(row.getId(), row.getWorkspaceId(), row.getChannel(),
                row.getTitle(), row.getBody(), row.getVisibility(), row.getNotify(),
                row.getAuthorId(), row.getAuthorType(), parseStrings(row.getMentions()),
                parseRefs(row.getRefs()), row.getCreatedAt(), read);
    }

    private List<String> normalizeMentions(List<String> mentions) {
        if (mentions == null || mentions.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String raw : mentions) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String value = raw.trim();
            String bare = value.startsWith("user:") ? value.substring("user:".length()) : value;
            String agentBare = value.startsWith("agent:") ? value.substring("agent:".length()) : null;
            try {
                UUID.fromString(bare);
            } catch (IllegalArgumentException failure) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_MENTION",
                        "mentions must be UUID strings or agent:<uuid>");
            }
            if (agentBare != null) {
                try {
                    UUID.fromString(agentBare);
                } catch (IllegalArgumentException failure) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_MENTION",
                            "mentions must be UUID strings or agent:<uuid>");
                }
                normalized.add("agent:" + agentBare);
            } else {
                normalized.add(bare);
            }
        }
        return List.copyOf(normalized);
    }

    private List<RefView> normalizeRefs(List<RefView> refs) {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        LinkedHashMap<String, RefView> normalized = new LinkedHashMap<>();
        for (RefView ref : refs) {
            if (ref == null || ref.type() == null || ref.id() == null
                    || !REF_TYPES.contains(ref.type()) || ref.id().isBlank()
                    || ref.id().length() > 200) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REF",
                        "refs must use task|session|run|calendar|announcement|commit|file");
            }
            normalized.put(ref.type() + ":" + ref.id(), new RefView(ref.type(), ref.id().trim()));
        }
        return List.copyOf(normalized.values());
    }

    private List<String> parseStrings(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() { });
        } catch (Exception failure) {
            throw dataInvalid(failure);
        }
    }

    private List<RefView> parseRefs(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<RefView>>() { });
        } catch (Exception failure) {
            throw dataInvalid(failure);
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot serialize announcement payload", failure);
        }
    }

    private UUID userIdFromMention(String mention) {
        if (mention == null || mention.startsWith("agent:")) {
            return null;
        }
        try {
            return UUID.fromString(mention);
        } catch (IllegalArgumentException failure) {
            return null;
        }
    }

    private static void requireChannel(String channel) {
        if (channel == null || !CHANNELS.contains(channel)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ANNOUNCEMENT_CHANNEL",
                    "channel must be broadcast|discussion|system|incident");
        }
    }

    private static void requireVisibility(String visibility) {
        if (visibility == null || !VISIBILITIES.contains(visibility)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ANNOUNCEMENT_VISIBILITY",
                    "visibility must be private|workspace|instance");
        }
    }

    private static void requireNotify(String notify) {
        if (notify == null || !NOTIFY_MODES.contains(notify)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ANNOUNCEMENT_NOTIFY",
                    "notify must be none|digest|immediate");
        }
    }

    private static void requireActorType(String actorType) {
        if (!Announcement.AUTHOR_HUMAN.equals(actorType)
                && !Announcement.AUTHOR_AGENT.equals(actorType)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ACTOR_TYPE",
                    "actorType must be human|agent");
        }
    }

    private static void requireUser(UUID userId) {
        if (userId == null) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                    "Authentication required");
        }
    }

    private static CpApiException publishForbidden() {
        return new CpApiException(HttpStatus.FORBIDDEN, "ANNOUNCEMENT_PUBLISH_FORBIDDEN",
                "This subject may not publish in this channel");
    }

    private static CpApiException dataInvalid(Exception failure) {
        logger.warn("[ANNOUNCEMENT] stored_payload_invalid reason={}",
                failure.getClass().getSimpleName());
        return new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "ANNOUNCEMENT_DATA_INVALID",
                "Stored announcement payload is invalid");
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
