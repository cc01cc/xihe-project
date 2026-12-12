package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.config.repository.ConfigAuditRepository;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import java.util.UUID;

@SpringBootTest
@ActiveProfiles("h2")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
abstract class ConfigServiceTestBase {
    @Autowired
    ConfigService configService;

    @Autowired
    ConfigKeyRegistry configKeyRegistry;

    @Autowired
    ConfigJsoncIo configJsoncIo;

    @Autowired
    com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService instanceIdentity;

    @Autowired
    ConfigJpaRepository repo;

    @Autowired
    ConfigAuditRepository auditRepo;

    @Autowired
    ProviderConnectionRepository providerConnections;

    @Autowired
    CredentialRepository credentials;

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("credentialEncryption")
    com.cc01cc.p.xihe.cp.crypto.EnvelopeEncryptionService credentialEncryption;

    final UUID userA = UUID.randomUUID();

    final UUID userB = UUID.randomUUID();

    final UUID wsA = UUID.randomUUID();

    final UUID wsB = UUID.randomUUID();

    @BeforeEach
    void cleanDb() {
        auditRepo.deleteAll();
        repo.deleteAll();
        providerConnections.deleteAll();
        credentials.deleteAll();
    }

    static final String HUMAN_ENTRY =
            "[{\"principalKind\":\"HUMAN\",\"principalId\":\"%s\",\"deliveryDefaults\":[\"cc\"]}]";

    static final String AGENT_ENTRY =
            "[{\"principalKind\":\"AGENT\",\"principalId\":\"%s\"}]";

    void saveConnection(String ownerType, String ownerId, String providerId,
                                String connectionKey, boolean enabled, String status) {
        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setOwnerType(ownerType);
        connection.setOwnerId(ownerId);
        connection.setProviderId(providerId);
        connection.setConnectionKey(connectionKey);
        connection.setApiTypeId("xiaomi".equals(providerId)
                ? "openai-responses" : "openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setLabel("test-connection");
        connection.setEnabled(enabled);
        connection.setStatus(status);
        providerConnections.save(connection);
    }

    void saveConnection(String ownerType, String ownerId, String providerId,
                                boolean enabled, String status) {
        saveConnection(ownerType, ownerId, providerId, "default", enabled, status);
    }

    static String profile(String providerId, String connectionKey, String model) {
        return "{\"providerId\":\"" + providerId + "\",\"connectionKey\":\""
            + connectionKey + "\",\"model\":\"" + model + "\"}";
    }

    void saveRawProfile(String layer, UUID userId, UUID workspaceId, String value) {
        ConfigEntity entity = new ConfigEntity();
        entity.setLayer(layer);
        entity.setUserId(userId);
        entity.setWorkspaceId(workspaceId);
        entity.setDomain("model-config");
        entity.setConfigKey("profile");
        entity.setConfigValue(value);
        entity.setUpdatedBy("test");
        repo.save(entity);
    }

    static final String CONTEXT_POLICY_DEFAULTS =
        "{\"agentsMdMaxBytes\":32768,\"envMaxBytes\":4096,\"fingerprintEnabled\":true,"
            + "\"keepRecentMessages\":10,\"maxInputTokens\":128000,\"pruneWindowChars\":80000,"
            + "\"recoveryBand\":0.8,\"softThresholdPct\":0.7,\"summaryProvider\":\"rule\","
            + "\"summaryTimeoutMs\":15000}";
}
