package com.cc01cc.p.xihe.cp.provider;

import java.util.List;
import java.util.Map;

/**
 * Versioned provider profile stored beside the connection. Model discovery is
 * intentionally absent: provider_connections.model_discovery remains its sole
 * source of truth.
 */
public record ProviderConnectionProfileDocument(
        int schemaVersion,
        Endpoint endpoint,
        Capability capability,
        Map<String, String> transportHeaders) {

    public static final int SCHEMA_VERSION = 1;

    public ProviderConnectionProfileDocument {
        transportHeaders = transportHeaders == null ? Map.of() : Map.copyOf(transportHeaders);
    }

    public static ProviderConnectionProfileDocument legacy() {
        return new ProviderConnectionProfileDocument(
                SCHEMA_VERSION,
                new Endpoint("legacy", List.of()),
                new Capability("catalog", false, false, false, false, false,
                        "V244_LEGACY", new CapabilityOverrides(null, null, null)),
                Map.of());
    }

    public record Endpoint(String mode, List<String> allowlist) {
        public Endpoint {
            allowlist = allowlist == null ? List.of() : List.copyOf(allowlist);
        }
    }

    public record Capability(
            String profile,
            boolean chat,
            boolean streaming,
            boolean tools,
            boolean vision,
            boolean embedding,
            String evidence,
            CapabilityOverrides overrides) {

        public Capability {
            overrides = overrides == null
                    ? new CapabilityOverrides(null, null, null) : overrides;
        }
    }

    public record CapabilityOverrides(Boolean streaming, Boolean tools, Boolean vision) {
        public boolean hasValues() {
            return streaming != null || tools != null || vision != null;
        }

        public static CapabilityOverrides empty() {
            return new CapabilityOverrides(null, null, null);
        }

        public ProviderCapabilityProfile.ExplicitOverride toExplicit(String evidence) {
            return hasValues()
                    ? new ProviderCapabilityProfile.ExplicitOverride(
                            streaming, tools, vision, evidence)
                    : null;
        }
    }
}
