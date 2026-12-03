package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.entity.Session;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

public final class ChatAttachmentTestData {

    private static final long MAX_BYTES = 1024 * 1024;

    private ChatAttachmentTestData() {
    }

    public static Session sessionWithConfigSnapshot(
            String workspaceId, String userId, UUID sessionId, String title) {
        Session session = new Session(workspaceId, userId, title);
        session.setId(sessionId);
        tools.jackson.databind.node.ObjectNode snapshot = JsonNodeFactory.instance.objectNode();
        snapshot.putObject("values");
        session.setConfigSnapshot(snapshot);
        return session;
    }

    public static void ensureBlobRoot(Path root) {
        try {
            Files.createDirectories(root.resolve("staging"));
            Files.createDirectories(root.resolve("objects"));
            Files.createDirectories(root.resolve("derived"));
            Files.createDirectories(root.resolve("quarantine"));
        } catch (IOException e) {
            throw new IllegalStateException("Could not prepare the test blob root", e);
        }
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
