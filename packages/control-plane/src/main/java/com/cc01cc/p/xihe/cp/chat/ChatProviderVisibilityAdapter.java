package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import org.springframework.stereotype.Component;

/** Chat-owned adapter for the provider connection visibility check. */
@Component
public class ChatProviderVisibilityAdapter implements ChatProviderVisibilityPort {

    private final ProviderConnectionService connections;

    public ChatProviderVisibilityAdapter(ProviderConnectionService connections) {
        this.connections = connections;
    }

    @Override
    public View requireVisible(String connectionId) {
        ProviderConnection connection = connections.requireVisible(connectionId);
        return new View(connection.getId().toString(), connection.getProviderId(),
                connection.getLabel(), connection.isEnabled(), connection.getStatus(),
                connection.getLastErrorCode(), connection.getLastVerifiedAt());
    }
}
