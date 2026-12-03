package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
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
    public static final int MAX_TITLE_LENGTH = 200;
    public static final int MAX_BODY_LENGTH = 8000;
    public static final int MAX_REFS = 50;
    public static final int MAX_NOTES_PER_OWNER = 100;
    public static final int MAX_SEARCH_RESULTS = 20;
    public static final int TTL_DAYS = 30;

    private static final Set<String> REF_KINDS = Set.of("task", "decision", "run", "session");
    private static final Set<String> CREATE_KEYS = Set.of("title", "body", "refs");
    private static final Set<String> UPDATE_KEYS = Set.of("noteId", "revision", "title", "body", "refs");

    private final ScratchpadRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final AuditLogger auditLogger;

    public ScratchpadService(ScratchpadRepository repository, JdbcTemplate jdbcTemplate,
                             AuditLogger auditLogger) {
        this.repository = repository;
        this.jdbcTemplate = jdbcTemplate;
        this.auditLogger = auditLogger;
    }

    public Map<String, Object> writeAgent(String ownerType, UUID ownerId, UUID workspaceId,
                                           Map<String, Object> input) {
        if (input == null || !UPDATE_KEYS.containsAll(input.keySet())) {
            throw invalid("Request contains missing or unsupported fields");
        }
        if (!input.containsKey("noteId")) {
            return create(ownerType, ownerId, workspaceId, input);
        }
        UUID noteId = parseUuid(input.get("noteId"));
        Object rawRevision = input.get("revision");
        if (!(rawRevision instanceof Number revision)
                || revision.longValue() < 0 || revision.doubleValue() != revision.longValue()) {
            throw invalid("revision must be a non-negative integer");
        }
        return update(ownerType, ownerId, workspaceId, noteId, revision.longValue(), input);
    }

    public Map<String, Object> readAgent(String ownerType, UUID ownerId, UUID workspaceId, Object noteId) {
        return read(ownerType, ownerId, workspaceId, parseUuid(noteId));
    }

    public List<Map<String, Object>> searchAgent(String ownerType, UUID ownerId, UUID workspaceId,
                                                  Map<String, Object> input) {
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
        return search(ownerType, ownerId, workspaceId, text, limit);
    }

    public Map<String, Object> runAgentTool(String toolName, UUID ownerId, UUID workspaceId,
                                             Map<String, Object> arguments) {
        return switch (toolName) {
            case "scratchpad_write" -> writeAgent(OWNER_AGENT_PRINCIPAL, ownerId, workspaceId, arguments);
            case "scratchpad_read" -> readAgent(
                    OWNER_AGENT_PRINCIPAL, ownerId, workspaceId, arguments.get("noteId"));
            case "scratchpad_search" -> Map.of("notes", searchAgent(
                    OWNER_AGENT_PRINCIPAL, ownerId, workspaceId, arguments));
            default -> throw invalid("Unknown Scratchpad tool");
        };
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String ownerType, UUID ownerId, UUID workspaceId) {
        requireIdentity(ownerType, ownerId, workspaceId);
        bindWorkspace(workspaceId);
        Instant now = Instant.now();
        return repository.findByOwnerPrincipalTypeAndOwnerPrincipalIdAndWorkspaceIdAndScopeAndExpiresAtAfterOrderByUpdatedAtDesc(
                        ownerType, ownerId, workspaceId, "private", now).stream()
                .map(ScratchpadWire::toView)
                .toList();
    }

    @Transactional
    public Map<String, Object> create(String ownerType, UUID ownerId, UUID workspaceId,
                                      Map<String, Object> input) {
        requireIdentity(ownerType, ownerId, workspaceId);
        bindWorkspace(workspaceId);
        requireKeys(input, CREATE_KEYS);
        String title = requiredText(input, "title", MAX_TITLE_LENGTH);
        String body = requiredText(input, "body", MAX_BODY_LENGTH);
        List<Map<String, String>> refs = refs(input.get("refs"));
        lockOwner(ownerType, ownerId);
        Instant now = Instant.now();
        long count = repository.countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
                ownerType, ownerId, "private", now);
        if (count >= MAX_NOTES_PER_OWNER) {
            throw new CpApiException(HttpStatus.TOO_MANY_REQUESTS, "SCRATCHPAD_QUOTA_EXCEEDED",
                    "Scratchpad note quota reached");
        }
        ScratchpadNote note = new ScratchpadNote();
        note.setOwnerPrincipalType(ownerType);
        note.setOwnerPrincipalId(ownerId);
        note.setWorkspaceId(workspaceId);
        note.setScope("private");
        note.setTitle(title);
        note.setBody(body);
        note.setRefs(refs);
        note.setRevision(0);
        note.setExpiresAt(now.plus(TTL_DAYS, ChronoUnit.DAYS));
        return ScratchpadWire.toView(repository.saveAndFlush(note));
    }

    @Transactional
    public Map<String, Object> update(String ownerType, UUID ownerId, UUID workspaceId,
                                      UUID noteId, long expectedRevision, Map<String, Object> input) {
        requireIdentity(ownerType, ownerId, workspaceId);
        bindWorkspace(workspaceId);
        requireKeys(input, UPDATE_KEYS);
        if (expectedRevision < 0) {
            throw invalid("revision must be a non-negative integer");
        }
        Instant now = Instant.now();
        ScratchpadNote note = repository.findOwnedForUpdate(noteId, ownerType, ownerId, workspaceId, now)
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
        note.setRevision(note.getRevision() + 1);
        note.setExpiresAt(now.plus(TTL_DAYS, ChronoUnit.DAYS));
        return ScratchpadWire.toView(repository.saveAndFlush(note));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> read(String ownerType, UUID ownerId, UUID workspaceId, UUID noteId) {
        requireIdentity(ownerType, ownerId, workspaceId);
        bindWorkspace(workspaceId);
        return ScratchpadWire.toToolView(findOwned(ownerType, ownerId, workspaceId, noteId), "scratchpad.read");
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> search(String ownerType, UUID ownerId, UUID workspaceId,
                                             String query, Integer requestedLimit) {
        requireIdentity(ownerType, ownerId, workspaceId);
        bindWorkspace(workspaceId);
        if (query == null || query.isBlank() || query.length() > 200) {
            throw invalid("q must contain 1..200 characters");
        }
        int limit = requestedLimit == null ? MAX_SEARCH_RESULTS
                : Math.max(1, Math.min(requestedLimit, MAX_SEARCH_RESULTS));
        Instant now = Instant.now();
        return repository.searchOwned(ownerType, ownerId, workspaceId, now, query.trim(),
                        PageRequest.of(0, limit)).stream()
                .map(note -> ScratchpadWire.toToolView(note, "scratchpad.search"))
                .toList();
    }

    @Transactional
    public void delete(String ownerType, UUID ownerId, UUID workspaceId, UUID noteId) {
        requireIdentity(ownerType, ownerId, workspaceId);
        bindWorkspace(workspaceId);
        ScratchpadNote note = repository.findOwnedForUpdate(
                        noteId, ownerType, ownerId, workspaceId, Instant.now())
                .orElseThrow(ScratchpadService::notFound);
        repository.delete(note);
    }

    @Transactional
    public Map<String, Object> adminRead(UUID workspaceId, UUID noteId, String reason, String actorUserId) {
        if (workspaceId == null || actorUserId == null || actorUserId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authenticated user and workspace are required");
        }
        String cleanReason = reason == null ? "" : reason.trim();
        if (cleanReason.isEmpty() || cleanReason.length() > 500) {
            throw invalid("reason must contain 1..500 characters");
        }
        bindWorkspace(workspaceId);
        ScratchpadNote note = repository.findById(noteId)
                .filter(value -> value.getWorkspaceId().equals(workspaceId))
                .filter(value -> value.getExpiresAt().isAfter(Instant.now()))
                .orElseThrow(ScratchpadService::notFound);
        auditLogger.recordDurableChange(actorUserId, workspaceId.toString(), "scratchpad_admin_read",
                "scratchpad_note", noteId.toString(), "reason=" + AuditLogger.escapeField(cleanReason));
        return ScratchpadWire.toView(note);
    }

    private ScratchpadNote findOwned(String ownerType, UUID ownerId, UUID workspaceId, UUID noteId) {
        requireIdentity(ownerType, ownerId, workspaceId);
        bindWorkspace(workspaceId);
        return repository.findByIdAndOwnerPrincipalTypeAndOwnerPrincipalIdAndWorkspaceIdAndScopeAndExpiresAtAfter(
                        noteId, ownerType, ownerId, workspaceId, "private", Instant.now())
                .orElseThrow(ScratchpadService::notFound);
    }

    private void lockOwner(String ownerType, UUID ownerId) {
        jdbcTemplate.query("select pg_advisory_xact_lock(hashtextextended(?, 0))",
                resultSet -> null, ownerType + ":" + ownerId);
    }

    private void bindWorkspace(UUID workspaceId) {
        jdbcTemplate.queryForObject(
                "SELECT set_config('app.workspace_id', ?, true)",
                String.class,
                workspaceId.toString());
    }

    private static void requireIdentity(String ownerType, UUID ownerId, UUID workspaceId) {
        if (!(OWNER_USER.equals(ownerType) || OWNER_AGENT_PRINCIPAL.equals(ownerType))
                || ownerId == null || workspaceId == null) {
            throw invalid("A valid owner principal and workspace are required");
        }
    }

    private static void requireKeys(Map<String, Object> input, Set<String> allowed) {
        if (input == null || input.isEmpty() || !allowed.containsAll(input.keySet())) {
            throw invalid("Request contains missing or unsupported fields");
        }
    }

    private static String requiredText(Map<String, Object> input, String field, int maxLength) {
        Object value = input.get(field);
        if (!(value instanceof String text) || text.isBlank() || text.length() > maxLength) {
            throw invalid(field + " must contain 1.." + maxLength + " characters");
        }
        return text;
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
        return new CpApiException(HttpStatus.NOT_FOUND, "SCRATCHPAD_NOTE_NOT_FOUND", "Scratchpad note not found");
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
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "noteId must be a valid UUID", error);
        }
    }
}
