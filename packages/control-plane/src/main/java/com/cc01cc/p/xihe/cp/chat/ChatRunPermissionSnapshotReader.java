package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.run.RunPermissionSnapshotReader;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import tools.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** Chat-owned adapter for the policy run-root read contract. */
@Component
public class ChatRunPermissionSnapshotReader implements RunPermissionSnapshotReader {

    private final ChatRunRepository runs;

    public ChatRunPermissionSnapshotReader(ChatRunRepository runs) {
        this.runs = runs;
    }

    @Override
    public Optional<JsonNode> snapshotForRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        try {
            return runs.findById(UUID.fromString(runId))
                    .map(ChatRun::getPermissionSnapshot)
                    .map(JsonNode::deepCopy);
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    @Override
    public String workspaceIdForRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return null;
        }
        try {
            return runs.findById(UUID.fromString(runId))
                    .map(ChatRun::getWorkspaceId)
                    .orElse(null);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    @Override
    public Optional<String> workingRootIdForRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        try {
            return runs.findById(UUID.fromString(runId))
                    .map(ChatRun::getWorkingRoot)
                    .map(root -> root.getRootId())
                    .filter(rootId -> rootId != null)
                    .map(UUID::toString);
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }
}
