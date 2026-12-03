package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderEndpointProfileTest {

    @Test
    void defaultPolicyRejectsLoopbackPrivateAndMetadata() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("", false, false);

        assertThrows(IllegalArgumentException.class,
                () -> ProviderEndpointProfile.resolve(
                        policy, "http://127.0.0.1:8080/v1", "endpoint"));
        assertThrows(IllegalArgumentException.class,
                () -> ProviderEndpointProfile.resolve(
                        policy, "https://10.0.0.1/v1", "endpoint"));
        assertThrows(IllegalArgumentException.class,
                () -> ProviderEndpointProfile.resolve(
                        policy, "https://169.254.169.254/latest/meta-data", "endpoint"));
    }

    @Test
    void explicitPrivateGrantIsHostAndPortScoped() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy(
                "10.0.0.1:443,10.0.0.2", false, true);

        ProviderEndpointProfile allowed = ProviderEndpointProfile.resolve(
                policy, "https://10.0.0.1/v1", "endpoint");
        assertTrue(allowed.privateNetwork());
        assertTrue(allowed.tls());
        assertEquals(OutboundUrlPolicy.EndpointClass.PRIVATE, allowed.endpointClass());
        assertFalse(allowed.pinnedAddresses().isEmpty());

        assertThrows(IllegalArgumentException.class,
                () -> ProviderEndpointProfile.resolve(
                        policy, "https://10.0.0.1:8443/v1", "endpoint"));
        assertThrows(IllegalArgumentException.class,
                () -> ProviderEndpointProfile.resolve(
                        policy, "https://10.0.0.3:443/v1", "endpoint"));
    }

    @Test
    void privatePermissionDoesNotTurnOnPlainHttpOrMetadata() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy(
                "10.0.0.1:80,169.254.169.254:443", false, true);

        assertThrows(IllegalArgumentException.class,
                () -> ProviderEndpointProfile.resolve(
                        policy, "http://10.0.0.1/v1", "endpoint"));
        assertThrows(IllegalArgumentException.class,
                () -> ProviderEndpointProfile.resolve(
                        policy, "https://169.254.169.254/latest", "endpoint"));
    }

    @Test
    void loopbackRequiresExplicitGrantAndKeepsPinnedAddresses() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("127.0.0.1:18080", true, false);

        ProviderEndpointProfile profile = ProviderEndpointProfile.resolve(
                policy, "http://127.0.0.1:18080/v1", "endpoint");

        assertTrue(profile.local());
        assertFalse(profile.tls());
        assertEquals(ProviderEndpointProfile.RedirectPolicy.DENY, profile.redirectPolicy());
        assertFalse(profile.pinnedAddresses().isEmpty());
    }
}
