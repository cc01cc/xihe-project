package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public final class SessionViews {
    private SessionViews() {
    }
    public static Map<String, Object> toView(Session session, UUID agentPrincipalId) {
        return toView(session, agentPrincipalId, null, null);
    }
    public static Map<String, Object> toView(Session session, UUID agentPrincipalId,
                                             UUID effectiveWorkingRootId,
                                             String workingRootSource) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", session.getId());
        view.put("workspaceId", session.getWorkspaceId());
        view.put("ownerUserId", session.getUserId());
        view.put("workingRootId", session.getWorkingRootId());
        UUID effective = effectiveWorkingRootId;
        String source = workingRootSource;
        if (effective == null && session.getWorkingRootId() != null) {
            effective = session.getWorkingRootId();
            source = "session_override";
        }
        view.put("effectiveWorkingRootId", effective);
        view.put("workingRootSource", source);
        view.put("agentPrincipalId", agentPrincipalId == null ? null : agentPrincipalId.toString());
        view.put("title", session.getTitle());
        view.put("modelProvider", session.getModelProvider());
        view.put("modelName", session.getModelName());
        view.put("providerConnectionId", session.getProviderConnectionId());
        view.put("connectionRevision", session.getConnectionRevision());
        view.put("contextTemplateLayer", session.getContextTemplateLayer());
        view.put("contextTemplateId", session.getContextTemplateId());
        view.put("contextTemplateVersion", session.getContextTemplateVersion());
        view.put("isolation", session.getIsolationMode() == null
                ? Session.ISOLATION_WORKSPACE : session.getIsolationMode());
        view.put("kind", session.getKind());
        view.put("spawnedFromSessionId", session.getSpawnedFromSessionId());
        view.put("spawnedFromRunId", session.getSpawnedFromRunId());
        view.put("spawnedAt", session.getSpawnedAt() == null ? null : session.getSpawnedAt().toString());
        view.put("archived", session.isArchived());
        view.put("createdAt", session.getCreatedAt() == null ? null : session.getCreatedAt().toString());
        view.put("updatedAt", session.getUpdatedAt() == null ? null : session.getUpdatedAt().toString());
        return view;
    }
}
