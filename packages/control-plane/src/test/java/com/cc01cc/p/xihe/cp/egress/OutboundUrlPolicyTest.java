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
        OutboundUrlPolicy policy = new OutboundUrlPolicy("", true);

        URI uri = policy.requireSafe("http://127.0.0.1:11434/v1", "Base URL", true);

        assertEquals("127.0.0.1", uri.getHost());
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
        OutboundUrlPolicy policy = new OutboundUrlPolicy("api.example.com,*.trusted.example", false);

        assertEquals("api.example.com",
                policy.requireSafe("https://api.example.com/v1", "Base URL", true).getHost());
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://other.example.com/v1", "Base URL", true));
    }

    @Test
    void emptyConfigurationAllowsCatalogHostsButRejectsUnknownHosts() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("", false);

        assertEquals("api.deepseek.com",
                policy.requireSafe("https://api.deepseek.com/v1", "Base URL", true).getHost());
        assertEquals("dashscope.aliyuncs.com",
                policy.requireSafe("https://dashscope.aliyuncs.com/api/v1", "Base URL", true).getHost());
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://unapproved.example/v1", "Base URL", true));
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireSafe("https://api.deepseek.com:8443/v1", "Base URL", true));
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
                new OutboundUrlPolicy("provider.example", false, "web.example");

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
