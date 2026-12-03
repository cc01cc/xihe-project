package com.cc01cc.p.xihe.cp.scratchpad;

import java.util.LinkedHashMap;
import java.util.Map;

final class ScratchpadWire {

    private ScratchpadWire() {
    }

    static Map<String, Object> toView(ScratchpadNote note) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", note.getId());
        view.put("ownerPrincipalId", note.getOwnerPrincipalId());
        view.put("homeScope", note.getHomeScope());
        view.put("contextWorkspaceId", note.getContextWorkspaceId());
        view.put("scope", note.getScope());
        view.put("title", note.getTitle());
        view.put("body", note.getBody());
        view.put("refs", note.getRefs());
        view.put("revision", note.getRevision());
        view.put("ttlDays", (int) note.getTtlDays());
        view.put("expiresAt", note.getExpiresAt());
        view.put("createdAt", note.getCreatedAt());
        view.put("updatedAt", note.getUpdatedAt());
        return view;
    }

    static Map<String, Object> toToolView(ScratchpadNote note, String source) {
        Map<String, Object> view = new LinkedHashMap<>(toView(note));
        view.put("source", source);
        return view;
    }
}
