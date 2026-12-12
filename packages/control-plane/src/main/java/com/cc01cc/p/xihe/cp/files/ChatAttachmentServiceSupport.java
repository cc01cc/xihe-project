package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Extracted helpers. */
final class ChatAttachmentServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(ChatAttachmentService.class);
    private final ChatAttachmentService owner;
    private final Set<String> allowedExtensions;
    private final FileStorageService storage;
    private final ObjectMapper objectMapper;

    ChatAttachmentServiceSupport(ChatAttachmentService owner, Set<String> allowedExtensions,
                                 FileStorageService storage, ObjectMapper objectMapper) {
        this.owner = owner;
        this.allowedExtensions = allowedExtensions;
        this.storage = storage;
        this.objectMapper = objectMapper;
    }
    void validateUpload(MultipartFile file) {
        String originalName = file.getOriginalFilename();
        if (originalName == null || originalName.isBlank()) {
            throw new IllegalArgumentException("Filename is required");
        }
        if (originalName.contains("/") || originalName.contains("\\")) {
            throw new IllegalArgumentException("Filename contains path separators");
        }
        if (file.getSize() > ChatAttachmentService.MAX_FILE_SIZE) {
            throw new IllegalArgumentException(
                    "File exceeds maximum size of " + ChatAttachmentService.MAX_FILE_SIZE + " bytes");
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
    FileRecord storeDraft(MultipartFile file, FileStorageService.NewFile request,
                                  String sessionId) {
        try (InputStream input = file.getInputStream()) {
            return storage.storeSessionDraft(
                    input, request, UUID.fromString(sessionId), ChatAttachmentService.MAX_FILE_SIZE);
        } catch (IOException failure) {
            throw new ChatAttachmentService.UploadIOException(failure);
        }
    }
    String getExtension(String filename) {
        int lastDot = filename.lastIndexOf('.');
        if (lastDot == -1 || lastDot == filename.length() - 1) {
            throw new IllegalArgumentException("File must have an extension");
        }
        return filename.substring(lastDot + 1);
    }
    String resolveMimeType(String extension, String contentType) {
        String mapped = ChatAttachmentService.EXTENSION_TO_MIME.get(extension);
        if (contentType != null && !contentType.isBlank()
                && !"application/octet-stream".equals(contentType)) {
            return contentType;
        }
        return mapped == null ? "application/octet-stream" : mapped;
    }
    boolean isKnownContentType(String contentType) {
        return contentType.startsWith("image/")
                || contentType.startsWith("audio/")
                || contentType.startsWith("video/")
                || contentType.startsWith("application/")
                || contentType.startsWith("text/");
    }
    UUID parseFileId(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Attachment id is invalid");
        }
    }
    UUID parseSessionId(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Session not found", e);
        }
    }
    UUID parseMessageId(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException e) {
            throw new CpApiException(HttpStatus.CONFLICT, "FORK_SOURCE_ATTACHMENT_CHANGED",
                    "The fork message identifier is invalid");
        }
    }
    Map<String, Object> fileMetadata(String metadataJson) {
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
    static Set<String> parseAllowedExtensions(String config) {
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
