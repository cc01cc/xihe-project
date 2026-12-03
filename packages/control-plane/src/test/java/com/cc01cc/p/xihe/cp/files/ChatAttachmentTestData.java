package com.cc01cc.p.xihe.cp.files;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

public final class ChatAttachmentTestData {

    private static final long MAX_BYTES = 1024 * 1024;

    private ChatAttachmentTestData() {
    }

    public static FileStorageService.ChatAttachment draft(
            FileStorageService storage,
            FileBindingService bindings,
            UUID ownerId,
            UUID workspaceId,
            UUID sessionId,
            String filename,
            String mimeType,
            byte[] content) {
        FileRecord record = storage.storeSessionDraft(
                new ByteArrayInputStream(content),
                new FileStorageService.NewFile(
                        ownerId, workspaceId, filename, "chat_attachment", mimeType, Map.of()),
                sessionId,
                MAX_BYTES);
        return bindings.findChatAttachment(record.id()).orElseThrow();
    }

    public static FileStorageService.ChatAttachment textDraft(
            FileStorageService storage,
            FileBindingService bindings,
            UUID ownerId,
            UUID workspaceId,
            UUID sessionId,
            String filename) {
        return draft(storage, bindings, ownerId, workspaceId, sessionId, filename,
                "text/plain", filename.getBytes(StandardCharsets.UTF_8));
    }
}
