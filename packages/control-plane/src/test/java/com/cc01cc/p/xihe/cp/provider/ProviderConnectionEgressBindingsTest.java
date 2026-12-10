package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderConnectionEgressBindingsTest {

    @Test
    void oneConnectionYieldsItsCredentialBoundHost() {
        ProviderConnection connection = connection("https://api.example.test/v1");

        var facts = ProviderConnectionEgressBindings.bindingFor(
                "credential-1", List.of(connection));

        assertTrue(facts.isPresent());
        assertEquals("api.example.test", facts.orElseThrow().boundHost());
    }

    @Test
    void twoConnectionsOnTheSameHostAgree() {
        var facts = ProviderConnectionEgressBindings.bindingFor(
                "credential-1",
                List.of(connection("https://api.example.test/v1"),
                        connection("https://api.example.test/v2")));

        assertTrue(facts.isPresent());
    }

    @Test
    void differentHostsAreAmbiguousAndNeverBecomeABinding() {
        var facts = ProviderConnectionEgressBindings.bindingFor(
                "credential-1",
                List.of(connection("https://api.example.test/v1"),
                        connection("https://other.example.test/v1")));

        assertFalse(facts.isPresent());
    }

    @Test
    void missingOrMalformedBaseUrlYieldsNoBinding() {
        assertFalse(ProviderConnectionEgressBindings.bindingFor(
                "credential-1", List.of(connection(null))).isPresent());
        assertFalse(ProviderConnectionEgressBindings.bindingFor(
                "credential-1", List.<ProviderConnection>of()).isPresent());
    }

    private static ProviderConnection connection(String baseUrl) {
        ProviderConnection connection = new ProviderConnection();
        connection.setBaseUrl(baseUrl);
        return connection;
    }
}
