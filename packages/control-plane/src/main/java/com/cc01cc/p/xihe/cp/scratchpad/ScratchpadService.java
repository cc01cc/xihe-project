package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AgentActingUserContextResolver;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.ScratchpadNotebook;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.repository.ScratchpadNotebookRepository;
import com.cc01cc.p.xihe.cp.trigger.HumanNotificationStore;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * D-2006/task-2010: exactly one private temporary Markdown notebook per effective data subject.
 *
 * <p>The owner is always derived server-side. A human caller owns the human notebook; an Agent
 * in the {@code acting_user} partition writes the current user's notebook; a principal-partition
 * Agent writes its own. Notebook text is untrusted working material: no path here injects it into
 * context, promotes it to memory, or shares it across owners.</p>
 */
@Service
public class ScratchpadService {

    public static final String OWNER_USER = "user";
    public static final String OWNER_AGENT_PRINCIPAL = "agent_principal";
    public static final String HOME_SCOPE_INSTANCE = "instance";
    public static final String RESOURCE_TYPE = "scratchpad_notebook";

    public static final int MAX_BODY_BYTES = 1024 * 1024;
    public static final int DEFAULT_TTL_DAYS = 7;
    public static final int RECOVERY_DAYS = 7;
    public static final int MAX_READ_LINES = 200;
    public static final int MAX_READ_PARAGRAPHS = 100;
    public static final int MAX_SEARCH_RESULTS = 50;
    public static final int MAX_OP_KEY_LENGTH = 128;

    static final Set<Integer> TTL_OPTIONS = Set.of(3, 7, 14);
    static final Set<String> APPEND_KEYS =
            Set.of("revision", "operationKey", "body", "ttlDays");
    static final Set<String> REPLACE_KEYS =
            Set.of("revision", "operationKey", "startLine", "endLine", "body", "ttlDays");
    static final Set<String> CLEAR_KEYS = Set.of("revision", "operationKey", "ttlDays");
    static final Set<String> IMPORT_KEYS =
            Set.of("revision", "operationKey", "fileId", "ttlDays");
    static final Set<String> READ_KEYS = Set.of(
            "mode", "fromLine", "fromParagraph", "maxLines", "maxParagraphs",
            "everyN", "query", "cursorRevision", "cursorLine", "cursorParagraph");
    static final Set<String> TEXT_MIME_TYPES = Set.of(
            "text/plain", "text/markdown", "text/x-markdown", "application/json",
            "application/yaml", "text/yaml");

    /** The union a notebook write may carry; the per-operation sets stay narrower. */
    static final Set<String> WRITE_FIELDS =
            Set.of("revision", "operationKey", "body", "ttlDays", "startLine", "endLine", "fileId");
    /** Retired multi-note fields must fail loudly instead of reading as a notebook write. */
    static final Set<String> RETIRED_FIELDS = Set.of(
            "noteId", "notes", "title", "refs", "scope", "contextWorkspaceId", "ownerPrincipalId");

    private final ScratchpadNotebookRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final AuditLogger auditLogger;
    private final HumanNotificationStore humanNotifications;
    private final ChatAttachmentService attachments;
    private final FileStorageService fileStorage;
    private final AgentActingUserContextResolver actingUserContextResolver;

    public ScratchpadService(
            ScratchpadNotebookRepository repository,
            JdbcTemplate jdbcTemplate,
            AuditLogger auditLogger,
            HumanNotificationStore humanNotifications,
            ChatAttachmentService attachments,
            FileStorageService fileStorage,
            AgentActingUserContextResolver actingUserContextResolver) {
        this.repository = repository;
        this.jdbcTemplate = jdbcTemplate;
        this.auditLogger = auditLogger;
        this.humanNotifications = humanNotifications;
        this.attachments = attachments;
        this.fileStorage = fileStorage;
        this.actingUserContextResolver = actingUserContextResolver;
    }

    /** CP API: the authenticated human always owns the notebook they read or write. */
    @Transactional(readOnly = true)
    public Map<String, Object> metadata(String ownerType, UUID ownerId) {
        ScratchpadWire.requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        Instant now = Instant.now();
        ScratchpadNotebook notebook = repository.findByOwner(ownerType, ownerId).orElse(null);
        return notebook == null
                ? ScratchpadWire.emptyView(now, ownerType, ownerId)
                : ScratchpadWire.metadataView(notebook, now);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> export(String ownerType, UUID ownerId) {
        ScratchpadNotebook notebook = readView(ownerType, ownerId, Instant.now());
        Instant now = Instant.now();
        Map<String, Object> result = notebook == null
                ? ScratchpadWire.emptyView(now, ownerType, ownerId)
                : ScratchpadWire.metadataView(notebook, now);
        result.put("bodyMarkdown", notebook == null ? "" : notebook.getBodyMarkdown());
        result.put("source", "notebook.export");
        return result;
    }

    @Transactional
    public Map<String, Object> append(
            String ownerType, UUID ownerId, Map<String, Object> input) {
        ScratchpadWire.validateFields(input, APPEND_KEYS);
        String body = ScratchpadWire.requiredText(input, "body", false);
        if (NotebookDocument.utf8Bytes(body) > MAX_BODY_BYTES) {
            throw ScratchpadWire.quotaExceeded(
                    "The appended block alone exceeds notebook capacity; nothing was written");
        }
        String hash = ScratchpadWire.writeHash("append", input);
        return applyWrite(ownerType, ownerId, input, "append", hash, body);
    }

    @Transactional
    public Map<String, Object> replaceRange(
            String ownerType, UUID ownerId, Map<String, Object> input) {
        ScratchpadWire.validateFields(input, REPLACE_KEYS);
        String body = ScratchpadWire.optionalString(input, "body", "");
        String hash = ScratchpadWire.writeHash("replace_range", input);
        return applyWrite(ownerType, ownerId, input, "replace_range", hash, body);
    }

    @Transactional
    public Map<String, Object> clear(String ownerType, UUID ownerId, Map<String, Object> input) {
        ScratchpadWire.validateFields(input, CLEAR_KEYS);
        String hash = ScratchpadWire.writeHash("clear", input);
        return applyWrite(ownerType, ownerId, input, "clear", hash, "");
    }

    @Transactional
    public Map<String, Object> importFile(
            String ownerType, UUID ownerId, UUID contextWorkspaceId, Map<String, Object> input) {
        ScratchpadWire.validateFields(input, IMPORT_KEYS);
        ScratchpadWire.requireContext(contextWorkspaceId);
        if (!OWNER_USER.equals(ownerType)) {
            throw new CpApiException(HttpStatus.FORBIDDEN,
                    "SCRATCHPAD_IMPORT_USER_CONTEXT_REQUIRED",
                    "Importing a workspace file must target the acting user's notebook");
        }
        String fileId = ScratchpadWire.requiredText(input, "fileId", true);
        ChatAttachmentService.WorkspaceAttachmentDownload attachment = attachments
                .findWorkspaceAttachmentForDownload(
                        fileId, ownerId.toString(), contextWorkspaceId.toString())
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "ATTACHMENT_NOT_FOUND",
                        "The referenced workspace file was not found"));
        FileStorageService.FileContent file = attachment.content();
        if (file.sizeBytes() > MAX_BODY_BYTES) {
            throw new CpApiException(HttpStatus.PAYLOAD_TOO_LARGE, "SCRATCHPAD_IMPORT_TOO_LARGE",
                    "The referenced file exceeds notebook capacity");
        }
        String mimeType = file.mimeType() == null ? "" : file.mimeType().toLowerCase(Locale.ROOT);
        if (!TEXT_MIME_TYPES.contains(mimeType)) {
            throw new CpApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "SCRATCHPAD_IMPORT_TEXT_REQUIRED", "Only text resources can be imported");
        }
        String content = readTextFile(file);
        String importedBody = ScratchpadWire.importedBlock(file.file().filename(), content);
        String hash = ScratchpadWire.writeHash("import", input);
        return applyWrite(ownerType, ownerId, input, "import", hash, importedBody);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> read(String ownerType, UUID ownerId, Map<String, Object> input) {
        ScratchpadWire.validateOptionalFields(input, READ_KEYS);
        Instant now = Instant.now();
        ScratchpadNotebook notebook = readView(ownerType, ownerId, now);
        String mode = ScratchpadWire.optionalString(input, "mode", "lines");
        if (notebook == null) {
            return ScratchpadWire.emptyRead(now, ownerType, ownerId, mode);
        }
        ScratchpadWire.validateCursor(notebook, input);
        return switch (mode) {
            case "lines" -> ScratchpadWire.readLines(notebook, input, now, false, 1);
            case "paragraphs" -> ScratchpadWire.readParagraphs(notebook, input, now);
            case "skip_empty" -> ScratchpadWire.readLines(notebook, input, now, true, 1);
            case "sampled" -> ScratchpadWire.readLines(
                    notebook, input, now, false, sampledStep(input));
            case "search" -> ScratchpadWire.readSearch(notebook, input, now);
            default -> throw ScratchpadWire.invalid(
                    "mode must be lines, paragraphs, skip_empty, sampled or search");
        };
    }

    @Transactional(readOnly = true)
    public Map<String, Object> overview(String ownerType, UUID ownerId) {
        ScratchpadWire.requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        Instant now = Instant.now();
        ScratchpadNotebook notebook = repository.findByOwner(ownerType, ownerId).orElse(null);
        Map<String, Object> result = notebook == null
                ? ScratchpadWire.emptyView(now, ownerType, ownerId)
                : ScratchpadWire.metadataView(notebook, now);
        result.put("source", "notebook.overview");
        return result;
    }

    /**
     * task-2001: resolve one notebook by its persisted id for the owner-read controller.
     *
     * <p>This is metadata lookup, not a disclosure decision: the controller derives the owner
     * from the row and asks {@code OwnerContentDisclosure} before any body is returned. Expired
     * and soft-deleted rows remain indistinguishable from a missing one.</p>
     */
    @Transactional(readOnly = true)
    public java.util.Optional<ScratchpadNotebook> findReadableNotebook(UUID notebookId) {
        if (notebookId == null) {
            return java.util.Optional.empty();
        }
        // RLS isolates by owner, and this lookup intentionally runs before the owner is known.
        // The existing admin-read bypass is transaction-local and is used here only to fetch the
        // server-derived owner metadata; the controller returns no body until
        // OwnerContentDisclosure re-binds to that owner and grants the four-tier read.
        jdbcTemplate.queryForList(
                "SELECT set_config('app.scratchpad_admin_read', 'on', true)");
        Instant now = Instant.now();
        return repository.findById(notebookId).filter(notebook -> notebook.isReadable(now));
    }

    /**
     * D-2006 §10: break-glass read with reason, durable audit and owner notice in one transaction.
     * Only metadata leaves this method for the notice; the body goes back to the admin caller.
     */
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
        UUID recipient = noticeRecipient(notebook);
        UUID auditId = auditLogger.recordDurableChange(actorUserId, null, "scratchpad_admin_read",
                RESOURCE_TYPE, notebook.getId().toString(),
                "reason=" + AuditLogger.escapeField(cleanReason));
        humanNotifications.insertSecurityAccess(
                auditId, recipient, "instance_admin_access", actor, null,
                RESOURCE_TYPE, notebook.getId().toString(), cleanReason, Instant.now());
        Map<String, Object> result = ScratchpadWire.metadataView(notebook, now);
        result.put("bodyMarkdown", notebook.getBodyMarkdown());
        result.put("source", "notebook.admin_read");
        return result;
    }

    /**
     * Agent tools share the human document model; the owner comes from the verified run, never
     * from tool arguments. Resolving it here keeps every Agent verb on one ownership rule.
     */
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
        return switch (toolName) {
            case "scratchpad_append" -> append(owner.type(), owner.id(), arguments);
            case "scratchpad_import" -> importFile(
                    owner.type(), owner.id(), contextWorkspaceId, arguments);
            case "scratchpad_replace_range" -> replaceRange(owner.type(), owner.id(), arguments);
            case "scratchpad_clear" -> clear(owner.type(), owner.id(), arguments);
            case "scratchpad_read" -> read(owner.type(), owner.id(), arguments);
            case "scratchpad_overview" -> overview(owner.type(), owner.id());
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

    private Map<String, Object> applyWrite(
            String ownerType,
            UUID ownerId,
            Map<String, Object> input,
            String operation,
            String payloadHash,
            String block) {
        ScratchpadWire.requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        long expectedRevision = ScratchpadWire.requiredRevision(input);
        String operationKey = ScratchpadWire.requiredOperationKey(input);
        Instant now = Instant.now();
        lockOwner(ownerType, ownerId);
        ScratchpadNotebook notebook = findOrCreate(ownerType, ownerId, now, expectedRevision);

        if (operationKey.equals(notebook.getLastOpKey()) && notebook.getLastOpHash() != null) {
            if (!payloadHash.equals(notebook.getLastOpHash())) {
                throw new CpApiException(HttpStatus.CONFLICT, "SCRATCHPAD_IDEMPOTENCY_CONFLICT",
                        "The operation key was already used with different content");
            }
            return ScratchpadWire.metadataView(notebook, now);
        }
        if (notebook.getRevision() != expectedRevision) {
            throw ScratchpadWire.conflict(notebook.getRevision(), expectedRevision);
        }
        if (notebook.getExpiresAt().isBefore(now)) {
            throw new CpApiException(HttpStatus.GONE, "SCRATCHPAD_NOTEBOOK_EXPIRED",
                    "The expired notebook is awaiting recovery cleanup");
        }

        String next = switch (operation) {
            case "append", "import" -> NotebookDocument.append(notebook.getBodyMarkdown(), block);
            case "replace_range" -> replaceRangeBody(notebook, input, block);
            case "clear" -> "";
            default -> throw ScratchpadWire.invalid("Unsupported notebook operation");
        };
        if (NotebookDocument.utf8Bytes(next) > MAX_BODY_BYTES) {
            throw ScratchpadWire.quotaExceeded(
                    "Notebook capacity would be exceeded; nothing was written");
        }

        int ttlDays = ScratchpadWire.ttlDays(input, notebook.getTtlDays());
        notebook.setBodyMarkdown(next);
        notebook.setRevision(notebook.getRevision() + 1);
        notebook.setLastOpKey(operationKey);
        notebook.setLastOpHash(payloadHash);
        notebook.setTtlDays((short) ttlDays);
        // A cleared notebook is empty but readable; only TTL expiry closes reads (D-2006 §8).
        notebook.setDeletedAt(null);
        notebook.setExpiresAt(now.plus(ttlDays, ChronoUnit.DAYS));

        auditLogger.recordDurableChange(null, null, "scratchpad_notebook_" + operation,
                RESOURCE_TYPE, notebook.getId().toString(),
                "revision=" + notebook.getRevision());
        return ScratchpadWire.metadataView(repository.saveAndFlush(notebook), now);
    }

    private ScratchpadNotebook findOrCreate(
            String ownerType, UUID ownerId, Instant now, long expectedRevision) {
        ScratchpadNotebook existing = repository.findByOwnerForUpdate(ownerType, ownerId)
                .orElse(null);
        if (existing != null) {
            return existing;
        }
        if (expectedRevision != 0) {
            throw ScratchpadWire.conflict(0, expectedRevision);
        }
        ScratchpadNotebook created = new ScratchpadNotebook();
        created.setId(UUID.randomUUID());
        created.setOwnerPrincipalType(ownerType);
        created.setOwnerPrincipalId(ownerId);
        created.setHomeScope(HOME_SCOPE_INSTANCE);
        created.setBodyMarkdown("");
        created.setRevision(0);
        created.setTtlDays((short) DEFAULT_TTL_DAYS);
        created.setExpiresAt(now.plus(DEFAULT_TTL_DAYS, ChronoUnit.DAYS));
        return repository.saveAndFlush(created);
    }

    /**
     * A principal that never wrote has an empty notebook, not a 404: metadata and range reads
     * must work before the first append. An existing but expired row stays unreadable.
     */
    private ScratchpadNotebook readView(String ownerType, UUID ownerId, Instant now) {
        ScratchpadWire.requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        var existing = repository.findByOwner(ownerType, ownerId);
        if (existing.isEmpty()) {
            return null;
        }
        ScratchpadNotebook notebook = existing.orElseThrow();
        if (!notebook.isReadable(now)) {
            throw ScratchpadWire.notFound();
        }
        return notebook;
    }

    private String readTextFile(FileStorageService.FileContent file) {
        try (InputStream input = fileStorage.open(file)) {
            byte[] bytes = input.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw new CpApiException(HttpStatus.PAYLOAD_TOO_LARGE,
                        "SCRATCHPAD_IMPORT_TOO_LARGE",
                        "The referenced file exceeds notebook capacity");
            }
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "SCRATCHPAD_IMPORT_UTF8_REQUIRED",
                    "The referenced text file must be valid UTF-8", error);
        } catch (IOException error) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "SCRATCHPAD_IMPORT_FAILED",
                    "The referenced text file could not be read", error);
        }
    }

    private static int sampledStep(Map<String, Object> input) {
        int everyN = ScratchpadWire.requiredInt(input, "everyN", 2);
        if (everyN < 2) {
            throw ScratchpadWire.invalid("everyN must be at least 2 in sampled mode");
        }
        return everyN;
    }

    /** An out-of-range replace writes nothing and answers as a caller error, not a server fault. */
    private static String replaceRangeBody(
            ScratchpadNotebook notebook, Map<String, Object> input, String block) {
        try {
            return NotebookDocument.replaceRange(
                    notebook.getBodyMarkdown(),
                    ScratchpadWire.requiredInt(input, "startLine", 1),
                    ScratchpadWire.requiredInt(input, "endLine", 0),
                    block);
        } catch (NotebookDocument.ScratchpadRangeException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "SCRATCHPAD_RANGE_INVALID",
                    "The requested line range is outside revision " + notebook.getRevision()
                            + " of the notebook; re-read before writing");
        }
    }

    private void lockOwner(String ownerType, UUID ownerId) {
        jdbcTemplate.queryForList(
                "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                ownerType + ":" + ownerId);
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

    private UUID noticeRecipient(ScratchpadNotebook notebook) {
        if (OWNER_USER.equals(notebook.getOwnerPrincipalType())) {
            return notebook.getOwnerPrincipalId();
        }
        List<UUID> owners = jdbcTemplate.query("""
                SELECT agent_owner_user_id
                FROM agent_principals
                WHERE id = ?
                """, (rs, rowNum) -> rs.getObject("agent_owner_user_id", UUID.class),
                notebook.getOwnerPrincipalId());
        if (owners.isEmpty() || owners.getFirst() == null) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "SCRATCHPAD_OWNER_NOTIFICATION_UNAVAILABLE",
                    "The notebook owner has no accountable human for a security notice");
        }
        return owners.getFirst();
    }
}
