package com.cc01cc.p.xihe.cp.egress;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OutboundUrlPolicyTest {

    /** Deterministic public answer: these cases assert policy shape, not the CI host's DNS. */
    private static final OutboundUrlPolicy.AddressResolver PUBLIC_DNS = host -> List.of(
            InetAddress.getByAddress(new byte[]{(byte) 93, (byte) 184, (byte) 216, 34}));

    @Test
    void rejectsLoopbackWhenDisabled() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("", false);

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> policy.requireSafe("https://127.0.0.1/v1", "Base URL", true));

        assertTrue(error.getMessage().contains("loopback"));
    }

    @Test
    void allowsExplicitLoopbackDevelopment() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("127.0.0.1:11434", true);

        URI uri = policy.requireSafe("http://127.0.0.1:11434/v1", "Base URL", true);

        assertEquals("127.0.0.1", uri.getHost());
    }

    @Test
    void rejectsPlainHttpForNonLoopbackHostsEvenWithLoopbackEnabled() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("api.example.com", true);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("http://api.example.com/v1", "Base URL", true));

        assertTrue(error.getMessage().contains("HTTPS"));
    }

    @Test
    void loopbackMustAlsoMatchTheHostPortAllowlist() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("127.0.0.1:18080", true);

        assertEquals("127.0.0.1", policy.requireSafe(
                "http://127.0.0.1:18080/v1", "Base URL", true).getHost());
        assertThrows(IllegalArgumentException.class, () -> policy.requireSafe(
                "http://127.0.0.1:18081/v1", "Base URL", true));
        assertThrows(IllegalArgumentException.class, () -> new OutboundUrlPolicy("", true)
                .requireSafe("http://127.0.0.1:18080/v1", "Base URL", true));
    }

    @Test
    void rejectsPrivateAndMetadataAddresses() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("", false);

        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://10.0.0.1/v1", "Base URL", true));
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://169.254.169.254/latest", "Base URL", true));
    }

    @Test
    void enforcesConfiguredHostAllowlist() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy(
                "api.example.com,*.trusted.example", false, "", PUBLIC_DNS);

        assertEquals("api.example.com",
                policy.requireSafe("https://api.example.com/v1", "Base URL", true).getHost());
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://other.example.com/v1", "Base URL", true));
    }

    @Test
    void catalogHostsDoNotBypassTheExplicitAllowlist() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("", false, "", PUBLIC_DNS);

        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://api.deepseek.com/v1", "Base URL", true));
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://dashscope.aliyuncs.com/api/v1", "Base URL", true));
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://unapproved.example/v1", "Base URL", true));

        OutboundUrlPolicy configured = new OutboundUrlPolicy(
                "https://api.deepseek.com", false, "", PUBLIC_DNS);
        assertEquals("api.deepseek.com", configured.requireSafe(
                "https://api.deepseek.com/v1", "Base URL", true).getHost());
        assertThrows(IllegalArgumentException.class, () -> configured.requireSafe(
                "https://api.deepseek.com:8443/v1", "Base URL", true));
    }

    @Test
    void metadataAndCloudReservedAddressesStayBlockedWithPrivateGrant() throws Exception {
        OutboundUrlPolicy policy = new OutboundUrlPolicy(
                "100.100.100.200,fd00:ec2::254,100.64.0.1", false, true);

        assertThrows(IllegalArgumentException.class, () -> policy.requireSafe(
                "https://100.100.100.200/latest/meta-data", "Base URL", true));
        assertThrows(IllegalArgumentException.class, () -> policy.requireSafe(
                "https://[fd00:ec2::254]/latest/meta-data", "Base URL", true));
        assertEquals("100.64.0.1", policy.requireSafe(
                "https://100.64.0.1/v1", "Base URL", true).getHost());
    }

    @Test
    void ipv6UlaIsPrivateAndBlockedByDefault() throws Exception {
        InetAddress ula = InetAddress.getByName("fd00::1");
        OutboundUrlPolicy policy = new OutboundUrlPolicy(
                "ula.example", false, "", host -> List.of(ula));

        assertThrows(IllegalArgumentException.class, () -> policy.requireSafe(
                "https://ula.example/v1", "Base URL", true));
    }

    @Test
    void comparesOriginsWithDefaultPorts() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("", true);

        assertTrue(policy.isSameOrigin(
                URI.create("https://api.example.com/v1"),
                URI.create("https://api.example.com:443/models")));
        assertFalse(policy.isSameOrigin(
                URI.create("https://api.example.com/v1"),
                URI.create("http://api.example.com/models")));
    }

    @Test
    void webFetchAllowlistIsSeparateFromProviderEgress() {
        OutboundUrlPolicy policy =
                new OutboundUrlPolicy("provider.example", false, "web.example", PUBLIC_DNS);

        assertEquals(java.util.List.of("web.example"), policy.webFetchAllowedHosts());
        assertEquals("provider.example",
                policy.requireSafe("https://provider.example/v1", "Base URL", true).getHost());
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://web.example/v1", "Base URL", true));
    }

    @Test
    void mixedDnsAnswersFailClosedEvenWhenTheFirstAnswerIsPublic() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        InetAddress publicAddress = InetAddress.getByAddress(
                new byte[]{(byte) 93, (byte) 184, (byte) 216, 34});
        InetAddress privateAddress = InetAddress.getByAddress(
                new byte[]{10, 0, 0, 1});
        OutboundUrlPolicy policy = new OutboundUrlPolicy(
                "dual-answer.example", false, "",
                host -> {
                    lookups.incrementAndGet();
                    return List.of(publicAddress, privateAddress);
                });

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> policy.resolveForConnection(
                        "https://dual-answer.example/v1", "Base URL"));

        assertTrue(error.getMessage().contains("private"));
        assertEquals(1, lookups.get(),
                "the policy must validate the resolved answer set exactly once");
    }

    @Test
    void publicDnsAnswersAreFrozenWithoutASecondLookup() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        InetAddress first = InetAddress.getByAddress(
                new byte[]{(byte) 93, (byte) 184, (byte) 216, 34});
        InetAddress second = InetAddress.getByAddress(new byte[]{1, 1, 1, 1});
        OutboundUrlPolicy policy = new OutboundUrlPolicy(
                "dual-answer.example", false, "",
                host -> {
                    lookups.incrementAndGet();
                    return List.of(first, second);
                });

        OutboundTarget target = policy.resolveForConnection(
                "https://dual-answer.example/v1", "Base URL");

        assertEquals(List.of(first, second), target.addresses());
        assertEquals(1, lookups.get(),
                "the transport must reuse the validated answer set");
    }
}
