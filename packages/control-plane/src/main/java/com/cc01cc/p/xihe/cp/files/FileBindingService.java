package com.cc01cc.p.xihe.cp.files;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Typed bindings for CP-owned files. Physical bytes and file rows stay in FileStorageService. */
@Service
@Transactional
public class FileBindingService {

    private final FileStorageService storage;
    private final JdbcTemplate jdbc;

    public FileBindingService(FileStorageService storage, JdbcTemplate jdbc) {
        this.storage = storage;
        this.jdbc = jdbc;
    }

    public Optional<FileStorageService.ChatAttachment> findChatAttachment(UUID fileId) {
        FileStorageService.FileContent content = storage.findContent(fileId).orElse(null);
        if (content == null) {
            return Optional.empty();
        }
        List<FileStorageService.AttachmentBinding> messages = jdbc.query(
                "SELECT m.session_id, ma.message_id, ma.position"
                        + " FROM message_attachments ma"
                        + " JOIN messages m ON m.id = ma.message_id"
                        + " WHERE ma.file_id = ?",
                (rs, rowNum) -> new FileStorageService.AttachmentBinding(
                        rs.getObject("session_id", UUID.class),
                        rs.getObject("message_id", UUID.class),
                        rs.getInt("position")),
                fileId);
        if (!messages.isEmpty()) {
            return Optional.of(new FileStorageService.ChatAttachment(
                    content, messages.getFirst()));
        }
        List<FileStorageService.AttachmentBinding> drafts = jdbc.query(
                "SELECT session_id, position FROM session_draft_files WHERE file_id = ?",
                (rs, rowNum) -> new FileStorageService.AttachmentBinding(
                        rs.getObject("session_id", UUID.class), null, rs.getInt("position")),
                fileId);
        return drafts.stream().findFirst()
                .map(binding -> new FileStorageService.ChatAttachment(content, binding));
    }

    public List<FileStorageService.ChatAttachment> findMessageAttachments(UUID messageId) {
        if (messageId == null) {
            return List.of();
        }
        List<UUID> fileIds = messageAttachmentFileIds(messageId);
        if (fileIds.isEmpty()) {
            return List.of();
        }
        List<FileStorageService.AttachmentBinding> bindings = jdbc.query(
                "SELECT m.session_id, ma.message_id, ma.position"
                        + " FROM message_attachments ma"
                        + " JOIN messages m ON m.id = ma.message_id"
                        + " WHERE ma.message_id = ? ORDER BY ma.position",
                (rs, rowNum) -> new FileStorageService.AttachmentBinding(
                        rs.getObject("session_id", UUID.class),
                        rs.getObject("message_id", UUID.class),
                        rs.getInt("position")),
                messageId);
        Map<UUID, FileStorageService.FileContent> contents = new HashMap<>();
        storage.findContents(fileIds)
                .forEach(content -> contents.put(content.file().id(), content));
        List<FileStorageService.ChatAttachment> result = new ArrayList<>();
        for (int i = 0; i < fileIds.size(); i++) {
            FileStorageService.FileContent content = contents.get(fileIds.get(i));
            if (content != null) {
                result.add(new FileStorageService.ChatAttachment(content, bindings.get(i)));
            }
        }
        return List.copyOf(result);
    }

    public List<FileStorageService.ChatAttachment> lockMessageAttachments(
            Collection<UUID> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = List.copyOf(messageIds);
        String placeholders = String.join(
                ",", java.util.Collections.nCopies(ids.size(), "?"));
        List<UUID> fileIds = jdbc.queryForList(
                "SELECT file_id FROM message_attachments WHERE message_id IN ("
                        + placeholders + ") ORDER BY file_id",
                UUID.class, ids.toArray());
        List<FileStorageService.ChatAttachment> result = new ArrayList<>();
        for (UUID fileId : fileIds) {
            jdbc.queryForList(
                    "SELECT id FROM files WHERE id = ? AND status = 'active' FOR UPDATE",
                    UUID.class, fileId);
            findChatAttachment(fileId)
                    .filter(attachment -> attachment.messageId() != null)
                    .ifPresent(result::add);
        }
        return List.copyOf(result);
    }

    public void bindMessage(UUID messageId, UUID fileId, int position) {
        jdbc.update(
                "INSERT INTO message_attachments (message_id, file_id, position)"
                        + " VALUES (?, ?, ?)",
                messageId, fileId, position);
    }

    public void deleteDraftBindings(Collection<UUID> fileIds) {
        if (fileIds == null || fileIds.isEmpty()) {
            return;
        }
        List<UUID> ids = List.copyOf(fileIds);
        String placeholders = String.join(
                ",", java.util.Collections.nCopies(ids.size(), "?"));
        jdbc.update("DELETE FROM session_draft_files WHERE file_id IN ("
                + placeholders + ")", ids.toArray());
    }

    public Optional<UUID> draftSessionId(UUID fileId) {
        return jdbc.queryForList(
                        "SELECT session_id FROM session_draft_files WHERE file_id = ?",
                        UUID.class, fileId)
                .stream().findFirst();
    }

    public Optional<FileStorageService.AttachmentBinding> messageBinding(UUID fileId) {
        return jdbc.query(
                        "SELECT m.session_id, ma.message_id, ma.position"
                                + " FROM message_attachments ma"
                                + " JOIN messages m ON m.id = ma.message_id"
                                + " WHERE ma.file_id = ?",
                        (rs, rowNum) -> new FileStorageService.AttachmentBinding(
                                rs.getObject("session_id", UUID.class),
                                rs.getObject("message_id", UUID.class),
                                rs.getInt("position")),
                        fileId)
                .stream().findFirst();
    }

    public Optional<UUID> messageSessionId(UUID messageId) {
        return jdbc.queryForList(
                        "SELECT session_id FROM messages WHERE id = ?",
                        UUID.class, messageId)
                .stream().findFirst();
    }

    public void clearMessageBindings(UUID messageId) {
        jdbc.update("DELETE FROM message_attachments WHERE message_id = ?", messageId);
    }

    public List<UUID> messageAttachmentFileIds(UUID messageId) {
        return jdbc.queryForList(
                "SELECT file_id FROM message_attachments WHERE message_id = ? ORDER BY position",
                UUID.class, messageId);
    }

    public void deleteBindingsForFile(UUID fileId) {
        jdbc.update("DELETE FROM session_draft_files WHERE file_id = ?", fileId);
        jdbc.update("DELETE FROM message_attachments WHERE file_id = ?", fileId);
    }

    public void retireIfUnbound(UUID fileId) {
        jdbc.update(
                "UPDATE files SET status = 'deleted', deleted_at = NOW()"
                        + " WHERE id = ? AND status = 'active'"
                        + " AND NOT EXISTS (SELECT 1 FROM message_attachments ma"
                        + "   WHERE ma.file_id = ?)"
                        + " AND NOT EXISTS (SELECT 1 FROM session_draft_files sd"
                        + "   WHERE sd.file_id = ?)",
                fileId, fileId, fileId);
    }

    public List<UUID> deleteSessionAttachmentRows(UUID sessionId) {
        List<UUID> fileIds = jdbc.queryForList(
                "SELECT file_id FROM session_draft_files WHERE session_id = ?"
                        + " UNION "
                        + "SELECT ma.file_id FROM message_attachments ma"
                        + " JOIN messages m ON m.id = ma.message_id"
                        + " WHERE m.session_id = ?",
                UUID.class, sessionId, sessionId);
        jdbc.update("DELETE FROM session_draft_files WHERE session_id = ?", sessionId);
        jdbc.update(
                "DELETE FROM message_attachments WHERE message_id IN"
                        + " (SELECT id FROM messages WHERE session_id = ?)",
                sessionId);
        return List.copyOf(fileIds);
    }

    public void softDeleteIfUnbound(UUID fileId) {
        retireIfUnbound(fileId);
    }

    public int retireStaleDrafts(Instant cutoff) {
        List<UUID> fileIds = jdbc.queryForList(
                "SELECT file_id FROM session_draft_files WHERE created_at < ?",
                UUID.class, Timestamp.from(cutoff));
        if (fileIds.isEmpty()) {
            return 0;
        }
        deleteDraftBindings(fileIds);
        for (UUID fileId : fileIds) {
            retireIfUnbound(fileId);
        }
        return fileIds.size();
    }
}
