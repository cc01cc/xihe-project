package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.rag.RagSettingsPort;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Chat-owned adapter for the RAG data-plane settings lookup. */
@Component
public class ChatRagSettingsAdapter implements RagSettingsPort {

    private final ConfigService configs;

    public ChatRagSettingsAdapter(ConfigService configs) {
        this.configs = configs;
    }

    @Override
    public String resolve(String domain, String key, UUID userId, UUID workspaceId) {
        return configs.resolve(domain, key, userId, workspaceId);
    }
}
