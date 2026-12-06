package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.trigger.HumanNotificationStore;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class ScratchpadService {

    public static final String OWNER_USER = "user";
    public static final String OWNER_AGENT_PRINCIPAL = "agent_principal";
    public static final String HOME_SCOPE_INSTANCE = "instance";
    public static final int MAX_TITLE_LENGTH = 200;
    public static final int MAX_BODY_LENGTH = 8000;
    public static final int MAX_REFS = 50;
    public static final int MAX_NOTES_PER_OWNER = 100;
    public static final int MAX_SEARCH_RESULTS = 20;
    public static final int MAX_TOTAL_BYTES = 1024 * 1024;
    public static final int RECOVERY_DAYS = 7;
    public static final int DEFAULT_TTL_DAYS = 7;

    private static final Set<String> REF_KINDS = Set.of("task", "decision", "run", "session");
    private static final Set<Integer> TTL_OPTIONS = Set.of(3, 7, 14);
    private static final Set<String> CREATE_KEYS = Set.of("title", "body", "refs", "ttlDays");
    private static final Set<String> UPDATE_KEYS =
            Set.of("noteId", "revision", "title", "body", "refs", "ttlDays");
    private static final Set<String> RECOVER_KEYS = Set.of("ttlDays");

    private final ScratchpadRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final AuditLogger auditLogger;
    private final HumanNotificationStore humanNotifications;

    public ScratchpadService(ScratchpadRepository repository, JdbcTemplate jdbcTemplate,
                             AuditLogger auditLogger, HumanNotificationStore humanNotifications) {
        this.repository = repository;
        this.jdbcTemplate = jdbcTemplate;
        this.auditLogger = auditLogger;
        this.humanNotifications = humanNotifications;
    }

    public Map<String, Object> writeAgent(String ownerType, UUID ownerId, UUID contextWorkspaceId,
                                           Map<String, Object> input) {
        requireContext(contextWorkspaceId);
        if (input == null || !UPDATE_KEYS.containsAll(input.keySet())) {
            throw invalid("Request contains missing or unsupported fields");
        }
        if (!input.containsKey("noteId")) {
            return create(ownerType, ownerId, contextWorkspaceId, input);
        }
        UUID noteId = parseUuid(input.get("noteId"));
        Object rawRevision = input.get("revision");
        if (!(rawRevision instanceof Number revision)
                || revision.longValue() < 0 || revision.doubleValue() != revision.longValue()) {
            throw invalid("revision must be a non-negative integer");
        }
        return update(ownerType, ownerId, noteId, revision.longValue(), contextWorkspaceId, input);
    }

    public Map<String, Object> readAgent(String ownerType, UUID ownerId, UUID contextWorkspaceId,
                                          Object noteId) {
        requireContext(contextWorkspaceId);
        return readOwned(ownerType, ownerId, contextWorkspaceId, parseUuid(noteId),
                "scratchpad.read");
    }

    public List<Map<String, Object>> searchAgent(String ownerType, UUID ownerId,
                                                  UUID contextWorkspaceId,
                                                  Map<String, Object> input) {
        requireContext(contextWorkspaceId);
        if (input == null || !Set.of("query", "limit").containsAll(input.keySet())) {
            throw invalid("Request contains unsupported fields");
        }
        Object query = input.get("query");
        Object rawLimit = input.get("limit");
        if (!(query instanceof String text)) {
            throw invalid("query is required");
        }
        Integer limit = null;
        if (rawLimit != null) {
            if (!(rawLimit instanceof Number number) || number.doubleValue() != number.intValue()) {
                throw invalid("limit must be an integer");
            }
            limit = number.intValue();
        }
        return searchOwned(
                ownerType, ownerId, contextWorkspaceId, text, limit,
                "scratchpad.search", false);
    }

    public Map<String, Object> runAgentTool(String toolName, UUID ownerId, UUID contextWorkspaceId,
                                             Map<String, Object> arguments) {
        return switch (toolName) {
            case "scratchpad_write" -> writeAgent(
                    OWNER_AGENT_PRINCIPAL, ownerId, contextWorkspaceId, arguments);
            case "scratchpad_read" -> readAgent(
                    OWNER_AGENT_PRINCIPAL, ownerId, contextWorkspaceId, arguments.get("noteId"));
            case "scratchpad_search" -> Map.of("notes", searchAgent(
                    OWNER_AGENT_PRINCIPAL, ownerId, contextWorkspaceId, arguments));
            default -> throw invalid("Unknown Scratchpad tool");
        };
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String ownerType, UUID ownerId,
                                          UUID contextWorkspaceIdFilter, boolean recoverable) {
        requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        Instant now = Instant.now();
        var notes = recoverable
                ? repository.listRecoverable(
                        ownerType, ownerId, contextWorkspaceIdFilter,
                        now, now.minus(RECOVERY_DAYS, ChronoUnit.DAYS))
                : repository.listOwned(ownerType, ownerId, contextWorkspaceIdFilter, now);
        return notes
                .stream()
                .map(ScratchpadWire::toView)
                .toList();
    }

    @Transactional
    public Map<String, Object> create(String ownerType, UUID ownerId, UUID contextWorkspaceId,
                                      Map<String, Object> input) {
        requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        requireKeys(input, CREATE_KEYS);
        String title = requiredText(input, "title", MAX_TITLE_LENGTH);
        String body = requiredText(input, "body", MAX_BODY_LENGTH);
        List<Map<String, String>> refs = refs(input.get("refs"));
        lockOwner(ownerType, ownerId);
        Instant now = Instant.now();
        Instant recoveryCutoff = now.minus(RECOVERY_DAYS, ChronoUnit.DAYS);
        long count = repository.countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
                ownerType, ownerId, "private", recoveryCutoff);
        long bytes = repository.sumPayloadBytes(ownerType, ownerId, recoveryCutoff);
        long newBytes = utf8Bytes(title) + utf8Bytes(body);
        if (count >= MAX_NOTES_PER_OWNER || bytes + newBytes > MAX_TOTAL_BYTES) {
            throw new CpApiException(HttpStatus.TOO_MANY_REQUESTS, "SCRATCHPAD_QUOTA_EXCEEDED",
                    "Scratchpad note quota reached");
        }
        ScratchpadNote note = new ScratchpadNote();
        note.setOwnerPrincipalType(ownerType);
        note.setOwnerPrincipalId(ownerId);
        note.setHomeScope(HOME_SCOPE_INSTANCE);
        note.setContextWorkspaceId(contextWorkspaceId);
        note.setScope("private");
        note.setTitle(title);
        note.setBody(body);
        note.setRefs(refs);
        note.setRevision(0);
        int ttlDays = ttlDays(input, DEFAULT_TTL_DAYS);
        note.setTtlDays((short) ttlDays);
        note.setExpiresAt(now.plus(ttlDays, ChronoUnit.DAYS));
        return ScratchpadWire.toView(repository.saveAndFlush(note));
    }

    @Transactional
    public Map<String, Object> update(String ownerType, UUID ownerId, UUID noteId,
                                      long expectedRevision, UUID contextRestriction,
                                      Map<String, Object> input) {
        requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        requireKeys(input, UPDATE_KEYS);
        if (expectedRevision < 0) {
            throw invalid("revision must be a non-negative integer");
        }
        Instant now = Instant.now();
        ScratchpadNote note = repository.findOwnedForUpdate(
                        noteId, ownerType, ownerId, contextRestriction, now)
                .orElseThrow(ScratchpadService::notFound);
        if (note.getRevision() != expectedRevision) {
            throw conflict();
        }
        if (input.containsKey("title")) {
            note.setTitle(requiredText(input, "title", MAX_TITLE_LENGTH));
        }
        if (input.containsKey("body")) {
            note.setBody(requiredText(input, "body", MAX_BODY_LENGTH));
        }
        if (input.containsKey("refs")) {
            note.setRefs(refs(input.get("refs")));
        }
        note.setTtlDays((short) ttlDays(input, note.getTtlDays()));
        note.setRevision(note.getRevision() + 1);
        note.setExpiresAt(now.plus(note.getTtlDays(), ChronoUnit.DAYS));
        return ScratchpadWire.toView(repository.saveAndFlush(note));
    }

    @Transactional
    public Map<String, Object> recover(String ownerType, UUID ownerId, UUID noteId,
                                       Map<String, Object> input) {
        requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        requireKeysOrEmpty(input, RECOVER_KEYS);
        Instant now = Instant.now();
        ScratchpadNote note = repository.findOwnedForRecoveryForUpdate(
                        noteId, ownerType, ownerId, now,
                        now.minus(RECOVERY_DAYS, ChronoUnit.DAYS))
                .orElseThrow(ScratchpadService::notFound);
        int ttlDays = ttlDays(input, note.getTtlDays());
        note.setTtlDays((short) ttlDays);
        note.setExpiresAt(now.plus(ttlDays, ChronoUnit.DAYS));
        note.setRevision(note.getRevision() + 1);
        return ScratchpadWire.toView(repository.saveAndFlush(note));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> read(String ownerType, UUID ownerId, UUID noteId) {
        return readOwned(ownerType, ownerId, null, noteId, null);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> search(String ownerType, UUID ownerId,
                                            UUID contextWorkspaceIdFilter, String query,
                                            Integer requestedLimit, boolean recoverable) {
        return searchOwned(
                ownerType, ownerId, contextWorkspaceIdFilter, query, requestedLimit,
                null, recoverable);
    }

    @Transactional
    public void delete(String ownerType, UUID ownerId, UUID noteId) {
        requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        ScratchpadNote note = repository.findOwnedForUpdate(noteId, ownerType, ownerId, null, Instant.now())
                .orElseThrow(ScratchpadService::notFound);
        repository.delete(note);
    }

    @Transactional
    public Map<String, Object> adminRead(UUID noteId, String reason, String actorUserId) {
        if (actorUserId == null || actorUserId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authenticated user is required");
        }
        String cleanReason = reason == null ? "" : reason.trim();
        if (cleanReason.isEmpty() || cleanReason.length() > 500) {
            throw invalid("reason must contain 1..500 characters");
        }
        UUID actor;
        try {
            actor = UUID.fromString(actorUserId);
        } catch (IllegalArgumentException error) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authenticated user is invalid", error);
        }
        bindAdminRead(actor);
        ScratchpadNote note = repository.findById(noteId)
                .filter(value -> value.getExpiresAt().isAfter(Instant.now()))
                .orElseThrow(ScratchpadService::notFound);
        UUID recipient = noticeRecipient(note);
        UUID auditId = auditLogger.recordDurableChange(actorUserId, null, "scratchpad_admin_read",
                "scratchpad_note", noteId.toString(),
                "reason=" + AuditLogger.escapeField(cleanReason));
        humanNotifications.insertSecurityAccess(
                auditId, recipient, "instance_admin_access", actor, null,
                "scratchpad_note", noteId.toString(), cleanReason, Instant.now());
        return ScratchpadWire.toView(note);
    }

    private UUID noticeRecipient(ScratchpadNote note) {
        if (OWNER_USER.equals(note.getOwnerPrincipalType())) {
            return note.getOwnerPrincipalId();
        }
        List<UUID> owners = jdbcTemplate.query("""
                SELECT agent_owner_user_id
                FROM agent_principals
                WHERE id = ?
                """, (rs, rowNum) -> rs.getObject("agent_owner_user_id", UUID.class),
                note.getOwnerPrincipalId());
        if (owners.isEmpty()) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "SCRATCHPAD_OWNER_NOTIFICATION_UNAVAILABLE",
                    "The note owner has no accountable human for a security notice");
        }
        return owners.getFirst();
    }

    private Map<String, Object> readOwned(String ownerType, UUID ownerId, UUID contextRestriction,
                                           UUID noteId, String source) {
        requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        ScratchpadNote note = repository.findOwned(noteId, ownerType, ownerId, Instant.now())
                .filter(value -> contextRestriction == null
                        || contextRestriction.equals(value.getContextWorkspaceId()))
                .orElseThrow(ScratchpadService::notFound);
        return source == null
                ? ScratchpadWire.toView(note)
                : ScratchpadWire.toToolView(note, source);
    }

    private List<Map<String, Object>> searchOwned(String ownerType, UUID ownerId,
                                                   UUID contextWorkspaceIdFilter, String query,
                                                   Integer requestedLimit, String source,
                                                   boolean recoverable) {
        requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        if (query == null || query.isBlank() || query.length() > 200) {
            throw invalid("q must contain 1..200 characters");
        }
        int limit = requestedLimit == null ? MAX_SEARCH_RESULTS
                : Math.max(1, Math.min(requestedLimit, MAX_SEARCH_RESULTS));
        Instant now = Instant.now();
        var notes = recoverable
                ? repository.searchRecoverable(
                        ownerType, ownerId, contextWorkspaceIdFilter, now,
                        now.minus(RECOVERY_DAYS, ChronoUnit.DAYS),
                        query.trim(), PageRequest.of(0, limit))
                : repository.searchOwned(
                        ownerType, ownerId, contextWorkspaceIdFilter, now,
                        query.trim(), PageRequest.of(0, limit));
        return notes.stream()
                .map(note -> source == null
                        ? ScratchpadWire.toView(note)
                        : ScratchpadWire.toToolView(note, source))
                .toList();
    }

    private void lockOwner(String ownerType, UUID ownerId) {
        jdbcTemplate.query("select pg_advisory_xact_lock(hashtextextended(?, 0))",
                resultSet -> null, ownerType + ":" + ownerId);
    }

    private void bindPrincipal(String ownerType, UUID ownerId) {
        jdbcTemplate.queryForList(
                "SELECT set_config('app.principal_type', ?, true),"
                        + " set_config('app.principal_id', ?, true),"
                        + " set_config('app.scratchpad_admin_read', 'off', true)",
                ownerType, ownerId.toString());
    }

    private void bindAdminRead(UUID actorUserId) {
        jdbcTemplate.queryForList(
                "SELECT set_config('app.principal_type', 'user', true),"
                        + " set_config('app.principal_id', ?, true),"
                        + " set_config('app.scratchpad_admin_read', 'on', true)",
                actorUserId.toString());
    }

    private static void requireIdentity(String ownerType, UUID ownerId) {
        if (!(OWNER_USER.equals(ownerType) || OWNER_AGENT_PRINCIPAL.equals(ownerType))
                || ownerId == null) {
            throw invalid("A valid owner principal is required");
        }
    }

    private static void requireContext(UUID contextWorkspaceId) {
        if (contextWorkspaceId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_WORKSPACE_ID",
                    "A workspace context is required for Agent Scratchpad access");
        }
    }

    private static void requireKeys(Map<String, Object> input, Set<String> allowed) {
        if (input == null || input.isEmpty() || !allowed.containsAll(input.keySet())) {
            throw invalid("Request contains missing or unsupported fields");
        }
    }

    private static void requireKeysOrEmpty(Map<String, Object> input, Set<String> allowed) {
        if (input != null && !allowed.containsAll(input.keySet())) {
            throw invalid("Request contains unsupported fields");
        }
    }

    private static int ttlDays(Map<String, Object> input, int fallback) {
        if (input == null || !input.containsKey("ttlDays")) {
            return fallback;
        }
        Object raw = input.get("ttlDays");
        if (!(raw instanceof Number number)
                || number.doubleValue() != number.intValue()
                || !TTL_OPTIONS.contains(number.intValue())) {
            throw invalid("ttlDays must be one of 3, 7, or 14");
        }
        return number.intValue();
    }

    private static String requiredText(Map<String, Object> input, String field, int maxLength) {
        Object value = input.get(field);
        if (!(value instanceof String text) || text.isBlank() || text.length() > maxLength) {
            throw invalid(field + " must contain 1.." + maxLength + " characters");
        }
        return text;
    }

    private static long utf8Bytes(String value) {
        return value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    private List<Map<String, String>> refs(Object value) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list) || list.size() > MAX_REFS) {
            throw invalid("refs must be an array of at most " + MAX_REFS + " references");
        }
        List<Map<String, String>> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw)
                    || !(raw.get("kind") instanceof String kind)
                    || !(raw.get("id") instanceof String id)
                    || !REF_KINDS.contains(kind)
                    || id.isBlank() || id.length() > 128
                    || raw.size() != 2) {
                throw invalid("Each ref must contain only a supported kind and id");
            }
            result.add(Map.of("kind", kind, "id", id));
        }
        return List.copyOf(result);
    }

    private static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "SCRATCHPAD_NOTE_NOT_FOUND",
                "Scratchpad note not found");
    }

    private static CpApiException conflict() {
        return new CpApiException(HttpStatus.CONFLICT, "SCRATCHPAD_CONFLICT",
                "Scratchpad note revision is stale");
    }

    private static CpApiException invalid(String message) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }

    private static UUID parseUuid(Object value) {
        if (!(value instanceof String text)) {
            throw invalid("noteId must be a valid UUID");
        }
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "noteId must be a valid UUID", error);
        }
    }
}
