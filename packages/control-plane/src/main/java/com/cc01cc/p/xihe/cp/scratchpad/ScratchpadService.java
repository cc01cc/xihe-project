package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AgentActingUserContextResolver;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadContainer;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadNotebook;
import com.cc01cc.p.xihe.cp.scratchpad.repository.ScratchpadContainerRepository;
import com.cc01cc.p.xihe.cp.scratchpad.repository.ScratchpadNotebookRepository;
import com.cc01cc.p.xihe.cp.trigger.HumanNotificationStore;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * task-2205 read/list/admin facade for one private container and many independent notebooks.
 *
 * <p>Writes live in {@link ScratchpadWriteService}; both share the same owner derivation and
 * per-notebook revision contract.</p>
 */
@Service
public class ScratchpadService {

    public static final String OWNER_USER = "user";
    public static final String OWNER_AGENT_PRINCIPAL = "agent_principal";
    public static final String HOME_SCOPE_INSTANCE = "instance";
    public static final String RESOURCE_TYPE = "scratchpad_notebook";

    public static final int MAX_TITLE_LENGTH = 200;
    public static final int MAX_BODY_BYTES = 1024 * 1024;
    public static final int MAX_NOTEBOOKS = 100;
    public static final int DEFAULT_TTL_DAYS = 7;
    public static final int MAX_READ_LINES = 200;
    public static final int MAX_READ_PARAGRAPHS = 100;
    public static final int MAX_SEARCH_RESULTS = 50;
    public static final int MAX_OP_KEY_LENGTH = 128;

    static final Set<Integer> TTL_OPTIONS = Set.of(3, 7, 14);
    static final Set<String> CREATE_KEYS =
            Set.of("title", "body", "ttlDays", "operationKey");
    static final Set<String> SAVE_KEYS =
            Set.of("revision", "operationKey", "title", "body", "ttlDays");
    static final Set<String> APPEND_KEYS =
            Set.of("revision", "operationKey", "body", "ttlDays");
    static final Set<String> REPLACE_KEYS =
            Set.of("revision", "operationKey", "startLine", "endLine", "body", "ttlDays");
    static final Set<String> CLEAR_KEYS = Set.of("revision", "operationKey", "ttlDays");
    static final Set<String> ARCHIVE_KEYS = Set.of("revision", "operationKey");
    static final Set<String> RESTORE_KEYS =
            Set.of("revision", "operationKey", "ttlDays");
    static final Set<String> IMPORT_KEYS =
            Set.of("revision", "operationKey", "fileId", "ttlDays");
    static final Set<String> READ_KEYS = Set.of(
            "mode", "fromLine", "fromParagraph", "maxLines", "maxParagraphs",
            "everyN", "query", "cursorRevision", "cursorLine", "cursorParagraph");

    private final ScratchpadContainerRepository containerRepository;
    private final ScratchpadNotebookRepository repository;
    private final ScratchpadWriteService writeService;
    private final JdbcTemplate jdbcTemplate;
    private final AuditLogger auditLogger;
    private final HumanNotificationStore humanNotifications;
    private final AgentActingUserContextResolver actingUserContextResolver;

    public ScratchpadService(
            ScratchpadContainerRepository containerRepository,
            ScratchpadNotebookRepository repository,
            ScratchpadWriteService writeService,
            JdbcTemplate jdbcTemplate,
            AuditLogger auditLogger,
            HumanNotificationStore humanNotifications,
            AgentActingUserContextResolver actingUserContextResolver) {
        this.containerRepository = containerRepository;
        this.repository = repository;
        this.writeService = writeService;
        this.jdbcTemplate = jdbcTemplate;
        this.auditLogger = auditLogger;
        this.humanNotifications = humanNotifications;
        this.actingUserContextResolver = actingUserContextResolver;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> list(String ownerType, UUID ownerId, boolean includeArchived) {
        ScratchpadWire.requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        Instant now = Instant.now();
        Optional<ScratchpadContainer> existing =
                containerRepository.findByOwner(ownerType, ownerId);
        if (existing.isEmpty()) {
            return ScratchpadWire.listView(null, List.of(), now);
        }
        ScratchpadContainer container = existing.orElseThrow();
        List<ScratchpadNotebook> notebooks = includeArchived
                ? repository.findByContainerIdOrderByArchivedAtAscUpdatedAtDesc(container.getId())
                : repository.findByContainerIdAndArchivedAtIsNullOrderByUpdatedAtDesc(
                        container.getId());
        return ScratchpadWire.listView(container, notebooks, now);
    }

    public Map<String, Object> create(String ownerType, UUID ownerId, Map<String, Object> input) {
        return writeService.create(ownerType, ownerId, input);
    }

    public Map<String, Object> save(String ownerType, UUID ownerId, UUID notebookId,
                                    Map<String, Object> input) {
        return writeService.save(ownerType, ownerId, notebookId, input);
    }

    public Map<String, Object> append(String ownerType, UUID ownerId, UUID notebookId,
                                      Map<String, Object> input) {
        return writeService.append(ownerType, ownerId, notebookId, input);
    }

    public Map<String, Object> replaceRange(String ownerType, UUID ownerId, UUID notebookId,
                                            Map<String, Object> input) {
        return writeService.replaceRange(ownerType, ownerId, notebookId, input);
    }

    public Map<String, Object> clear(String ownerType, UUID ownerId, UUID notebookId,
                                     Map<String, Object> input) {
        return writeService.clear(ownerType, ownerId, notebookId, input);
    }

    public Map<String, Object> archive(String ownerType, UUID ownerId, UUID notebookId,
                                       Map<String, Object> input) {
        return writeService.archive(ownerType, ownerId, notebookId, input);
    }

    public Map<String, Object> restore(String ownerType, UUID ownerId, UUID notebookId,
                                       Map<String, Object> input) {
        return writeService.restore(ownerType, ownerId, notebookId, input);
    }

    public Map<String, Object> importFile(String ownerType, UUID ownerId, UUID notebookId,
                                          UUID contextWorkspaceId, Map<String, Object> input) {
        return writeService.importFile(ownerType, ownerId, notebookId, contextWorkspaceId, input);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> export(String ownerType, UUID ownerId, UUID notebookId) {
        ScratchpadWire.requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        Instant now = Instant.now();
        ScratchpadContainer container = containerRepository.findByOwner(ownerType, ownerId)
                .orElseThrow(ScratchpadWire::notFound);
        ScratchpadNotebook notebook = repository.findByIdAndContainerId(notebookId, container.getId())
                .filter(value -> value.isReadable(now))
                .orElseThrow(ScratchpadWire::notFound);
        return ScratchpadWire.exportView(notebook, container, now, "notebook.export");
    }

    @Transactional(readOnly = true)
    public Map<String, Object> metadata(String ownerType, UUID ownerId, UUID notebookId) {
        ScratchpadWire.requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        Instant now = Instant.now();
        ScratchpadContainer container = containerRepository.findByOwner(ownerType, ownerId)
                .orElseThrow(ScratchpadWire::notFound);
        ScratchpadNotebook notebook = repository.findByIdAndContainerId(notebookId, container.getId())
                .orElseThrow(ScratchpadWire::notFound);
        return ScratchpadWire.notebookView(notebook, container, now);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> read(String ownerType, UUID ownerId, UUID notebookId,
                                    Map<String, Object> input) {
        ScratchpadWire.validateOptionalFields(input, READ_KEYS);
        ScratchpadWire.requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        Instant now = Instant.now();
        ScratchpadContainer container = containerRepository.findByOwner(ownerType, ownerId)
                .orElseThrow(ScratchpadWire::notFound);
        ScratchpadNotebook notebook = repository.findByIdAndContainerId(notebookId, container.getId())
                .filter(value -> value.isReadable(now))
                .orElseThrow(ScratchpadWire::notFound);
        ScratchpadWire.validateCursor(notebook, input);
        String mode = ScratchpadWire.optionalString(input, "mode", "lines");
        return switch (mode) {
            case "lines" -> ScratchpadWire.readLines(notebook, container, input, now, false, 1);
            case "paragraphs" -> ScratchpadWire.readParagraphs(notebook, container, input, now);
            case "skip_empty" -> ScratchpadWire.readLines(
                    notebook, container, input, now, true, 1);
            case "sampled" -> ScratchpadWire.readLines(
                    notebook, container, input, now, false, sampledStep(input));
            case "search" -> ScratchpadWire.readSearch(notebook, container, input, now);
            default -> throw ScratchpadWire.invalid(
                    "mode must be lines, paragraphs, skip_empty, sampled or search");
        };
    }

    @Transactional(readOnly = true)
    public Optional<ReadableNotebook> findReadableNotebook(UUID notebookId) {
        if (notebookId == null) {
            return Optional.empty();
        }
        jdbcTemplate.queryForList(
                "SELECT set_config('app.scratchpad_admin_read', 'on', true)");
        Instant now = Instant.now();
        Optional<ScratchpadNotebook> notebook = repository.findById(notebookId)
                .filter(value -> value.isReadable(now));
        if (notebook.isEmpty()) {
            return Optional.empty();
        }
        return containerRepository.findById(notebook.orElseThrow().getContainerId())
                .map(container -> new ReadableNotebook(notebook.orElseThrow(), container));
    }

    @Transactional
    public Map<String, Object> adminRead(UUID notebookId, String reason, String actorUserId) {
        if (actorUserId == null || actorUserId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authenticated user is required");
        }
        String cleanReason = reason == null ? "" : reason.trim();
        if (cleanReason.isEmpty() || cleanReason.length() > 500) {
            throw ScratchpadWire.invalid("reason must contain 1..500 characters");
        }
        UUID actor = ScratchpadWire.parseUuid(actorUserId);
        bindAdminRead(actor);
        Instant now = Instant.now();
        ScratchpadNotebook notebook = repository.findById(notebookId)
                .filter(value -> value.isReadable(now))
                .orElseThrow(ScratchpadWire::notFound);
        ScratchpadContainer container = containerRepository.findById(notebook.getContainerId())
                .orElseThrow(ScratchpadWire::notFound);
        UUID recipient = noticeRecipient(container);
        UUID auditId = auditLogger.recordDurableChange(actorUserId, null, "scratchpad_admin_read",
                RESOURCE_TYPE, notebook.getId().toString(),
                "reason=" + AuditLogger.escapeField(cleanReason));
        humanNotifications.insertSecurityAccess(
                auditId, recipient, "instance_admin_access", actor, null,
                RESOURCE_TYPE, notebook.getId().toString(), cleanReason, Instant.now());
        return ScratchpadWire.exportView(notebook, container, now, "notebook.admin_read");
    }

    public Map<String, Object> runAgentTool(
            String toolName,
            UUID agentPrincipalId,
            UUID contextWorkspaceId,
            Map<String, Object> arguments) {
        ScratchpadWire.requireContext(contextWorkspaceId);
        if (agentPrincipalId == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "An Agent principal is required for Scratchpad access");
        }
        Owner owner = resolveAgentOwner(agentPrincipalId);
        if ("scratchpad_overview".equals(toolName)) {
            return list(owner.type(), owner.id(), false);
        }
        if ("scratchpad_create".equals(toolName)) {
            return writeService.create(owner.type(), owner.id(), arguments);
        }
        UUID notebookId = ScratchpadWire.requiredNotebookId(arguments);
        return switch (toolName) {
            case "scratchpad_append" ->
                    writeService.append(owner.type(), owner.id(), notebookId, arguments);
            case "scratchpad_import" -> writeService.importFile(
                    owner.type(), owner.id(), notebookId, contextWorkspaceId, arguments);
            case "scratchpad_replace_range" ->
                    writeService.replaceRange(owner.type(), owner.id(), notebookId, arguments);
            case "scratchpad_clear" ->
                    writeService.clear(owner.type(), owner.id(), notebookId, arguments);
            case "scratchpad_read" -> read(owner.type(), owner.id(), notebookId, arguments);
            default -> throw ScratchpadWire.invalid("Unknown Scratchpad tool");
        };
    }

    private Owner resolveAgentOwner(UUID agentPrincipalId) {
        return actingUserContextResolver.resolveForPrincipal(agentPrincipalId)
                .map(context -> new Owner(OWNER_USER, context.actingForUserId()))
                .orElseGet(() -> new Owner(OWNER_AGENT_PRINCIPAL, agentPrincipalId));
    }

    private record Owner(String type, UUID id) {
    }

    private static int sampledStep(Map<String, Object> input) {
        int everyN = ScratchpadWire.requiredInt(input, "everyN", 2);
        if (everyN < 2) {
            throw ScratchpadWire.invalid("everyN must be at least 2 in sampled mode");
        }
        return everyN;
    }

    private void bindPrincipal(String ownerType, UUID ownerId) {
        jdbcTemplate.queryForList(
                "SELECT set_config('app.principal_type', ?, true),"
                        + " set_config('app.principal_id', ?, true),"
                        + " set_config('app.scratchpad_admin_read', 'off', true),"
                        + " set_config('app.scratchpad_maintenance', 'off', true)",
                ownerType, ownerId.toString());
    }

    private void bindAdminRead(UUID actorUserId) {
        jdbcTemplate.queryForList(
                "SELECT set_config('app.principal_type', 'user', true),"
                        + " set_config('app.principal_id', ?, true),"
                        + " set_config('app.scratchpad_admin_read', 'on', true)",
                actorUserId.toString());
    }

    private UUID noticeRecipient(ScratchpadContainer container) {
        if (OWNER_USER.equals(container.getOwnerPrincipalType())) {
            return container.getOwnerPrincipalId();
        }
        List<UUID> owners = jdbcTemplate.query("""
                SELECT agent_owner_user_id
                FROM agent_principals
                WHERE id = ?
                """, (rs, rowNum) -> rs.getObject("agent_owner_user_id", UUID.class),
                container.getOwnerPrincipalId());
        if (owners.isEmpty() || owners.getFirst() == null) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "SCRATCHPAD_OWNER_NOTIFICATION_UNAVAILABLE",
                    "The notebook owner has no accountable human for a security notice");
        }
        return owners.getFirst();
    }

    public record ReadableNotebook(ScratchpadNotebook notebook, ScratchpadContainer container) {
    }
}
