package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.files.FileStorageService.ChatAttachment;
import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import com.cc01cc.p.xihe.cp.files.dto.BatchUploadResult;
import com.cc01cc.p.xihe.cp.files.dto.UploadFailure;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import com.cc01cc.p.xihe.cp.chat.service.SessionAttachmentAnchorService;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class ChatAttachmentService {

    private static final Logger logger = LoggerFactory.getLogger(ChatAttachmentService.class);
    private static final long MAX_FILE_SIZE = 500L * 1024 * 1024;
    public static final int MAX_IMAGES_PER_MESSAGE = 4;
    private static final Set<String> SUPPORTED_IMAGE_MIMES =
            Set.of("image/png", "image/jpeg", "image/webp");

    private static final Map<String, String> EXTENSION_TO_MIME = Map.ofEntries(
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"),
            Map.entry("webp", "image/webp"),
            Map.entry("svg", "image/svg+xml"),
            Map.entry("bmp", "image/bmp"),
            Map.entry("pdf", "application/pdf"),
            Map.entry("doc", "application/msword"),
            Map.entry("docx",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("txt", "text/plain"),
            Map.entry("md", "text/markdown"),
            Map.entry("json", "application/json"),
            Map.entry("csv", "text/csv"),
            Map.entry("xls", "application/vnd.ms-excel"),
            Map.entry("xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("ppt", "application/vnd.ms-powerpoint"),
            Map.entry("pptx",
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("mp3", "audio/mpeg"),
            Map.entry("wav", "audio/wav"),
            Map.entry("m4a", "audio/mp4"),
            Map.entry("ogg", "audio/ogg"),
            Map.entry("flac", "audio/flac"),
            Map.entry("aac", "audio/aac"),
            Map.entry("mp4", "video/mp4"),
            Map.entry("webm", "video/webm"),
            Map.entry("mov", "video/quicktime"),
            Map.entry("avi", "video/x-msvideo"),
            Map.entry("mkv", "video/x-matroska"));

    private final Set<String> allowedExtensions;
    private final FileStorageService storage;
    private final FileBindingService bindings;
    private final SessionAttachmentAnchorService sessionAnchor;
    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceMembershipService memberships;
    private final ObjectMapper objectMapper;
    /** MULTIUSER-001: per-owner byte gate; {@code 0 = unlimited} never blocks. */
    private final MultiuserUsageService multiuserUsage;

    public ChatAttachmentService(
            @Value("${cp.attachments.allowed-extensions:png,jpg,jpeg,gif,webp,svg,bmp,pdf,doc,docx,txt,md,json,csv,xls,xlsx,ppt,pptx,mp3,wav,m4a,ogg,flac,aac,mp4,webm,mov,avi,mkv}")
            String allowedExtensionsConfig,
            FileStorageService storage,
            FileBindingService bindings,
            SessionAttachmentAnchorService sessionAnchor,
            WorkspaceRepository workspaceRepository,
            WorkspaceMembershipService memberships,
            ObjectMapper objectMapper,
            MultiuserUsageService multiuserUsage) {
        this.allowedExtensions = parseAllowedExtensions(allowedExtensionsConfig);
        this.storage = storage;
        this.bindings = bindings;
        this.sessionAnchor = sessionAnchor;
        this.workspaceRepository = workspaceRepository;
        this.memberships = memberships;
        this.objectMapper = objectMapper;
        this.multiuserUsage = multiuserUsage;
    }

    public BatchUploadResult upload(String sessionId, List<MultipartFile> files, String userId,
                                    String workspaceId) {
        verifyWorkspaceMembership(userId, workspaceId);
        ensureSessionExists(sessionId, workspaceId, userId);

        List<AttachmentInfo> success = new ArrayList<>();
        List<UploadFailure> failed = new ArrayList<>();
        for (MultipartFile file : files) {
            String originalName = file.getOriginalFilename();
            try {
                success.add(uploadOne(file, sessionId, userId, workspaceId));
            } catch (CpApiException refusal) {
                String reason = refusal.getCode() + ": " + refusal.getMessage();
                logger.warn("Attachment upload refused session={} file={} reason={}",
                        sessionId, originalName, reason);
                failed.add(new UploadFailure(
                        originalName == null ? "unknown" : originalName, reason));
            } catch (Exception e) {
                String reason = e.getMessage() == null ? "Upload failed" : e.getMessage();
                logger.warn("Attachment upload failed session={} file={} reason={}",
                        sessionId, originalName, reason, e);
                failed.add(new UploadFailure(
                        originalName == null ? "unknown" : originalName, reason));
            }
        }
        return new BatchUploadResult(success, failed);
    }

    /**
     * MULTIUSER-001: one short transaction per file, fixed lock order {@code users} then
     * {@code sessions}.
     *
     * <p>{@link MultiuserUsageService#withBlobBytesAllowed} opens the transaction, locks the
     * owner's {@code users} row, re-counts the authoritative {@code files JOIN blob_objects}
     * bytes and only then runs the draft write. A concurrent upload therefore blocks on the same
     * row lock and re-counts after the winner commits, so the check cannot be overtaken. A
     * refusal happens before any bytes are staged; a failure after the bytes are staged leaves
     * only a GC-able object, never a {@code files}/{@code blob_objects} row that points at absent
     * content ({@link FileStorageService} contract). No network I/O runs under the lock.</p>
     */
    private AttachmentInfo uploadOne(MultipartFile file, String sessionId, String userId,
                                     String workspaceId) throws IOException {
        String originalName = file.getOriginalFilename();
        validateUpload(file);
        String mimeType = resolveMimeType(
                getExtension(originalName).toLowerCase(Locale.ROOT), file.getContentType());
        UUID ownerId = UUID.fromString(userId);
        FileStorageService.NewFile request = new FileStorageService.NewFile(
                ownerId, UUID.fromString(workspaceId), originalName,
                "chat_attachment", mimeType, Map.of());
        FileRecord stored;
        try {
            stored = multiuserUsage.withBlobBytesAllowed(
                    ownerId, file.getSize(), () -> storeDraft(file, request, sessionId));
        } catch (UploadIOException failure) {
            throw failure.ioError;
        }
        FileStorageService.FileContent content = storage.findContent(stored.id())
                .orElseThrow(() -> new FileStorageException(
                        FileStorageException.Code.FILE_NOT_FOUND,
                        "Stored attachment content disappeared"));
        logger.info("Attachment uploaded session={} fileId={} name={} size={}",
                sessionId, stored.id(), originalName, content.sizeBytes());
        return info(content);
    }

    @Transactional
    public void delete(String sessionId, String fileId, String userId, String workspaceId) {
        verifyWorkspaceMembership(userId, workspaceId);
        requireOwnedSession(sessionId, workspaceId, userId);
        ChatAttachment attachment = requireSessionAttachment(sessionId, parseFileId(fileId));
        verifyFileOwnership(attachment, userId, workspaceId);
        bindings.deleteBindingsForFile(attachment.fileId());
        bindings.retireIfUnbound(attachment.fileId());
        logger.info("Attachment deleted session={} fileId={}", sessionId, fileId);
    }

    @Transactional(readOnly = true)
    public ChatAttachment getMetadata(String sessionId, String fileId, String userId,
                                      String workspaceId) {
        verifyWorkspaceMembership(userId, workspaceId);
        requireOwnedSession(sessionId, workspaceId, userId);
        ChatAttachment attachment = requireSessionAttachment(sessionId, parseFileId(fileId));
        verifyFileOwnership(attachment, userId, workspaceId);
        return attachment;
    }

    public Optional<WorkspaceAttachmentDownload> findWorkspaceAttachmentForDownload(
            String fileId, String userId, String workspaceId) {
        UUID id;
        try {
            id = UUID.fromString(fileId);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        ChatAttachment attachment = bindings.findChatAttachment(id).orElse(null);
        if (attachment == null) {
            return Optional.empty();
        }
        Session session = sessionAnchor.findOwnedSession(
                attachment.sessionId().toString(), workspaceId, userId);
        if (session == null
                || !workspaceId.equals(attachment.content().file().workspaceId().toString())
                || !userId.equals(attachment.content().file().ownerUserId().toString())
                || workspaceRepository.findByIdAndDeletedAtIsNull(
                        UUID.fromString(workspaceId)).isEmpty()
                || !memberships.isMember(
                        UUID.fromString(workspaceId), UUID.fromString(userId))) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "File access denied");
        }
        return Optional.of(new WorkspaceAttachmentDownload(attachment.content()));
    }

    public record WorkspaceAttachmentDownload(FileStorageService.FileContent content) {
    }

    public List<AttachmentInfo> resolveForChatSubmission(List<String> fileIds, String sessionId,
                                                         String workspaceId, String userId,
                                                         String sessionUserId) {
        List<AttachmentInfo> attachments = new ArrayList<>(fileIds.size());
        for (String fileId : fileIds) {
            ChatAttachment attachment = bindings.findChatAttachment(parseFileId(fileId))
                    .orElseThrow(() -> new CpApiException(
                            HttpStatus.BAD_REQUEST, "ATTACHMENT_NOT_FOUND",
                            "Attachment not found"));
            if (!sessionId.equals(attachment.sessionId().toString())
                    || !workspaceId.equals(attachment.content().file().workspaceId().toString())
                    || !userId.equals(attachment.content().file().ownerUserId().toString())
                    || !userId.equals(sessionUserId)) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "Attachment does not belong to session");
            }
            attachments.add(info(attachment.content()));
        }
        return List.copyOf(attachments);
    }

    public List<AttachmentInfo> resolveAdmittedMessageAttachments(String attachmentsJson)
            throws IOException {
        if (attachmentsJson == null || attachmentsJson.isBlank()) {
            return List.of();
        }
        JsonNode refs = objectMapper.readTree(attachmentsJson);
        if (refs == null || !refs.isArray()) {
            throw new IllegalStateException("Admitted Follow-up attachment refs are invalid");
        }
        List<AttachmentInfo> attachments = new ArrayList<>();
        for (JsonNode ref : refs) {
            UUID fileId = parseFileId(ref.path("fileId").asText());
            FileStorageService.FileContent content = storage.findContent(fileId)
                    .orElseThrow(() -> new IllegalStateException(
                            "Admitted Follow-up File is missing"));
            attachments.add(info(content));
        }
        return List.copyOf(attachments);
    }

    public List<Map<String, Object>> imageReferencesForMessage(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return List.of();
        }
        UUID id;
        try {
            id = UUID.fromString(messageId);
        } catch (IllegalArgumentException e) {
            return List.of();
        }
        List<Map<String, Object>> references = new ArrayList<>();
        for (ChatAttachment attachment : bindings.findMessageAttachments(id)) {
            String mime = attachment.content().mimeType() == null
                    ? "" : attachment.content().mimeType().toLowerCase(Locale.ROOT);
            if (!SUPPORTED_IMAGE_MIMES.contains(mime)
                    || attachment.content().sizeBytes()
                    > AttachmentContentService.MAX_IMAGE_BYTES) {
                continue;
            }
            Map<String, Object> ref = new LinkedHashMap<>();
            ref.put("attachmentId", attachment.fileId().toString());
            ref.put("mimeType", mime);
            ref.put("sizeBytes", attachment.content().sizeBytes());
            references.add(ref);
            if (references.size() >= MAX_IMAGES_PER_MESSAGE) {
                break;
            }
        }
        return List.copyOf(references);
    }

    @Transactional
    public void deleteSessionAttachments(String sessionId) {
        UUID id = parseSessionId(sessionId);
        for (UUID fileId : bindings.deleteSessionAttachmentRows(id)) {
            bindings.softDeleteIfUnbound(fileId);
            logger.info("Session attachment retired session={} fileId={}", sessionId, fileId);
        }
    }

    @Transactional
    public void detachMessageFiles(String messageId) {
        UUID id;
        try {
            id = UUID.fromString(messageId);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Message not found", e);
        }
        List<UUID> fileIds = bindings.messageAttachmentFileIds(id);
        bindings.clearMessageBindings(id);
        for (UUID fileId : fileIds) {
            bindings.retireIfUnbound(fileId);
        }
    }

    public List<Map<String, Object>> imageReferencesFromAttachmentsJson(String attachmentsJson) {
        if (attachmentsJson == null || attachmentsJson.isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> references = new ArrayList<>();
        try {
            JsonNode parsed = objectMapper.readTree(attachmentsJson);
            if (parsed == null || !parsed.isArray()) {
                throw new IllegalStateException("Admitted attachment JSON must be an array");
            }
            for (JsonNode node : parsed) {
                String mime = node.path("type").asText("").toLowerCase(Locale.ROOT);
                long size = node.path("size").asLong(0);
                String fileId = node.path("fileId").asText("");
                if (fileId.isBlank() || !SUPPORTED_IMAGE_MIMES.contains(mime)
                        || size > AttachmentContentService.MAX_IMAGE_BYTES) {
                    continue;
                }
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("attachmentId", fileId);
                ref.put("mimeType", mime);
                ref.put("sizeBytes", size);
                references.add(ref);
                if (references.size() >= MAX_IMAGES_PER_MESSAGE) {
                    break;
                }
            }
        } catch (JacksonException e) {
            throw new IllegalStateException("Admitted attachment JSON is unreadable", e);
        }
        return List.copyOf(references);
    }

    @Transactional
    public void linkToMessage(List<String> attachmentIds, String messageId) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return;
        }
        UUID messageUuid;
        try {
            messageUuid = UUID.fromString(messageId);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Message disappeared during Chat submission", e);
        }
        UUID messageSessionId = bindings.messageSessionId(messageUuid)
                .orElseThrow(() -> new IllegalStateException(
                        "Message disappeared during Chat submission"));
        List<UUID> fileIds = new ArrayList<>(attachmentIds.size());
        for (String fileId : attachmentIds) {
            UUID id = parseFileId(fileId);
            storage.findContent(id).orElseThrow(() -> new IllegalStateException(
                    "Attachment disappeared during Chat submission"));
            Optional<FileStorageService.AttachmentBinding> existing =
                    bindings.messageBinding(id);
            if (existing.isPresent() && !messageUuid.equals(existing.get().messageId())) {
                throw new IllegalStateException(
                        "Attachment is already linked to another Chat message");
            }
            Optional<UUID> draftSessionId = bindings.draftSessionId(id);
            if (draftSessionId.isPresent() && !messageSessionId.equals(draftSessionId.get())) {
                throw new IllegalStateException(
                        "Attachment does not belong to the Chat message session");
            }
            fileIds.add(id);
        }
        bindings.deleteDraftBindings(fileIds);
        bindings.clearMessageBindings(messageUuid);
        for (int i = 0; i < fileIds.size(); i++) {
            bindings.bindMessage(messageUuid, fileIds.get(i), i);
        }
    }

    @Transactional
    public List<ChatAttachment> lockForForkCopy(List<String> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return List.of();
        }
        return bindings.lockMessageAttachments(messageIds.stream()
                .map(this::parseMessageId)
                .toList());
    }

    @Transactional
    public ChatAttachment copyForFork(UUID sourceFileId, String sourceSessionId,
                                      String sourceMessageId, String childSessionId,
                                      String childMessageId, String userId, String workspaceId) {
        ChatAttachment source = bindings.findChatAttachment(sourceFileId)
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.CONFLICT, "FORK_SOURCE_ATTACHMENT_CHANGED",
                        "A source attachment changed during fork copy"));
        if (!sourceSessionId.equals(source.sessionId().toString())
                || !sourceMessageId.equals(String.valueOf(source.messageId()))) {
            throw new CpApiException(HttpStatus.CONFLICT, "FORK_SOURCE_ATTACHMENT_CHANGED",
                    "A source attachment changed during fork copy");
        }
        verifyFileOwnership(source, userId, workspaceId);
        UUID childMessage = parseMessageId(childMessageId);
        if (!childSessionId.equals(bindings.messageSessionId(childMessage)
                .map(UUID::toString).orElse(null))) {
            throw new CpApiException(HttpStatus.CONFLICT, "FORK_SOURCE_ATTACHMENT_CHANGED",
                    "The fork child message is unavailable");
        }
        FileRecord sourceFile = source.content().file();
        FileRecord child;
        try {
            child = storage.copyLogicalFile(
                    sourceFile, new FileStorageService.NewFile(
                            UUID.fromString(userId), UUID.fromString(workspaceId),
                            sourceFile.filename(), "chat_attachment",
                            source.content().mimeType(),
                            fileMetadata(source.content().file().metadataJson())));
        } catch (FileStorageException e) {
            throw new CpApiException(HttpStatus.CONFLICT, "FORK_SOURCE_ATTACHMENT_CHANGED",
                    "A source attachment changed or became unavailable during fork copy", e);
        }
        bindings.bindMessage(childMessage, child.id(), source.position());
        return bindings.findChatAttachment(child.id()).orElseThrow(() -> new IllegalStateException(
                "Forked attachment disappeared after binding"));
    }

    @Transactional
    public void deleteForkNamespaceStrict(String cleanupRef) throws IOException {
        UUID childSessionId;
        try {
            childSessionId = UUID.fromString(cleanupRef);
        } catch (IllegalArgumentException e) {
            logger.error("Invalid fork cleanup reference");
            throw new IOException("Invalid fork cleanup reference", e);
        }
        for (UUID fileId : bindings.deleteSessionAttachmentRows(childSessionId)) {
            bindings.softDeleteIfUnbound(fileId);
        }
    }

    @Transactional
    public int cleanupOrphans(Instant cutoff) {
        int retired = bindings.retireStaleDrafts(cutoff);
        storage.collectGarbage(cutoff);
        return retired;
    }

    public long getMaxFileSize() {
        return MAX_FILE_SIZE;
    }

    private AttachmentInfo info(FileStorageService.FileContent content) {
        return new AttachmentInfo(
                content.file().id().toString(),
                content.file().filename(),
                content.mimeType(),
                content.sizeBytes(),
                "/api/v1/files/" + content.file().id());
    }

    private ChatAttachment requireSessionAttachment(String sessionId, UUID fileId) {
        ChatAttachment attachment = bindings.findChatAttachment(fileId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Attachment not found: " + fileId));
        if (!sessionId.equals(attachment.sessionId().toString())) {
            throw new IllegalArgumentException("Attachment not found: " + fileId);
        }
        return attachment;
    }

    private void ensureSessionExists(String sessionId, String workspaceId, String userId) {
        sessionAnchor.ensureExistsForAttachment(sessionId, workspaceId, userId);
    }

    private Session requireOwnedSession(String sessionId, String workspaceId, String userId) {
        Session session = sessionAnchor.findExistingSession(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Session not found"));
        if (session.isArchived()
                || !workspaceId.equals(session.getWorkspaceId())
                || !userId.equals(session.getUserId())) {
            throw new IllegalArgumentException("Session access denied");
        }
        return session;
    }

    private void verifyFileOwnership(ChatAttachment attachment, String userId,
                                     String workspaceId) {
        if (!userId.equals(attachment.content().file().ownerUserId().toString())
                || !workspaceId.equals(attachment.content().file().workspaceId().toString())) {
            throw new IllegalArgumentException("Attachment access denied");
        }
    }

    private void verifyWorkspaceMembership(String userId, String workspaceId) {
        if (workspaceId == null || userId == null) {
            throw new IllegalArgumentException("Workspace or user context missing");
        }
        if (workspaceRepository.findByIdAndDeletedAtIsNull(UUID.fromString(workspaceId)).isEmpty()
                || !memberships.isMember(
                        UUID.fromString(workspaceId), UUID.fromString(userId))) {
            throw new IllegalArgumentException("User is not a member of the workspace");
        }
    }

    private void validateUpload(MultipartFile file) {
        String originalName = file.getOriginalFilename();
        if (originalName == null || originalName.isBlank()) {
            throw new IllegalArgumentException("Filename is required");
        }
        if (originalName.contains("/") || originalName.contains("\\")) {
            throw new IllegalArgumentException("Filename contains path separators");
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            throw new IllegalArgumentException(
                    "File exceeds maximum size of " + MAX_FILE_SIZE + " bytes");
        }
        String extension = getExtension(originalName).toLowerCase(Locale.ROOT);
        if (!allowedExtensions.contains(extension)) {
            throw new IllegalArgumentException("File type not allowed: " + extension);
        }
        String contentType = file.getContentType();
        if (contentType != null && !contentType.isBlank()
                && !isKnownContentType(contentType)) {
            throw new IllegalArgumentException("MIME type not allowed: " + contentType);
        }
    }

    /**
     * Streams one upload into the draft store. A checked IOException cannot escape a lambda, so
     * the wrapper carries it back to the upload loop's existing catch block unchanged.
     */
    private FileRecord storeDraft(MultipartFile file, FileStorageService.NewFile request,
                                  String sessionId) {
        try (InputStream input = file.getInputStream()) {
            return storage.storeSessionDraft(
                    input, request, UUID.fromString(sessionId), MAX_FILE_SIZE);
        } catch (IOException failure) {
            throw new UploadIOException(failure);
        }
    }

    private static final class UploadIOException extends RuntimeException {
        private final IOException ioError;

        private UploadIOException(IOException ioError) {
            super(ioError);
            this.ioError = ioError;
        }
    }

    private String getExtension(String filename) {
        int lastDot = filename.lastIndexOf('.');
        if (lastDot == -1 || lastDot == filename.length() - 1) {
            throw new IllegalArgumentException("File must have an extension");
        }
        return filename.substring(lastDot + 1);
    }

    private String resolveMimeType(String extension, String contentType) {
        String mapped = EXTENSION_TO_MIME.get(extension);
        if (contentType != null && !contentType.isBlank()
                && !"application/octet-stream".equals(contentType)) {
            return contentType;
        }
        return mapped == null ? "application/octet-stream" : mapped;
    }

    private boolean isKnownContentType(String contentType) {
        return contentType.startsWith("image/")
                || contentType.startsWith("audio/")
                || contentType.startsWith("video/")
                || contentType.startsWith("application/")
                || contentType.startsWith("text/");
    }

    private UUID parseFileId(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Attachment id is invalid");
        }
    }

    private UUID parseSessionId(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Session not found", e);
        }
    }

    private UUID parseMessageId(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException e) {
            throw new CpApiException(HttpStatus.CONFLICT, "FORK_SOURCE_ATTACHMENT_CHANGED",
                    "The fork message identifier is invalid");
        }
    }

    private Map<String, Object> fileMetadata(String metadataJson) {
        if (metadataJson == null || metadataJson.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(metadataJson,
                    new tools.jackson.core.type.TypeReference<Map<String, Object>>() { });
        } catch (JacksonException e) {
            throw new IllegalStateException("Attachment metadata is unreadable", e);
        }
    }

    private Set<String> parseAllowedExtensions(String config) {
        if (config == null || config.isBlank()) {
            return Collections.emptySet();
        }
        return config.toLowerCase(Locale.ROOT).lines()
                .flatMap(line -> java.util.Arrays.stream(line.split(",")))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .collect(Collectors.toSet());
    }
}
