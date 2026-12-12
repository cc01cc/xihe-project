package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

public final class ChatBindingTestSupport {
    private static final String FIXTURE_API_TYPE_ID = "openai-chat-completions";
    private static final int FIXTURE_API_TYPE_VERSION = 1;
    private static final String FIXTURE_MODEL_DISCOVERY = "remote-models";
    private ChatBindingTestSupport() {
    }
    private static com.cc01cc.p.xihe.cp.credentials.CredentialService credentialService;
    public static void setCredentialService(
            com.cc01cc.p.xihe.cp.credentials.CredentialService service) {
        credentialService = service;
    }
    public static ProviderConnection ensureChatConnection(ProviderConnectionRepository connections,
                                                          String ownerType, String ownerId, String connectionKey) {
        return ensureChatConnection(connections, ownerType, ownerId, connectionKey, "custom-openai-compatible");
    }
    public static ProviderConnection ensureChatConnection(ProviderConnectionRepository connections,
                                                          String ownerType, String ownerId, String connectionKey,
                                                          String providerId) {
        var existing = connections.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                ownerType, ownerId, providerId, connectionKey);
        if (existing.isPresent()) {
            ProviderConnection reused = existing.get();
            requireFixtureShape(reused);
            return reused;
        }
        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setOwnerType(ownerType);
        connection.setOwnerId(ownerId);
        connection.setProviderId(providerId);
        connection.setConnectionKey(connectionKey);
        connection.setApiTypeId(FIXTURE_API_TYPE_ID);
        connection.setApiTypeVersion(FIXTURE_API_TYPE_VERSION);
        connection.setLabel(fixtureLabel(connectionKey));
        connection.setModelDiscovery(FIXTURE_MODEL_DISCOVERY);
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_READY);
        connection.setRevision(1L);
        if (credentialService != null) {
            connection.setCredentialId(credentialService.create(
                    new com.cc01cc.p.xihe.cp.credentials.CredentialService.CreateRequest(
                            ownerType, ownerId, "chat fixture " + connectionKey,
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.KIND_TOKEN,
                            com.cc01cc.p.xihe.cp.credentials.entity.Credential.TIER_LEASE,
                            com.cc01cc.p.xihe.cp.credentials.CredentialService.SecretPayload
                                    .ofToken("fixture-token")),
                    ownerId).getId());
        }
        return connections.saveAndFlush(connection);
    }
    private static String fixtureLabel(String connectionKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(connectionKey.getBytes(StandardCharsets.UTF_8));
            return "chat binding fixture " + HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException cause) {
            throw new IllegalStateException("SHA-256 unavailable for fixture label", cause);
        }
    }
    private static void requireFixtureShape(ProviderConnection connection) {
        boolean sameShape = FIXTURE_API_TYPE_ID.equals(connection.getApiTypeId())
                && connection.getApiTypeVersion() == FIXTURE_API_TYPE_VERSION
                && FIXTURE_MODEL_DISCOVERY.equals(connection.getModelDiscovery())
                && connection.isEnabled()
                && ProviderConnection.STATUS_READY.equals(connection.getStatus());
        if (!sameShape) {
            throw new IllegalStateException(
                    "chat binding fixture key was reused with a different shape: " + connection.getId());
        }
    }
    public static void bind(Session session, ProviderConnection connection,
                            ApiRequestTemplateService templates) {
        if (session.getConfigSnapshot() == null) {
            var snapshot = JsonNodeFactory.instance.objectNode();
            snapshot.set("values", JsonNodeFactory.instance.objectNode());
            session.setConfigSnapshot(snapshot);
        }
        if (session.getModelProvider() == null) {
            session.setModelProvider("custom-openai-compatible");
        }
        if (session.getModelName() == null) {
            session.setModelName("wire-model");
        }
        session.setProviderConnectionId(connection.getId().toString());
        session.setConnectionRevision(connection.getRevision());
        JsonNode ref = templates.builtinRef(connection.getApiTypeId(), connection.getApiTypeVersion());
        session.setContextTemplateLayer(ref.path("layer").asText());
        session.setContextTemplateId(UUID.fromString(ref.path("templateId").asText()));
        session.setContextTemplateVersion(ref.path("version").asInt());
    }
    public static void bindNewChatConnection(Session session, ProviderConnectionRepository connections,
                                             ApiRequestTemplateService templates, String userId) {
        String key = "chat-" + session.getId();
        bind(session, ensureChatConnection(connections, "USER", userId, key), templates);
    }
}
