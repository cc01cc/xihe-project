package com.cc01cc.p.xihe.cp.mcp;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreviewLimitsTest {
    private static final List<String> PREVIEW_SITES = List.of(
            "src/main/java/com/cc01cc/p/xihe/cp/chat/ApprovalService.java",
            "src/main/java/com/cc01cc/p/xihe/cp/mcp/McpInvocationService.java",
            "src/main/java/com/cc01cc/p/xihe/cp/mcp/McpProxyController.java",
            "src/main/java/com/cc01cc/p/xihe/cp/mcp/McpRelayToolRecorder.java");
    private static final Pattern INLINE_PREVIEW_LITERAL = Pattern.compile("substring\\(0, 4096\\)|<= 4096");
    @Test
    void boundsStayPinnedToThePersistedContractValue() {
        assertEquals(4096, PreviewLimits.ARGUMENTS_PREVIEW_CHARS);
        assertEquals(4096, PreviewLimits.APPROVAL_HISTORY_PREVIEW_CHARS);
    }
    @Test
    void toolArgumentsPreview_keepsShortInputAndTruncatesAtTheSharedBound() {
        ObjectMapper mapper = new ObjectMapper();
        assertEquals("{\"prompt\":\"hi\"}",
                McpProxyController.toolArgumentsPreview(
                        "{\"params\":{\"arguments\":{\"prompt\":\"hi\"}}}", mapper));
        String oversizedArguments = "{\"params\":{\"arguments\":{\"prompt\":\""
                + "x".repeat(PreviewLimits.ARGUMENTS_PREVIEW_CHARS) + "\"}}}";
        assertEquals(PreviewLimits.ARGUMENTS_PREVIEW_CHARS,
                McpProxyController.toolArgumentsPreview(oversizedArguments, mapper).length());
        String unparseableBody = "x".repeat(PreviewLimits.ARGUMENTS_PREVIEW_CHARS + 10);
        assertEquals(PreviewLimits.ARGUMENTS_PREVIEW_CHARS,
                McpProxyController.toolArgumentsPreview(unparseableBody, mapper).length());
    }
    @Test
    void spawnGateMovesWithTheArgumentsPreviewBound() throws Exception {
        Field gate = Class.forName("com.cc01cc.p.xihe.cp.chat.SpawnAgents")
                .getDeclaredField("MAX_SPAWN_ARGUMENTS_PREVIEW_LENGTH");
        gate.setAccessible(true);
        assertEquals(PreviewLimits.ARGUMENTS_PREVIEW_CHARS, gate.getInt(null),
                "ChatSubmissionService.MAX_SPAWN_ARGUMENTS_PREVIEW_LENGTH is the read side of the same"
                        + " contract as PreviewLimits.ARGUMENTS_PREVIEW_CHARS; the two must not diverge");
    }
    @Test
    void noPreviewSiteKeepsAnInlineBoundLiteral() throws IOException {
        for (String site : PREVIEW_SITES) {
            Path path = Path.of(site);
            assertTrue(Files.exists(path), "preview site moved; update task-71's site list: " + site);
            assertFalse(INLINE_PREVIEW_LITERAL.matcher(Files.readString(path)).find(),
                    site + " still carries the inline 4096 truncation; reference PreviewLimits instead");
        }
    }
}
