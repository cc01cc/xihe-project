package com.cc01cc.p.xihe.cp.egress;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2184: provider egress is read from the instance config on every evaluation.
 *
 * <p>The fixture store emulates the config table, not ConfigService internals. What this pins is
 * the contract the rest of CP relies on: a fresh snapshot per policy call, fail-closed empties,
 * loopback/private grants, and the exact Magpie default origin.</p>
 */
class ProviderEgressConfigTest {

    private static final InetAddress LOOPBACK;
    private static final InetAddress PUBLIC;
    private static final InetAddress PRIVATE;
    private static final InetAddress LINK_LOCAL;
    private static final String MAGPIE = "http://127.0.0.1:3425/v1";

    static {
        try {
            LOOPBACK = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
            PUBLIC = InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34});
            PRIVATE = InetAddress.getByAddress(new byte[]{10, 0, 0, 7});
            LINK_LOCAL = InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, 1, 1});
        } catch (java.net.UnknownHostException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Test
    void emptyInstanceAllowlistFailsClosedEvenForACatalogHost() {
        MutableConfig config = new MutableConfig();
        OutboundUrlPolicy policy = policy(config);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://api.deepseek.com/v1", "Base URL", true));

        assertTrue(error.getMessage().contains("allowlist"), error.getMessage());
    }

    @Test
    void instanceWriteAppliesWithoutRebuildingThePolicyOrRestartingTheJvm() {
        MutableConfig config = new MutableConfig();
        OutboundUrlPolicy policy = policy(config);

        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://api.deepseek.com/v1", "Base URL", true));

        config.put("allowedHosts", "https://api.deepseek.com");

        assertEquals("api.deepseek.com",
                policy.requireSafe("https://api.deepseek.com/v1", "Base URL", true).getHost());
    }

    @Test
    void loopbackRequiresBothTheGrantAndAMatchingAuthority() {
        MutableConfig config = new MutableConfig();
        config.put("allowedHosts", "127.0.0.1:3425");
        config.put("allowLoopback", "false");
        OutboundUrlPolicy policy = policy(config);

        IllegalArgumentException disabled = assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe(MAGPIE, "Base URL", true));
        assertTrue(disabled.getMessage().contains("loopback"), disabled.getMessage());

        config.put("allowLoopback", "true");

        assertEquals("127.0.0.1", policy.requireSafe(MAGPIE, "Base URL", true).getHost());
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("http://127.0.0.1:3426/v1", "Base URL", true));
    }

    @Test
    void magpieDefaultAddressIsUsableOnlyWithTheLoopbackGrant() {
        MutableConfig config = new MutableConfig();
        config.put("allowedHosts", "127.0.0.1:3425");
        OutboundUrlPolicy policy = policy(config);

        assertThrows(IllegalArgumentException.class,
                () -> policy.resolveForEndpoint(MAGPIE, "Base URL"));

        config.put("allowLoopback", "true");

        OutboundUrlPolicy.EndpointResolution resolved =
                policy.resolveForEndpoint(MAGPIE, "Base URL");
        assertEquals(OutboundUrlPolicy.EndpointClass.LOOPBACK, resolved.endpointClass());
        assertEquals("127.0.0.1", resolved.target().host());
        assertEquals(3425, resolved.target().port());
    }

    @Test
    void privateGrantIsIndependentOfLoopbackAndStillKeepsMetadataBlocked() {
        MutableConfig config = new MutableConfig();
        config.put("allowedHosts", "private.example,169.254.169.254");
        config.put("allowPrivate", "true");
        OutboundUrlPolicy policy = policy(config);

        assertEquals(OutboundUrlPolicy.EndpointClass.PRIVATE,
                policy.resolveForEndpoint("https://private.example/v1", "Base URL")
                        .endpointClass());
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://169.254.169.254/latest", "Base URL", true));
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe(MAGPIE, "Base URL", true));
    }

    @Test
    void seededMvpOriginsWorkWithNoEnvPresent() {
        MutableConfig config = new MutableConfig();
        config.put("allowedHosts",
                "https://api.deepseek.com:443,https://api.openai.com:443");
        OutboundUrlPolicy policy = policy(config);

        assertEquals("api.deepseek.com",
                policy.requireSafe("https://api.deepseek.com/v1", "Base URL", true).getHost());
        assertEquals("api.openai.com",
                policy.requireSafe("https://api.openai.com/v1", "Base URL", true).getHost());
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://api.anthropic.com/v1", "Base URL", true));
    }

    @Test
    void writeValidatorAcceptsEveryExistingRuleShapeAndRejectsBadEntries() {
        List<String> valid = List.of(
                "api.example.com",
                "api.example.com:8443",
                "https://api.example.com",
                "https://*.trusted.example",
                "*.trusted.example:443",
                "[::1]:18080");
        for (String entry : valid) {
            assertEquals(null, ProviderEgressConfigReader.validateAllowedHosts(entry), entry);
        }

        for (String entry : List.of(
                "api.example.com:0",
                "api.example.com:65536",
                "ftp://api.example.com",
                "https://api.example.com/path",
                "*.example.com/path",
                "api.example.com?x=1")) {
            assertTrue(ProviderEgressConfigReader.validateAllowedHosts(entry) != null, entry);
        }
    }

    @Test
    void aMalformedPersistedRowFailsClosedInsteadOfAllowingEverything() {
        MutableConfig config = new MutableConfig();
        config.put("allowedHosts", "api.example.com,/broken port:99999");
        OutboundUrlPolicy policy = policy(config);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://api.example.com/v1", "Base URL", true));
        assertTrue(error.getMessage().contains("allowlist"), error.getMessage());
    }

    @Test
    void oneRequirementEvaluatesOneSnapshot() {
        MutableConfig config = new MutableConfig();
        config.put("allowedHosts", "https://api.example.com");
        config.put("allowPrivate", "true");
        config.put("allowLoopback", "true");
        OutboundUrlPolicy policy = policy(config);

        policy.requireSafe("https://api.example.com/v1", "Base URL", true);

        assertEquals(1, config.reads.get());
    }

    private static OutboundUrlPolicy policy(MutableConfig config) {
        return policy(() -> config.snapshot());
    }

    private static OutboundUrlPolicy policy(
            java.util.function.Supplier<Map<String, String>> instance) {
        ProviderEgressConfigReader reader = new ProviderEgressConfigReader(instance);
        return new OutboundUrlPolicy(() -> reader.current(instance.get()),
                host -> List.of(host.startsWith("127.") ? LOOPBACK
                        : host.startsWith("private.") ? PRIVATE
                        : host.startsWith("169.254.") ? LINK_LOCAL
                        : PUBLIC));
    }

    private static final class MutableConfig {
        private final Map<String, String> values = new HashMap<>();
        private final AtomicInteger reads = new AtomicInteger();

        void put(String key, String value) {
            values.put(key, value);
        }

        Map<String, String> snapshot() {
            reads.incrementAndGet();
            return Map.copyOf(values);
        }
    }
}
