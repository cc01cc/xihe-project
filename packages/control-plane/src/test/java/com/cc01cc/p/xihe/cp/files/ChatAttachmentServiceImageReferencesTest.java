package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** PLAN-0605: the dispatch payload carries image references only (ids + metadata). */
class ChatAttachmentServiceImageReferencesTest {

    private static final UUID MESSAGE_ID = UUID.randomUUID();
    private final FileStorageService storage = mock(FileStorageService.class);
    private final FileBindingService bindings = mock(FileBindingService.class);
    private final ChatAttachmentService service = new ChatAttachmentService(
            "png,jpg,jpeg,webp",
            storage,
            bindings,
            mock(com.cc01cc.p.xihe.cp.chat.service.SessionAttachmentAnchorService.class),
            mock(WorkspaceRepository.class),
            mock(WorkspaceMembershipService.class),
            new ObjectMapper(),
            mock(com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService.class));

    private FileStorageService.ChatAttachment attachment(String mime, long size) {
        UUID fileId = UUID.randomUUID();
        FileRecord record = new FileRecord(
                fileId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "fixture", "chat_attachment", "active", "{}", Instant.now(), null);
        FileStorageService.FileContent content = new FileStorageService.FileContent(
                record, "a".repeat(64), size, mime, "aa/bb/" + "a".repeat(64), "local");
        return new FileStorageService.ChatAttachment(
                content, new FileStorageService.AttachmentBinding(
                        UUID.randomUUID(), MESSAGE_ID, 0));
    }

    @Test
    void returnsReferencesWithoutBytes() {
        FileStorageService.ChatAttachment png = attachment("image/png", 1024);
        when(bindings.findMessageAttachments(MESSAGE_ID)).thenReturn(List.of(png));

        List<Map<String, Object>> references = service.imageReferencesForMessage(
                MESSAGE_ID.toString());

        assertEquals(1, references.size());
        assertEquals(png.fileId().toString(), references.getFirst().get("attachmentId"));
        assertEquals("image/png", references.getFirst().get("mimeType"));
        assertEquals(1024L, references.getFirst().get("sizeBytes"));
        assertTrue(references.getFirst().keySet().stream()
                .noneMatch(key -> key.contains("content") || key.contains("data")));
    }

    @Test
    void skipsNonImageAndOversizedAndUnsupportedFormats() {
        when(bindings.findMessageAttachments(MESSAGE_ID)).thenReturn(List.of(
                attachment("application/pdf", 10),
                attachment("image/gif", 10),
                attachment("image/png", AttachmentContentService.MAX_IMAGE_BYTES + 1),
                attachment("image/jpeg", 10)));

        List<Map<String, Object>> references = service.imageReferencesForMessage(
                MESSAGE_ID.toString());

        assertEquals(1, references.size());
        assertEquals("image/jpeg", references.getFirst().get("mimeType"));
    }

    @Test
    void capsAtFourImagesPerMessage() {
        when(bindings.findMessageAttachments(MESSAGE_ID)).thenReturn(List.of(
                attachment("image/png", 1), attachment("image/png", 1),
                attachment("image/png", 1), attachment("image/png", 1),
                attachment("image/png", 1)));

        assertEquals(ChatAttachmentService.MAX_IMAGES_PER_MESSAGE,
                service.imageReferencesForMessage(MESSAGE_ID.toString()).size());
    }

    @Test
    void blankOrInvalidMessageIdYieldsNothing() {
        assertTrue(service.imageReferencesForMessage(null).isEmpty());
        assertTrue(service.imageReferencesForMessage("  ").isEmpty());
        assertTrue(service.imageReferencesForMessage("message-1").isEmpty());
    }
}
