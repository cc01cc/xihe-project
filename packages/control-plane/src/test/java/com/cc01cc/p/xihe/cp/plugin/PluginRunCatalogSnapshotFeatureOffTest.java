package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestPropertySource(properties = {
        "cp.plugin.enabled=false",
        "cp.plugin.advisory-lock=false"
})
class PluginRunCatalogSnapshotFeatureOffTest extends AbstractH2Test {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    @Autowired
    private SessionPluginBindingRepository attachments;
    @Autowired
    private SessionRepository sessions;
    @Autowired
    private ChatRunRepository runs;
    @Autowired
    private PluginRunCatalogSnapshotService snapshots;
    @Test
    void captureAnswersNotCapturedWhileTheFeatureIsOff() {
        UUID workspaceId = UUID.randomUUID();
        Session session = new Session(workspaceId.toString(), UUID.randomUUID().toString(),
                "feature off fixture");
        session.setId(UUID.randomUUID());
        sessions.saveAndFlush(session);
        ObjectNode snapshot = MAPPER.createObjectNode();
        String pluginId = "official.leftover";
        snapshot.put("bindingId", UUID.randomUUID().toString());
        snapshot.put("pluginId", pluginId);
        snapshot.put("version", "1.0.0");
        snapshot.put("digest", "sha256:" + pluginId);
        snapshot.put("state", "enabled");
        attachments.saveAndFlush(new SessionPluginBinding(session.getId(), UUID.randomUUID(),
                snapshot, 4));
        assertEquals(4, attachments.maxRevision(session.getId()),
                "the fixture does carry attachment rows, so the empty answer below is the flag's");
        JsonNode captured = snapshots.capture(session.getId());
        assertTrue(captured.isEmpty(),
                "PLAN-0691/D-66: feature off means the Run is admitted with {} (not captured), not a frozen"
                        + " catalog of rows the feature-off routes could not have produced");
        assertTrue(snapshots.capture(null).isEmpty(), "no session means nothing to capture");
    }
    @Test
    void aFeatureOffRunIsParsedAsNotCaptured() {
        String runId = UUID.randomUUID().toString();
        ChatRun run = new ChatRun(runId, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), "idem-" + runId, "request-hash", "provider", "model",
                "none", "accepted");
        run.setBranchId(UUID.randomUUID().toString());
        runs.saveAndFlush(run);
        assertTrue(run.getPluginSnapshot().isEmpty(),
                "the entity default is {} so legacy/feature-off rows need no backfill");
        assertTrue(snapshots.snapshotForRun(runId).isEmpty(),
                "and the read side answers empty instead of a zero-item snapshot");
    }
}
