package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A Session admitted without a model bundle freezes {@code source=pinned}: the template ref only.
 * The target Run then resolves its own connection, so the frozen snapshot must carry the resolved
 * wire contract before dispatch — the Agent validates apiType and connection identity against it
 * and rejects a pinned snapshot that lacks them.
 */
final class PinnedSnapshotBinder {

    private PinnedSnapshotBinder() {
    }

    static void bind(ChatRun run, ProviderConnectionService connections,
                     String providerConnectionId, Long connectionRevision) {
        JsonNode snapshot = run.getContextTemplateSnapshot();
        if (snapshot == null || !snapshot.isObject() || !"pinned".equals(snapshot.path("source").asText(""))) {
            return;
        }
        if (providerConnectionId == null || providerConnectionId.isBlank()) {
            return;
        }
        if (connections == null) {
            throw new IllegalStateException("provider connection service is unavailable");
        }
        ProviderConnection connection = connections.requireVisibleForRun(
                providerConnectionId, run.getUserId(), run.getWorkspaceId());
        ObjectNode bound = ((ObjectNode) snapshot).deepCopy();
        bound.put("apiTypeId", connection.getApiTypeId());
        bound.put("apiTypeVersion", connection.getApiTypeVersion());
        bound.put("providerConnectionId", providerConnectionId);
        if (connectionRevision != null) {
            bound.put("connectionRevision", connectionRevision);
        }
        JsonNode template = bound.get("template");
        if (template != null && template.isObject()) {
            ObjectNode templateNode = (ObjectNode) template;
            templateNode.put("apiTypeId", connection.getApiTypeId());
            templateNode.put("apiTypeVersion", connection.getApiTypeVersion());
        }
        run.setContextTemplateSnapshot(bound);
    }
}
