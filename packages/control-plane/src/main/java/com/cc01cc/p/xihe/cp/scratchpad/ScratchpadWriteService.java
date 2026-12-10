package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadContainer;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadNotebook;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.scratchpad.repository.ScratchpadContainerRepository;
import com.cc01cc.p.xihe.cp.scratchpad.repository.ScratchpadNotebookRepository;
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
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * task-2205 write side for independent notebooks inside one owner-private container.
 *
 * <p>Every mutation is revision-bound and idempotent per container. Archive, TTL expiry and
 * restore are soft-delete transitions; no method removes content.</p>
 */
@Service
public class ScratchpadWriteService {

    private static final Set<String> TEXT_MIME_TYPES = Set.of(
            "text/plain", "text/markdown", "text/x-markdown", "application/json",
            "application/yaml", "text/yaml");

    private final ScratchpadContainerRepository containerRepository;
    private final ScratchpadNotebookRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final AuditLogger auditLogger;
    private final ChatAttachmentService attachments;
    private final FileStorageService fileStorage;

    public ScratchpadWriteService(
            ScratchpadContainerRepository containerRepository,
            ScratchpadNotebookRepository repository,
            JdbcTemplate jdbcTemplate,
            AuditLogger auditLogger,
            ChatAttachmentService attachments,
            FileStorageService fileStorage) {
        this.containerRepository = containerRepository;
        this.repository = repository;
        this.jdbcTemplate = jdbcTemplate;
        this.auditLogger = auditLogger;
        this.attachments = attachments;
        this.fileStorage = fileStorage;
    }

    @Transactional
    public Map<String, Object> create(String ownerType, UUID ownerId, Map<String, Object> input) {
        ScratchpadWire.validateFields(input, ScratchpadService.CREATE_KEYS);
        String title = ScratchpadWire.requiredTitle(input);
        String body = ScratchpadWire.optionalBody(input, "");
        ScratchpadWire.validateBodyCapacity(body);
        String hash = ScratchpadWire.writeHash("create", input);
        String operationKey = ScratchpadWire.requiredOperationKey(input);
        Instant now = Instant.now();
        ScratchpadContainer container = lockAndFindOrCreateContainer(ownerType, ownerId, now);
        ScratchpadNotebook replay = replayInContainer(container, operationKey, hash, null);
        if (replay != null) {
            return ScratchpadWire.notebookView(replay, container, now);
        }
        if (repository.countByContainerIdAndArchivedAtIsNull(container.getId())
                >= ScratchpadService.MAX_NOTEBOOKS) {
            throw ScratchpadWire.quotaExceeded(
                    "A scratchpad container may hold at most "
                            + ScratchpadService.MAX_NOTEBOOKS + " active notebooks");
        }
        int ttlDays = ScratchpadWire.ttlDays(input, ScratchpadService.DEFAULT_TTL_DAYS);
        ScratchpadNotebook created = new ScratchpadNotebook();
        created.setId(UUID.randomUUID());
        created.setContainerId(container.getId());
        created.setTitle(title);
        created.setBodyMarkdown(body);
        created.setRevision(0);
        created.setLastOpKey(operationKey);
        created.setLastOpHash(hash);
        created.setTtlDays((short) ttlDays);
        created.setExpiresAt(now.plus(ttlDays, ChronoUnit.DAYS));
        touch(container, now);
        ScratchpadNotebook saved = repository.saveAndFlush(created);
        auditLogger.recordDurableChange(null, null, "scratchpad_notebook_create",
                ScratchpadService.RESOURCE_TYPE, saved.getId().toString(), "revision=0");
        return ScratchpadWire.notebookView(saved, container, now);
    }

    @Transactional
    public Map<String, Object> save(String ownerType, UUID ownerId, UUID notebookId,
                                    Map<String, Object> input) {
        ScratchpadWire.validateFields(input, ScratchpadService.SAVE_KEYS);
        String title = ScratchpadWire.optionalTitle(input);
        String body = ScratchpadWire.optionalBody(input, null);
        if (title == null && body == null) {
            throw ScratchpadWire.invalid("title or body is required");
        }
        String hash = ScratchpadWire.writeHash("save", input);
        return writeNotebook(ownerType, ownerId, notebookId, input, "save", hash,
                notebook -> {
                    if (title != null) {
                        notebook.setTitle(title);
                    }
                    if (body != null) {
                        ScratchpadWire.validateBodyCapacity(body);
                        notebook.setBodyMarkdown(body);
                    }
                });
    }

    @Transactional
    public Map<String, Object> append(String ownerType, UUID ownerId, UUID notebookId,
                                      Map<String, Object> input) {
        ScratchpadWire.validateFields(input, ScratchpadService.APPEND_KEYS);
        String block = ScratchpadWire.requiredText(input, "body", false);
        if (NotebookDocument.utf8Bytes(block) > ScratchpadService.MAX_BODY_BYTES) {
            throw ScratchpadWire.quotaExceeded(
                    "The appended block alone exceeds notebook capacity; nothing was written");
        }
        String hash = ScratchpadWire.writeHash("append", input);
        return writeNotebook(ownerType, ownerId, notebookId, input, "append", hash,
                notebook -> {
                    String next = NotebookDocument.append(notebook.getBodyMarkdown(), block);
                    ScratchpadWire.validateBodyCapacity(next);
                    notebook.setBodyMarkdown(next);
                });
    }

    @Transactional
    public Map<String, Object> replaceRange(String ownerType, UUID ownerId, UUID notebookId,
                                            Map<String, Object> input) {
        ScratchpadWire.validateFields(input, ScratchpadService.REPLACE_KEYS);
        String body = ScratchpadWire.optionalBody(input, "");
        String hash = ScratchpadWire.writeHash("replace_range", input);
        return writeNotebook(ownerType, ownerId, notebookId, input, "replace_range", hash,
                notebook -> {
                    String next = replaceRangeBody(notebook, input, body);
                    ScratchpadWire.validateBodyCapacity(next);
                    notebook.setBodyMarkdown(next);
                });
    }

    @Transactional
    public Map<String, Object> clear(String ownerType, UUID ownerId, UUID notebookId,
                                     Map<String, Object> input) {
        ScratchpadWire.validateFields(input, ScratchpadService.CLEAR_KEYS);
        String hash = ScratchpadWire.writeHash("clear", input);
        return writeNotebook(ownerType, ownerId, notebookId, input, "clear", hash,
                notebook -> notebook.setBodyMarkdown(""));
    }

    @Transactional
    public Map<String, Object> archive(String ownerType, UUID ownerId, UUID notebookId,
                                       Map<String, Object> input) {
        ScratchpadWire.validateFields(input, ScratchpadService.ARCHIVE_KEYS);
        String hash = ScratchpadWire.writeHash("archive", input);
        return writeNotebook(ownerType, ownerId, notebookId, input, "archive", hash,
                notebook -> notebook.setArchivedAt(Instant.now()));
    }

    @Transactional
    public Map<String, Object> restore(String ownerType, UUID ownerId, UUID notebookId,
                                       Map<String, Object> input) {
        ScratchpadWire.validateFields(input, ScratchpadService.RESTORE_KEYS);
        String hash = ScratchpadWire.writeHash("restore", input);
        return writeNotebook(ownerType, ownerId, notebookId, input, "restore", hash,
                notebook -> notebook.setArchivedAt(null));
    }

    @Transactional
    public Map<String, Object> importFile(String ownerType, UUID ownerId, UUID notebookId,
                                          UUID contextWorkspaceId, Map<String, Object> input) {
        ScratchpadWire.validateFields(input, ScratchpadService.IMPORT_KEYS);
        ScratchpadWire.requireContext(contextWorkspaceId);
        if (!ScratchpadService.OWNER_USER.equals(ownerType)) {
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
        if (file.sizeBytes() > ScratchpadService.MAX_BODY_BYTES) {
            throw new CpApiException(HttpStatus.PAYLOAD_TOO_LARGE, "SCRATCHPAD_IMPORT_TOO_LARGE",
                    "The referenced file exceeds notebook capacity");
        }
        String mimeType = file.mimeType() == null ? "" : file.mimeType().toLowerCase(Locale.ROOT);
        if (!TEXT_MIME_TYPES.contains(mimeType)) {
            throw new CpApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "SCRATCHPAD_IMPORT_TEXT_REQUIRED", "Only text resources can be imported");
        }
        String importedBody = ScratchpadWire.importedBlock(
                file.file().filename(), readTextFile(file));
        String hash = ScratchpadWire.writeHash("import", input);
        return writeNotebook(ownerType, ownerId, notebookId, input, "import", hash,
                notebook -> {
                    String next = NotebookDocument.append(
                            notebook.getBodyMarkdown(), importedBody);
                    ScratchpadWire.validateBodyCapacity(next);
                    notebook.setBodyMarkdown(next);
                });
    }

    private Map<String, Object> writeNotebook(
            String ownerType,
            UUID ownerId,
            UUID notebookId,
            Map<String, Object> input,
            String operation,
            String payloadHash,
            NotebookMutation mutation) {
        ScratchpadWire.requireIdentity(ownerType, ownerId);
        bindPrincipal(ownerType, ownerId);
        long expectedRevision = ScratchpadWire.requiredRevision(input);
        String operationKey = ScratchpadWire.requiredOperationKey(input);
        Instant now = Instant.now();
        ScratchpadContainer container = lockAndFindContainer(ownerType, ownerId);
        ScratchpadNotebook notebook = repository.findByIdAndContainerId(notebookId, container.getId())
                .orElseThrow(ScratchpadWire::notFound);
        ScratchpadNotebook replay = replayInContainer(
                container, operationKey, payloadHash, notebook.getId());
        if (replay != null) {
            return ScratchpadWire.notebookView(replay, container, now);
        }
        if ("restore".equals(operation) && notebook.getArchivedAt() == null) {
            throw ScratchpadWire.notFound();
        }
        if (!"restore".equals(operation) && notebook.getArchivedAt() != null) {
            throw ScratchpadWire.notFound();
        }
        if (notebook.getRevision() != expectedRevision) {
            throw ScratchpadWire.conflict(notebook.getRevision(), expectedRevision);
        }
        if (!"restore".equals(operation) && notebook.getExpiresAt().isBefore(now)) {
            throw ScratchpadWire.expired();
        }

        mutation.apply(notebook);
        NotebookDocument.Stats stats = NotebookDocument.stats(notebook.getBodyMarkdown());
        if (stats.utf8Bytes() > ScratchpadService.MAX_BODY_BYTES) {
            throw ScratchpadWire.quotaExceeded(
                    "Notebook capacity would be exceeded; nothing was written");
        }
        int ttlDays = ScratchpadWire.ttlDays(input, notebook.getTtlDays());
        if (!"archive".equals(operation)) {
            notebook.setExpiresAt(now.plus(ttlDays, ChronoUnit.DAYS));
        }
        notebook.setTtlDays((short) ttlDays);
        notebook.setRevision(notebook.getRevision() + 1);
        notebook.setLastOpKey(operationKey);
        notebook.setLastOpHash(payloadHash);
        touch(container, now);
        auditLogger.recordDurableChange(null, null, "scratchpad_notebook_" + operation,
                ScratchpadService.RESOURCE_TYPE, notebook.getId().toString(),
                "revision=" + notebook.getRevision());
        ScratchpadNotebook saved = repository.saveAndFlush(notebook);
        return ScratchpadWire.notebookView(saved, container, now);
    }

    private ScratchpadNotebook replayInContainer(
            ScratchpadContainer container, String operationKey, String payloadHash,
            UUID expectedNotebookId) {
        Optional<ScratchpadNotebook> replay =
                repository.findByContainerIdAndLastOpKey(container.getId(), operationKey);
        if (replay.isEmpty()) {
            return null;
        }
        ScratchpadNotebook existing = replay.orElseThrow();
        if (expectedNotebookId != null && !expectedNotebookId.equals(existing.getId())) {
            throw new CpApiException(HttpStatus.CONFLICT, "SCRATCHPAD_IDEMPOTENCY_CONFLICT",
                    "The operation key was already used on another notebook");
        }
        if (!payloadHash.equals(existing.getLastOpHash())) {
            throw new CpApiException(HttpStatus.CONFLICT, "SCRATCHPAD_IDEMPOTENCY_CONFLICT",
                    "The operation key was already used with different content");
        }
        return existing;
    }

    private ScratchpadContainer lockAndFindOrCreateContainer(
            String ownerType, UUID ownerId, Instant now) {
        lockOwner(ownerType, ownerId);
        return containerRepository.findByOwnerForUpdate(ownerType, ownerId)
                .orElseGet(() -> {
                    ScratchpadContainer created = new ScratchpadContainer();
                    created.setId(UUID.randomUUID());
                    created.setOwnerPrincipalType(ownerType);
                    created.setOwnerPrincipalId(ownerId);
                    created.setHomeScope(ScratchpadService.HOME_SCOPE_INSTANCE);
                    created.setCreatedAt(now);
                    created.setUpdatedAt(now);
                    return containerRepository.saveAndFlush(created);
                });
    }

    private ScratchpadContainer lockAndFindContainer(String ownerType, UUID ownerId) {
        lockOwner(ownerType, ownerId);
        return containerRepository.findByOwnerForUpdate(ownerType, ownerId)
                .orElseThrow(ScratchpadWire::notFound);
    }

    private static void touch(ScratchpadContainer container, Instant now) {
        container.setUpdatedAt(now);
    }

    private interface NotebookMutation {
        void apply(ScratchpadNotebook notebook);
    }

    private String readTextFile(FileStorageService.FileContent file) {
        try (InputStream input = fileStorage.open(file)) {
            byte[] bytes = input.readNBytes(ScratchpadService.MAX_BODY_BYTES + 1);
            if (bytes.length > ScratchpadService.MAX_BODY_BYTES) {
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
                        + " set_config('app.scratchpad_admin_read', 'off', true),"
                        + " set_config('app.scratchpad_maintenance', 'off', true)",
                ownerType, ownerId.toString());
    }
}
