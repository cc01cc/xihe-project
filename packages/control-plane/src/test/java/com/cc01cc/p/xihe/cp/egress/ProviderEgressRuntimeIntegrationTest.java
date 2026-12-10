package com.cc01cc.p.xihe.cp.egress;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.entity.ConfigAuditEntity;
import com.cc01cc.p.xihe.cp.config.repository.ConfigAuditRepository;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2184: the product policy reads provider-egress from the instance config on every call.
 *
 * <p>This runs on the migrated PostgreSQL lane, so the V292 seed is present and a config write is a
 * real config row plus config_audit row. It proves the same JVM sees the new value without rebuilding
 * the policy or restarting CP, and that an invalid write never reaches the table.</p>
 */
class ProviderEgressRuntimeIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private ConfigService configService;
    @Autowired
    private ConfigAuditRepository auditRepository;
    @Resource(name = "outboundUrlPolicy")
    private OutboundUrlPolicy policy;

    /** Each test starts from the V292 seed, not from the previous test's write. */
    @BeforeEach
    void resetInstanceEgress() {
        for (String key : List.of(ProviderEgressConfigReader.KEY_ALLOWED_HOSTS,
                ProviderEgressConfigReader.KEY_ALLOW_LOOPBACK,
                ProviderEgressConfigReader.KEY_ALLOW_PRIVATE)) {
            configService.deleteKey("instance", ProviderEgressConfigReader.DOMAIN, key,
                    "test-reset", null, null);
        }
    }

    @Test
    void seededDbOriginsWorkWithoutAnyEgressEnv() {
        assertEquals("api.deepseek.com", policy.requireSafe(
                "https://api.deepseek.com/v1", "Base URL", true).getHost());
        assertEquals("api.openai.com", policy.requireSafe(
                "https://api.openai.com/v1", "Base URL", true).getHost());
    }

    @Test
    void configWriteTakesEffectOnTheNextCallInTheSameJvmAndLeavesAudit() {
        assertThrows(IllegalArgumentException.class, () -> policy.requireSafe(
                "https://egress-new.example/v1", "Base URL", true));

        configService.putLayer("instance", ProviderEgressConfigReader.DOMAIN,
                Map.of(ProviderEgressConfigReader.KEY_ALLOWED_HOSTS,
                        "https://api.deepseek.com:443,https://egress-new.example:443"),
                "admin", null, null);

        assertEquals("egress-new.example", policy.requireSafe(
                "https://egress-new.example/v1", "Base URL", true).getHost());
        List<ConfigAuditEntity> audits = auditRepository.findAll();
        assertTrue(audits.stream().anyMatch(audit ->
                "instance".equals(audit.getLayer())
                        && ProviderEgressConfigReader.DOMAIN.equals(audit.getDomain())
                        && ProviderEgressConfigReader.KEY_ALLOWED_HOSTS.equals(audit.getConfigKey())));
    }

    @Test
    void invalidAllowlistIsRejectedBeforeTheRowIsWritten() {
        Map<String, String> before =
                configService.layerEntries("instance", ProviderEgressConfigReader.DOMAIN, null, null);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> configService.putLayer("instance", ProviderEgressConfigReader.DOMAIN,
                        Map.of(ProviderEgressConfigReader.KEY_ALLOWED_HOSTS,
                                "https://api.deepseek.com:443,broken port:99999"),
                        "admin", null, null));

        assertTrue(error.getMessage().contains("invalid entry"), error.getMessage());
        assertEquals(before, configService.layerEntries(
                "instance", ProviderEgressConfigReader.DOMAIN, null, null));
    }

    @Test
    void loopbackGrantIsARuntimeSwitchAndMagpieUsesItsDefaultAddress() {
        assertThrows(IllegalArgumentException.class, () -> policy.resolveForEndpoint(
                "http://127.0.0.1:3425/v1", "Base URL"));

        configService.putLayer("instance", ProviderEgressConfigReader.DOMAIN,
                Map.of(ProviderEgressConfigReader.KEY_ALLOWED_HOSTS, "127.0.0.1:3425",
                        ProviderEgressConfigReader.KEY_ALLOW_LOOPBACK, "true"),
                "admin", null, null);

        OutboundUrlPolicy.EndpointResolution resolved =
                policy.resolveForEndpoint("http://127.0.0.1:3425/v1", "Base URL");
        assertEquals(OutboundUrlPolicy.EndpointClass.LOOPBACK, resolved.endpointClass());
        assertEquals(3425, resolved.target().port());
    }

    @Test
    void anEmptyAllowlistStaysFailClosed() {
        configService.putLayer("instance", ProviderEgressConfigReader.DOMAIN,
                Map.of(ProviderEgressConfigReader.KEY_ALLOWED_HOSTS, ""), "admin", null, null);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://api.deepseek.com/v1", "Base URL", true));
        assertTrue(error.getMessage().contains("allowlist"), error.getMessage());
    }
}
