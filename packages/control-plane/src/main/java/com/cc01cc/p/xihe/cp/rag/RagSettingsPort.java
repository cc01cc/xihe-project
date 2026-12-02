package com.cc01cc.p.xihe.cp.rag;

import java.util.UUID;

/** Resolves RAG-owned settings without importing the config implementation. */
public interface RagSettingsPort {

    String resolve(String domain, String key, UUID userId, UUID workspaceId);
}
