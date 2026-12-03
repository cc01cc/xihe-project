package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProviderConnectionProfileCodecTest {

    private final ProviderConnectionProfileCodec codec =
            new ProviderConnectionProfileCodec(new ObjectMapper());

    @Test
    void roundTripsVersionedProfileWithExplicitLocalAllowlist() {
        var document = new ProviderConnectionProfileDocument(
                ProviderConnectionProfileDocument.SCHEMA_VERSION,
                new ProviderConnectionProfileDocument.Endpoint(
                        "local", List.of("127.0.0.1:8080")),
                new ProviderConnectionProfileDocument.Capability(
                        "openai-chat-basic", true, true, false, false, false,
                        "probe:local", new ProviderConnectionProfileDocument.CapabilityOverrides(
                                null, null, null)),
                Map.of("X-Title", "Xihe"));

        var decoded = codec.decode(codec.encode(document));

        assertEquals(document, decoded);
    }

    @Test
    void decodesTheV244LegacyMarker() {
        var document = new ProviderConnectionProfileDocument(
                ProviderConnectionProfileDocument.SCHEMA_VERSION,
                new ProviderConnectionProfileDocument.Endpoint("legacy", List.of()),
                new ProviderConnectionProfileDocument.Capability(
                        "catalog", false, false, false, false, false,
                        "V244_LEGACY",
                        new ProviderConnectionProfileDocument.CapabilityOverrides(
                                null, null, null)),
                Map.of());

        assertEquals(document, codec.decode(codec.encode(document)));
    }

    @Test
    void rejectsUnsafeOrIncompleteProfiles() {
        assertThrows(IllegalArgumentException.class,
                () -> codec.decode("""
                        {"schemaVersion":1,"endpoint":{"mode":"local","allowlist":[]},
                        "capability":{"profile":"catalog","chat":false,"streaming":false,
                        "tools":false,"vision":false,"embedding":false,"evidence":"x","overrides":{}},
                        "transportHeaders":{}}
                        """));
        assertThrows(IllegalArgumentException.class,
                () -> codec.decode("""
                        {"schemaVersion":1,"endpoint":{"mode":"public","allowlist":["api.example:443"]},
                        "capability":{"profile":"catalog","chat":false,"streaming":false,
                        "tools":false,"vision":false,"embedding":false,"evidence":"x","overrides":{}},
                        "transportHeaders":{"Authorization":"Bearer nope"}}
                        """));
        assertThrows(IllegalArgumentException.class,
                () -> codec.decode("""
                        {"schemaVersion":1,"endpoint":{"mode":"public","allowlist":[]},
                        "capability":{"profile":"catalog","chat":false,"streaming":false,
                        "tools":false,"vision":false,"embedding":false,"evidence":"x","overrides":{}},
                        "transportHeaders":{},"unknown":true}
                        """));
    }
}
